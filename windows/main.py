import ctypes
from ctypes import wintypes
import json
import logging
import math
import os
from pathlib import Path
import sys
import time
import tkinter as tk
from tkinter import messagebox

log_dir = Path(os.environ["LOCALAPPDATA"]) / "PhoneDock"
log_dir.mkdir(parents=True, exist_ok=True)
logging.basicConfig(filename=log_dir / "PhoneDock.log", level=logging.INFO,
                    format="%(asctime)s %(levelname)s %(message)s", encoding="utf-8")
sys.excepthook = lambda kind, value, trace: logging.critical(
    "Unhandled error", exc_info=(kind, value, trace))

from PIL import Image, ImageTk
import qrcode

from net import Server, MAX_CLIPBOARD

BAR = 44
BACKGROUND = "#101216"
BAR_COLOR = "#22252b"
user32 = ctypes.WinDLL("user32", use_last_error=True)

user32.GetAncestor.argtypes = (wintypes.HWND, wintypes.UINT)
user32.GetAncestor.restype = wintypes.HWND
user32.GetWindowLongW.argtypes = (wintypes.HWND, ctypes.c_int)
user32.GetWindowLongW.restype = ctypes.c_long
user32.SetWindowLongW.argtypes = (wintypes.HWND, ctypes.c_int, ctypes.c_long)
user32.SetWindowLongW.restype = ctypes.c_long
user32.SetWindowPos.argtypes = (wintypes.HWND, wintypes.HWND, ctypes.c_int,
                               ctypes.c_int, ctypes.c_int, ctypes.c_int, wintypes.UINT)
user32.SetWindowPos.restype = wintypes.BOOL
user32.GetWindowRect.argtypes = (wintypes.HWND, ctypes.POINTER(wintypes.RECT))
user32.GetWindowRect.restype = wintypes.BOOL
user32.MonitorFromWindow.argtypes = (wintypes.HWND, wintypes.DWORD)
user32.MonitorFromWindow.restype = wintypes.HMONITOR


class MonitorInfo(ctypes.Structure):
    _fields_ = [("cbSize", wintypes.DWORD), ("rcMonitor", wintypes.RECT),
                ("rcWork", wintypes.RECT), ("dwFlags", wintypes.DWORD)]


user32.GetMonitorInfoW.argtypes = (wintypes.HMONITOR, ctypes.POINTER(MonitorInfo))
user32.GetMonitorInfoW.restype = wintypes.BOOL
user32.GetClipboardSequenceNumber.argtypes = ()
user32.GetClipboardSequenceNumber.restype = wintypes.DWORD


def checked(result):
    if not result:
        raise ctypes.WinError(ctypes.get_last_error())
    return result


