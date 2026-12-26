import ctypes
from collections import deque
import io
import ipaddress
import json
import logging
import secrets
import socket
import struct
import threading
import time

from PIL import Image

PORT = 8765
MAX_FRAME = 5 * 1024 * 1024
MAX_CLIPBOARD = 128 * 1024
CLIPBOARD_FLAG = 0x80000000
PRIVACY_INTERVAL = 0.4
PRIVACY_UI_TIMEOUT = 1.0


def local_ips():
    """Get every assigned IPv4 address, including hotspot adapters."""
    size = ctypes.c_ulong()
    get_table = ctypes.windll.iphlpapi.GetIpAddrTable
    result = get_table(None, ctypes.byref(size), False)
    if result != 122:
        raise OSError(f"GetIpAddrTable: {result}")
    buffer = ctypes.create_string_buffer(size.value)
    result = get_table(buffer, ctypes.byref(size), False)
    if result:
        raise OSError(f"GetIpAddrTable: {result}")
    count = struct.unpack_from("<I", buffer)[0]
    addresses = []
    for index in range(count):
        address = ipaddress.IPv4Address(buffer.raw[4 + index * 24:8 + index * 24])
        if not address.is_loopback and not address.is_unspecified:
            addresses.append(str(address))
    return sorted(set(addresses))


def read_exact(stream, length):
    data = stream.read(length)
    if len(data) != length:
        raise EOFError("Phone disconnected")
    return data