class PhoneDock:
    def __init__(self, root, server):
        self.root = root
        self.server = server
        self.phone_size = None
        self.session = 0
        self.image = None
        self.photo = None
        self.video_item = None
        self.qr_key = None
        self.qr = None
        self.render_key = None
        self.video_rect = None
        self.points = []
        self.started = 0
        self.live_touch = False
        self.privacy_supported = False
        self.privacy_mode = "off"
        self.clipboard_supported = False
        self.clipboard_auto = tk.BooleanVar(root, value=True)
        self.clipboard_sequence = user32.GetClipboardSequenceNumber()
        self.last_clipboard_text = None
        self.last_clipboard_poll = 0.0
        self.touch_point = None
        self.sent_point = None
        self.move_timer = None
        self.last_move_at = 0.0
        self.saved_rect = None
        self.drag = None

        root.title("PhoneDock")
        root.geometry("420x680")
        root.configure(bg=BACKGROUND)
        root.protocol("WM_DELETE_WINDOW", self.close)
        root.report_callback_exception = self.callback_error

        bar = tk.Frame(root, width=BAR, bg=BAR_COLOR)
        bar.pack(side="right", fill="y")
        bar.pack_propagate(False)
        self.canvas = tk.Canvas(root, bg=BACKGROUND, highlightthickness=0, bd=0)
        self.canvas.pack(side="left", fill="both", expand=True)

        self.button(bar, "−", root.iconify).place(x=0, y=0, width=BAR, height=BAR)
        self.button(bar, "×", self.close).place(x=0, y=BAR, width=BAR, height=BAR)
        self.dock_button = self.button(bar, "▣", self.toggle_dock)
        self.dock_button.place(x=0, y=BAR * 2, width=BAR, height=BAR)
        self.lock_button = self.button(bar, "🔒", lambda: self.global_action("lock"))
        self.lock_button.configure(state="disabled")
        self.lock_button.place(x=0, y=BAR * 3, width=BAR, height=BAR)
        self.privacy_button = self.button(bar, "◐", self.toggle_privacy)
        self.privacy_button.configure(state="disabled")
        self.privacy_button.place(x=0, y=BAR * 4, width=BAR, height=BAR)
        self.privacy_menu = tk.Menu(root, tearoff=False)
        self.privacy_menu.add_command(label="Dim phone (keep mirror visible)",
                                      command=lambda: self.set_privacy("dim"))
        self.privacy_menu.add_command(label="Black overlay (also covers mirror)",
                                      command=lambda: self.set_privacy("black"))
        self.privacy_menu.add_command(label="Restore phone display",
                                      command=lambda: self.set_privacy("off"))
        self.privacy_button.bind("<Button-3>", self.show_privacy_menu)
        self.clipboard_button = self.button(bar, "📋", self.send_clipboard)
        self.clipboard_button.configure(state="disabled")
        self.clipboard_button.place(x=0, y=BAR * 5, width=BAR, height=BAR)
        self.clipboard_menu = tk.Menu(root, tearoff=False)
        self.clipboard_menu.add_command(label="Send Windows clipboard to phone",
                                        command=self.send_clipboard)
        self.clipboard_menu.add_command(label="Get phone clipboard",
                                        command=self.get_phone_clipboard)
        self.clipboard_menu.add_checkbutton(label="Auto-send Windows clipboard",
                                             variable=self.clipboard_auto)
        self.clipboard_button.bind("<Button-3>", self.show_clipboard_menu)
        for index, (text, action) in enumerate((("‹", "back"), ("⌂", "home"), ("▤", "recents"))):
            self.button(bar, text, lambda a=action: self.global_action(a)).place(
                x=0, rely=1, y=-(3-index)*BAR, width=BAR, height=BAR)
        bar.bind("<ButtonPress-1>", self.drag_start)
        bar.bind("<B1-Motion>", self.drag_move)
        bar.bind("<ButtonRelease-1>", self.drag_end)
        self.canvas.bind("<Configure>", lambda event: self.draw())
        self.canvas.bind("<ButtonPress-1>", self.press)
        self.canvas.bind("<B1-Motion>", self.motion)
        self.canvas.bind("<ButtonRelease-1>", self.release)
        self.canvas.bind("<FocusOut>", lambda event: self.end_touch())
        self.canvas.bind("<MouseWheel>", self.wheel)
        self.canvas.bind("<Button-3>", lambda event: self.global_action("back"))
        root.bind("<KeyPress>", self.key)

        root.update_idletasks()
        self.hwnd = checked(user32.GetAncestor(root.winfo_id(), 2))
        style = user32.GetWindowLongW(self.hwnd, -16)
        ctypes.set_last_error(0)
        result = user32.SetWindowLongW(self.hwnd, -16, style & ~(0x00C00000 | 0x00040000))
        if not result and ctypes.get_last_error():
            raise ctypes.WinError(ctypes.get_last_error())
        checked(user32.SetWindowPos(self.hwnd, None, 0, 0, 0, 0, 0x0037))
        self.canvas.focus_set()
        self.poll()

    @staticmethod
    def button(parent, text, command):
        return tk.Button(parent, text=text, command=command, bg=BAR_COLOR, fg="white",
                         activebackground="#383d46", activeforeground="white", bd=0,
                         relief="flat", highlightthickness=0, takefocus=False,
                         font=("Segoe UI Symbol", 17))

    @staticmethod
    def callback_error(kind, value, trace):
        logging.error("UI callback failed", exc_info=(kind, value, trace))

    def window_rect(self):
        rect = wintypes.RECT()
        checked(user32.GetWindowRect(self.hwnd, ctypes.byref(rect)))
        return rect.left, rect.top, rect.right - rect.left, rect.bottom - rect.top

    def move_window(self, x, y, width, height):
        checked(user32.SetWindowPos(self.hwnd, None, x, y, width, height, 0x0014))

    def toggle_dock(self):
        if self.saved_rect is not None:
            self.move_window(*self.saved_rect)
            self.saved_rect = None
            self.dock_button.configure(text="▣")
        else:
            self.saved_rect = self.window_rect()
            self.dock_button.configure(text="□")
            self.dock()

    def dock(self):
        monitor = checked(user32.MonitorFromWindow(self.hwnd, 2))
        info = MonitorInfo()
        info.cbSize = ctypes.sizeof(info)
        checked(user32.GetMonitorInfoW(monitor, ctypes.byref(info)))
        area = info.rcWork
        width, height = area.right - area.left, area.bottom - area.top
        pw, ph = self.phone_size or (9, 16)
        video_width = round(height * pw / ph)
        if video_width + BAR > width:
            video_width = width - BAR
            height = round(video_width * ph / pw)
        self.move_window(area.right - video_width - BAR, area.top, video_width + BAR, height)

    def drag_start(self, event):
        self.drag = self.window_rect(), event.x_root, event.y_root

    def drag_move(self, event):
        if self.drag:
            (x, y, w, h), start_x, start_y = self.drag
            self.move_window(x + event.x_root - start_x, y + event.y_root - start_y, w, h)

    def drag_end(self, event):
        self.drag = None
        if self.saved_rect is not None:
            self.dock()

    def poll(self):
        (payload, size, image, error, session, live_touch,
         privacy_supported, privacy_mode, clipboard_supported) = self.server.snapshot()
        if privacy_mode != "off":
            self.server.refresh_privacy(session)
        previous_size = self.phone_size
        if session != self.session:
            self.session = session
            self.phone_size = self.image = None
            self.points.clear()
            self.clear_touch()
            self.clipboard_sequence = user32.GetClipboardSequenceNumber()
            self.last_clipboard_text = None
        if size is None:
            self.phone_size = self.image = None
            self.points.clear()
            self.clear_touch()
            key = json.dumps(payload, separators=(",", ":"))
            if self.qr_key != key:
                self.qr_key = key
                self.qr = qrcode.make(key).get_image().convert("RGB") if payload["ips"] else None
            self.status = error or ("Scan this QR to connect" if self.qr else "Waiting for a network")
        else:
            self.qr_key = self.qr = None
            if self.phone_size is None:
                self.phone_size = size
            if image is not None and image is not self.image:
                self.image = image
                fw, fh = image.size
                candidates = (size, size[::-1])
                self.phone_size = next((p for p in candidates
                                        if abs(fw - fh * p[0] / p[1]) <= 1.5), (fw, fh))
            self.status = "Connecting…"
        if self.live_touch != live_touch:
            self.live_touch = live_touch
            self.lock_button.configure(state="normal" if live_touch else "disabled")
        if self.privacy_supported != privacy_supported or self.privacy_mode != privacy_mode:
            self.privacy_supported = privacy_supported
            self.privacy_mode = privacy_mode
            self.privacy_button.configure(
                state="normal" if privacy_supported else "disabled",
                bg=BAR_COLOR if privacy_mode == "off" else "#315e80",
                text="●" if privacy_mode == "black" else "◐")
        if self.clipboard_supported != clipboard_supported:
            self.clipboard_supported = clipboard_supported
            self.clipboard_button.configure(state="normal" if clipboard_supported else "disabled")
            self.clipboard_sequence = user32.GetClipboardSequenceNumber()
            self.last_clipboard_text = None
        if clipboard_supported:
            self.sync_clipboard(session)
        if previous_size is not None and previous_size != self.phone_size:
            self.end_touch()
            self.points.clear()
        if self.saved_rect is not None and previous_size != self.phone_size:
            self.dock()
        self.draw()
        self.root.after(4 if size is not None else 100, self.poll)

    def draw(self):
        if not hasattr(self, "status"):
            return
        width, height = self.canvas.winfo_width(), self.canvas.winfo_height()
        key = (width, height, id(self.image), self.qr_key, self.status)
        if key == self.render_key:
            return
        self.render_key = key
        self.video_rect = None
        if width < 2 or height < 2:
            return
        if self.image is not None:
            scale = min(width / self.image.width, height / self.image.height)
            w, h = max(1, round(self.image.width * scale)), max(1, round(self.image.height * scale))
            x, y = (width - w) // 2, (height - h) // 2
            resized = self.image
            if resized.size != (w, h):
                resized = resized.resize((w, h), Image.Resampling.BILINEAR)
            photo = ImageTk.PhotoImage(resized)
            if self.video_item is None:
                self.canvas.delete("all")
                self.video_item = self.canvas.create_image(x, y, image=photo, anchor="nw")
            else:
                self.canvas.coords(self.video_item, x, y)
                self.canvas.itemconfigure(self.video_item, image=photo)
            self.photo = photo
            self.video_rect = (x, y, w, h)
        else:
            self.canvas.delete("all")
            self.video_item = None
            if self.qr is not None:
                modules = self.qr.width // 10
                pixels = max(1, min(width - 24, height - 80) // modules)
                side = modules * pixels
                self.photo = ImageTk.PhotoImage(self.qr.resize((side, side), Image.Resampling.NEAREST))
                self.canvas.create_image(width // 2, (height - 34) // 2, image=self.photo)
                y = min(height - 18, (height - 34 + side) // 2 + 24)
            else:
                y = height // 2
            self.canvas.create_text(width // 2, y, text=self.status, fill="#e6e8ee",
                                    font=("Segoe UI", 11), width=max(1, width - 20))

    def point(self, event, clamp=False):
        if self.video_rect is None:
            return None
        x, y, w, h = self.video_rect
        u, v = (event.x - x) / max(1, w - 1), (event.y - y) / max(1, h - 1)
        if not clamp and not (0 <= u <= 1 and 0 <= v <= 1):
            return None
        return max(0, min(1, u)), max(0, min(1, v))

    def press(self, event):
        self.canvas.focus_set()
        point = self.point(event)
        self.points = []
        if point is not None:
            if self.live_touch:
                self.end_touch()
                self.touch_point = self.sent_point = point
                self.last_move_at = time.monotonic()
                self.send_touch("down", point)
            else:
                self.started = time.monotonic()
                self.points = [[*point, 0]]

    def motion(self, event):
        if self.touch_point is not None:
            point = self.point(event, clamp=True)
            if point is not None:
                self.touch_point = point
                if self.move_timer is None:
                    delay = max(0, math.ceil((1 / 60 - (time.monotonic() - self.last_move_at)) * 1000))
                    if delay:
                        self.move_timer = self.root.after(delay, self.flush_move)
                    else:
                        self.flush_move()
        elif self.points:
            point = self.point(event, clamp=True)
            elapsed = min(60000, round((time.monotonic() - self.started) * 1000))
            if point is not None and elapsed - self.points[-1][2] >= 16:
                self.points.append([*point, elapsed])

    def release(self, event):
        if self.touch_point is not None:
            point = self.point(event, clamp=True)
            self.end_touch(point)
            return
        if not self.points:
            return
        point = self.point(event, clamp=True)
        if point is not None:
            elapsed = max(1, min(60000, round((time.monotonic() - self.started) * 1000)))
            self.points.append([*point, elapsed])
            # A normal click can be replayed as a short tap immediately on release.
            if elapsed <= 200 and self.video_rect is not None:
                _, _, w, h = self.video_rect
                x, y, _ = self.points[0]
                if all(abs(px - x) * w <= 4 and abs(py - y) * h <= 4
                       for px, py, _ in self.points):
                    self.points = [[x, y, 0], [x, y, 20]]
            self.server.send({"t": "gesture", "points": self.points})
        self.points = []

    def send_touch(self, action, point):
        x, y = point
        self.server.send({"t": "touch", "a": action, "x": x, "y": y})

    def flush_move(self):
        self.move_timer = None
        if self.touch_point is not None and self.touch_point != self.sent_point:
            self.send_touch("move", self.touch_point)
            self.sent_point = self.touch_point
            self.last_move_at = time.monotonic()

    def clear_touch(self):
        if self.move_timer is not None:
            self.root.after_cancel(self.move_timer)
            self.move_timer = None
        self.touch_point = self.sent_point = None

    def end_touch(self, point=None):
        if self.touch_point is not None:
            self.send_touch("up", point if point is not None else self.touch_point)
        self.clear_touch()

    def wheel(self, event):
        if self.touch_point is not None:
            return
        point = self.point(event)
        if point is not None and event.delta:
            x, y = point
            length = min(0.35, abs(event.delta) / 120 * 0.18)
            if event.delta > 0:
                start = min(y, 1 - length)
                end = start + length
            else:
                start = max(y, length)
                end = start - length
            self.server.send({"t": "gesture", "points": [[x, start, 0], [x, end, 160]]})

    def global_action(self, action):
        self.end_touch()
        if action == "lock":
            self.set_privacy("off")
        self.server.send({"t": "global", "a": action})
        self.canvas.focus_set()

    def set_privacy(self, mode):
        self.server.set_privacy(mode)

    def toggle_privacy(self):
        self.set_privacy("dim" if self.privacy_mode == "off" else "off")

    def show_privacy_menu(self, event):
        if self.privacy_supported:
            try:
                self.privacy_menu.tk_popup(event.x_root, event.y_root)
            finally:
                self.privacy_menu.grab_release()

    def current_clipboard_text(self):
        try:
            text = self.root.clipboard_get()
            if len(text.encode("utf-8")) <= MAX_CLIPBOARD:
                return text
        except (tk.TclError, UnicodeError):
            pass
        return None

    def send_clipboard(self, paste=False):
        if not self.clipboard_supported:
            return
        text = self.current_clipboard_text()
        if text is not None:
            self.server.send({"t": "clipboard", "s": text, "paste": paste})
            self.last_clipboard_text = text
            self.clipboard_sequence = user32.GetClipboardSequenceNumber()

    def get_phone_clipboard(self, copy_selection=False):
        if self.clipboard_supported:
            self.server.send({"t": "clipboard_get", "copy": copy_selection})

    def show_clipboard_menu(self, event):
        if self.clipboard_supported:
            try:
                self.clipboard_menu.tk_popup(event.x_root, event.y_root)
            finally:
                self.clipboard_menu.grab_release()

    def sync_clipboard(self, session):
        incoming = self.server.take_clipboard(session)
        if incoming is not None:
            try:
                self.root.clipboard_clear()
                self.root.clipboard_append(incoming)
                self.last_clipboard_text = incoming
                self.clipboard_sequence = user32.GetClipboardSequenceNumber()
            except tk.TclError as exc:
                logging.warning("Could not update Windows clipboard: %s", exc)
        now = time.monotonic()
        if now - self.last_clipboard_poll < 0.2:
            return
        self.last_clipboard_poll = now
        sequence = user32.GetClipboardSequenceNumber()
        if sequence != self.clipboard_sequence:
            self.clipboard_sequence = sequence
            if self.clipboard_auto.get():
                text = self.current_clipboard_text()
                if text is not None and text != self.last_clipboard_text:
                    self.server.send({"t": "clipboard", "s": text, "paste": False})
                    self.last_clipboard_text = text

    def key(self, event):
        if event.state & 0x0004 and event.keysym.lower() in ("c", "v"):
            if event.keysym.lower() == "v":
                self.send_clipboard(paste=True)
            else:
                self.get_phone_clipboard(copy_selection=True)
            return "break"
        keys = {"BackSpace": "DEL", "Delete": "DEL", "Return": "ENTER",
                "KP_Enter": "ENTER", "Left": "LEFT", "Right": "RIGHT",
                "Up": "UP", "Down": "DOWN"}
        if event.keysym in keys:
            self.server.send({"t": "key", "k": keys[event.keysym]})
        elif event.char and event.char.isprintable() and not event.state & 0x20004:
            self.server.send({"t": "text", "s": event.char})
        return "break"

    def close(self):
        self.end_touch()
        self.server.close()
        self.root.destroy()


def main():
    user32.SetProcessDpiAwarenessContext.argtypes = (wintypes.HANDLE,)
    user32.SetProcessDpiAwarenessContext.restype = wintypes.BOOL
    checked(user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4)))
    root = tk.Tk()
    try:
        server = Server()
    except OSError as exc:
        logging.exception("Cannot start TCP server")
        messagebox.showerror("PhoneDock", f"Cannot listen on port 8765.\n{exc}")
        root.destroy()
        return
    try:
        PhoneDock(root, server)
        root.mainloop()
    finally:
        server.close()


if __name__ == "__main__":
    main()