class Server:
    def __init__(self):
        self.lock = threading.Lock()
        self.token = secrets.token_hex(16)
        self.ips = []
        self.client = None
        self.session = 0
        self.commands = None
        self.command_ready = threading.Condition(self.lock)
        self.live_touch = False
        self.privacy_supported = False
        self.privacy_mode = "off"
        self.privacy_ui_at = 0.0
        self.clipboard_supported = False
        self.incoming_clipboard = None
        self.phone_size = None
        self.frame = None
        self.image = None
        self.frame_ready = threading.Condition(self.lock)
        self.error = ""
        self.stopped = threading.Event()
        self.listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            self.listener.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            self.listener.bind(("", PORT))
            self.listener.listen(8)
            self.listener.settimeout(1)
        except OSError:
            self.listener.close()
            raise
        threading.Thread(target=self._listen, daemon=True).start()
        threading.Thread(target=self._decode, daemon=True).start()

    def snapshot(self):
        with self.lock:
            payload = {"v": 1, "ips": self.ips, "port": PORT, "token": self.token,
                       "clipboard": True}
            return (payload, self.phone_size, self.image, self.error, self.session,
                    self.live_touch, self.privacy_supported, self.privacy_mode,
                    self.clipboard_supported)

    def take_clipboard(self, session):
        with self.lock:
            if self.session != session or not self.clipboard_supported:
                return None
            text = self.incoming_clipboard
            self.incoming_clipboard = None
            return text

    def set_privacy(self, mode):
        if mode not in ("off", "dim", "black"):
            raise ValueError("Invalid privacy mode")
        with self.command_ready:
            if self.client is not None and self.privacy_supported:
                self.privacy_mode = mode
                self.privacy_ui_at = time.monotonic()
                self.command_ready.notify_all()

    def refresh_privacy(self, session):
        with self.lock:
            if self.session == session and self.privacy_mode != "off":
                self.privacy_ui_at = time.monotonic()

    def send(self, command):
        with self.command_ready:
            if self.commands is not None:
                move = command.get("t") == "touch" and command.get("a") == "move"
                if (move and self.commands and self.commands[-1].get("t") == "touch"
                        and self.commands[-1].get("a") == "move"):
                    self.commands[-1] = command
                else:
                    self.commands.append(command)
                self.command_ready.notify()

    def _listen(self):
        while not self.stopped.is_set():
            try:
                ips = local_ips()
                with self.lock:
                    if ips != self.ips:
                        self.ips = ips
                        if self.client is None:
                            self.token = secrets.token_hex(16)
                    self.error = ""
            except OSError as exc:
                logging.exception("Cannot enumerate network adapters")
                with self.lock:
                    self.error = str(exc)
            try:
                client, _ = self.listener.accept()
            except socket.timeout:
                continue
            except OSError:
                if not self.stopped.is_set():
                    logging.exception("Listener failed")
                break
            threading.Thread(target=self._receive, args=(client,), daemon=True).start()

    def _receive(self, client):
        commands = None
        try:
            client.settimeout(5)
            client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            with client, client.makefile("rb") as stream:
                line = stream.readline(1024)
                if not line.endswith(b"\n"):
                    raise ValueError("Invalid handshake")
                hello = json.loads(line)
                if not isinstance(hello, dict):
                    raise ValueError("Invalid handshake")
                token, width, height = (hello.get(k) for k in ("token", "w", "h"))
                if (not isinstance(token, str) or len(token) != 32
                        or any(c not in "0123456789abcdef" for c in token) or type(width) is not int
                        or type(height) is not int or not 0 < width <= 16384
                        or not 0 < height <= 16384):
                    raise ValueError("Invalid handshake fields")
                with self.lock:
                    if (self.stopped.is_set() or self.client is not None
                            or self.token is None
                            or not secrets.compare_digest(token, self.token)):
                        raise ValueError("Wrong or expired QR, or another phone is connected")
                    self.client = client
                    self.session += 1
                    self.token = None
                    self.phone_size = (width, height)
                    self.live_touch = hello.get("liveTouch") is True
                    self.privacy_supported = hello.get("privacyMode") is True
                    self.privacy_mode = "off"
                    self.clipboard_supported = hello.get("clipboard") is True
                    self.incoming_clipboard = None
                    self.commands = commands = deque()
                client.settimeout(15)
                threading.Thread(target=self._send, args=(client, commands), daemon=True).start()
                while not self.stopped.is_set():
                    length = struct.unpack("!I", read_exact(stream, 4))[0]
                    if length & CLIPBOARD_FLAG:
                        length &= ~CLIPBOARD_FLAG
                        if not self.clipboard_supported or length > MAX_CLIPBOARD:
                            raise ValueError("Invalid clipboard packet")
                        text = read_exact(stream, length).decode("utf-8")
                        with self.lock:
                            self.incoming_clipboard = text
                        continue
                    if not 0 < length <= MAX_FRAME:
                        raise ValueError(f"Invalid frame length: {length}")
                    frame = read_exact(stream, length)
                    with self.frame_ready:
                        if frame != self.frame:
                            self.frame = frame
                            self.frame_ready.notify()
        except (OSError, EOFError, ValueError) as exc:
            logging.info("Connection closed: %s", exc)
        finally:
            if commands is not None:
                self._shutdown_socket(client)
                with self.command_ready:
                    if self.client is client:
                        self.client = self.commands = self.phone_size = self.frame = self.image = None
                        self.live_touch = False
                        self.privacy_supported = False
                        self.privacy_mode = "off"
                        self.clipboard_supported = False
                        self.incoming_clipboard = None
                        self.token = secrets.token_hex(16)
                        self.command_ready.notify_all()

    def _decode(self):
        previous = None
        while True:
            with self.frame_ready:
                self.frame_ready.wait_for(lambda: self.stopped.is_set() or
                                          (self.frame is not None and self.frame is not previous))
                if self.stopped.is_set():
                    return
                frame, session = self.frame, self.session
            previous = frame
            try:
                with Image.open(io.BytesIO(frame)) as decoded:
                    if decoded.format != "JPEG" or max(decoded.size) > 1280:
                        raise ValueError("Invalid JPEG dimensions or format")
                    image = decoded.convert("RGB")
            except (OSError, ValueError, Image.DecompressionBombError) as exc:
                logging.warning("Bad frame: %s", exc)
                continue
            with self.lock:
                if self.client is not None and self.session == session:
                    self.image = image

    def _send(self, client, commands):
        sent_mode = "off"
        next_heartbeat = 0.0
        try:
            while not self.stopped.is_set():
                with self.command_ready:
                    if self.stopped.is_set() or self.client is not client:
                        return
                    now = time.monotonic()
                    mode = self.privacy_mode
                    if mode != "off" and now - self.privacy_ui_at >= PRIVACY_UI_TIMEOUT:
                        self.privacy_mode = mode = "off"
                    if self.privacy_supported and (mode != sent_mode or
                            (mode != "off" and now >= next_heartbeat)):
                        command = {"t": "privacy", "mode": mode}
                        sent_mode = mode
                        next_heartbeat = now + PRIVACY_INTERVAL
                    elif commands:
                        command = commands.popleft()
                    else:
                        timeout = max(0, next_heartbeat - now) if mode != "off" else None
                        self.command_ready.wait(timeout)
                        continue
                client.sendall((json.dumps(command, ensure_ascii=False) + "\n").encode("utf-8"))
        except OSError as exc:
            logging.info("Command connection closed: %s", exc)
            self._shutdown_socket(client)

    @staticmethod
    def _shutdown_socket(client):
        try:
            client.shutdown(socket.SHUT_RDWR)
        except OSError as exc:
            logging.debug("Socket already closed: %s", exc)
        client.close()

    def close(self):
        self.stopped.set()
        self.listener.close()
        with self.frame_ready:
            client = self.client
            self.privacy_mode = "off"
            self.frame_ready.notify_all()
            self.command_ready.notify_all()
        if client is not None:
            self._shutdown_socket(client)
