package com.phonedock

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class CaptureService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val privacyOwner = Any()
    private lateinit var captureThread: HandlerThread
    private lateinit var capture: Handler
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var bitmap: Bitmap? = null
    private var pixels: ByteBuffer? = null
    private val jpeg = ByteArrayOutputStream()
    private var screenWidth = 0
    private var screenHeight = 0
    private var lastEncode = 0L
    private var captureEdge = 1280
    private var slowEncodes = 0
    private var frameScheduled = false
    private var started = false
    private var screenReceiverRegistered = false
    private val socketLock = Any()
    private var socket: Socket? = null
    private val frameSignal = Object()
    private var latest: ByteArray? = null
    private var pendingClipboard: ByteArray? = null
    private data class Packet(val bytes: ByteArray, val clipboard: Boolean)
    @Volatile private var running = true
    @Volatile private var clipboardConnected = false
    @Volatile private var jpegQuality = 60

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) finish("Screen off — sharing stopped")
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            finish("Screen sharing stopped")
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            resizeSafely(width, height)
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT < 34) {
                val metrics = displayMetrics()
                resizeSafely(metrics.widthPixels, metrics.heightPixels)
            }
        }
    }

    private val encodeTask = Runnable {
        frameScheduled = false
        if (running) {
            try {
                encodeFrame()
            } catch (exception: Exception) {
                Log.e(TAG, "Frame capture failed", exception)
                finish("Capture failed: ${exception.message}")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (started) return START_NOT_STICKY
        started = true
        instance = this
        active = true
        status = "Connecting…"
        try {
            startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            registerReceiver(screenReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
            screenReceiverRegistered = true
            val request = intent ?: error("Missing connection request")
            val raw = request.getStringExtra("qr") ?: error("Missing QR")
            val consent = request.getParcelableExtra("consent", Intent::class.java) ?: error("Missing capture consent")
            val qr = MainActivity.validateQr(raw)
            captureThread = HandlerThread("PhoneDock capture").apply { start() }
            capture = Handler(captureThread.looper)
            capture.post {
                try {
                    if (!running) return@post
                    val manager = getSystemService(MediaProjectionManager::class.java)
                    projection = manager.getMediaProjection(Activity.RESULT_OK, consent)
                        ?: error("Screen capture permission unavailable")
                    projection!!.registerCallback(projectionCallback, capture)
                    val metrics = displayMetrics()
                    resize(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
                    getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, capture)
                    Thread({ connect(qr, metrics.widthPixels, metrics.heightPixels) },
                        "PhoneDock network").start()
                } catch (exception: Exception) {
                    Log.e(TAG, "Cannot initialize capture", exception)
                    finish("Capture failed: ${exception.message}")
                }
            }
        } catch (exception: Exception) {
            Log.e(TAG, "Cannot start capture", exception)
            finish("Capture failed: ${exception.message}")
        }
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("capture", "Screen sharing",
            NotificationManager.IMPORTANCE_LOW))
        val openApp = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val sendClipboard = PendingIntent.getActivity(this, 1,
            Intent(this, ClipboardTransferActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, "capture")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("PhoneDock")
            .setContentText("Sharing the phone screen")
            .setContentIntent(openApp)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_send,
                "Send clipboard to PC", sendClipboard).build())
            .setOngoing(true)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun displayMetrics(): DisplayMetrics {
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?: error("Default display unavailable")
        return DisplayMetrics().also { display.getRealMetrics(it) }
    }

    private fun resizeSafely(width: Int, height: Int) {
        if (!running || width <= 0 || height <= 0) return
        try {
            resize(width, height, displayMetrics().densityDpi)
        } catch (exception: Exception) {
            Log.e(TAG, "Cannot resize capture", exception)
            finish("Capture resize failed: ${exception.message}")
        }
    }

    private fun resize(width: Int, height: Int, density: Int) {
        val scale = min(1.0, captureEdge.toDouble() / max(width, height))
        val w = max(1, (width * scale).roundToInt())
        val h = max(1, (height * scale).roundToInt())
        if (width == screenWidth && height == screenHeight && reader?.width == w && reader?.height == h) return
        if (screenWidth > 0 && (width != screenWidth || height != screenHeight)) {
            main.post { if (running) ControlService.instance?.releaseRemoteTouch() }
        }
        screenWidth = width
        screenHeight = height
        val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        val oldReader = reader
        reader = newReader
        capture.removeCallbacks(encodeTask)
        frameScheduled = false
        publishFrame(null)
        try {
            bitmap?.recycle()
            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            pixels = ByteBuffer.allocateDirect(w * h * 4)
            newReader.setOnImageAvailableListener({ source ->
                if (running && source === reader && !frameScheduled) {
                    frameScheduled = true
                    val remaining = max(0L, FRAME_INTERVAL_NS - (SystemClock.elapsedRealtimeNanos() - lastEncode))
                    capture.postDelayed(encodeTask, (remaining + 999_999L) / 1_000_000L)
                }
            }, capture)
            if (virtualDisplay == null) {
                virtualDisplay = projection!!.createVirtualDisplay("PhoneDock", w, h, density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, newReader.surface, null, capture)
            } else {
                virtualDisplay!!.resize(w, h, density)
                virtualDisplay!!.surface = newReader.surface
            }
        } finally {
            oldReader?.close()
        }
    }

    private fun encodeFrame() {
        val image = reader?.acquireLatestImage() ?: return
        val frame = bitmap!!
        image.use {
            lastEncode = SystemClock.elapsedRealtimeNanos()
            val plane = image.planes[0]
            require(plane.pixelStride == 4) { "Unexpected pixel stride" }
            val input = plane.buffer
            val start = input.position()
            val limit = input.limit()
            val rowBytes = image.width * 4
            if (plane.rowStride == rowBytes) {
                frame.copyPixelsFromBuffer(input)
            } else {
                val compact = pixels!!
                compact.clear()
                for (row in 0 until image.height) {
                    val offset = start + row * plane.rowStride
                    input.limit(limit)
                    input.position(offset)
                    require(offset + rowBytes <= limit) { "Incomplete image row" }
                    input.limit(offset + rowBytes)
                    compact.put(input)
                }
                compact.flip()
                frame.copyPixelsFromBuffer(compact)
            }
        }
        jpeg.reset()
        check(frame.compress(Bitmap.CompressFormat.JPEG, jpegQuality, jpeg)) { "JPEG compression failed" }
        if (running) publishFrame(jpeg.toByteArray())
        if (SystemClock.elapsedRealtimeNanos() - lastEncode > FRAME_INTERVAL_NS) {
            if (++slowEncodes >= 12) {
                reduceCaptureSize()
                slowEncodes = 0
            }
        } else {
            slowEncodes = 0
        }
    }

    private fun reduceCaptureSize() {
        if (!running || captureEdge <= 896) return
        captureEdge = if (captureEdge > 1024) 1024 else 896
        Log.i(TAG, "Reducing capture resolution to long edge $captureEdge for smoother streaming")
        resizeSafely(screenWidth, screenHeight)
    }

    private fun publishFrame(frame: ByteArray?) {
        synchronized(frameSignal) {
            latest = frame
            frameSignal.notifyAll()
        }
    }

    private fun nextPacket(previous: ByteArray?, lastSent: Long): Packet? {
        synchronized(frameSignal) {
            while (running) {
                pendingClipboard?.let {
                    pendingClipboard = null
                    return Packet(it, true)
                }
                val frame = latest
                if (frame == null) {
                    frameSignal.wait()
                    continue
                }
                val interval = if (frame === previous) 1_000_000_000L else FRAME_INTERVAL_NS
                val remaining = lastSent + interval - SystemClock.elapsedRealtimeNanos()
                if (remaining <= 0) return Packet(frame, false)
                frameSignal.wait(remaining / 1_000_000L, (remaining % 1_000_000L).toInt())
            }
            return null
        }
    }

    private fun connect(qr: JSONObject, width: Int, height: Int) {
        try {
            val addresses = qr.getJSONArray("ips")
            var connected: Socket? = null
            for (index in 0 until addresses.length()) {
                if (!running) return
                val address = addresses.getString(index)
                val candidate = Socket()
                synchronized(socketLock) {
                    if (!running) {
                        candidate.close()
                        return
                    }
                    socket = candidate
                }
                try {
                    candidate.connect(InetSocketAddress(address, qr.getInt("port")), 2000)
                    candidate.tcpNoDelay = true
                    candidate.keepAlive = true
                    candidate.sendBufferSize = 128 * 1024
                    connected = candidate
                    break
                } catch (exception: IOException) {
                    Log.w(TAG, "Cannot connect to $address", exception)
                    candidate.close()
                }
            }
            val client = connected ?: throw IOException("PC unreachable")
            if (!running) return
            val output = DataOutputStream(BufferedOutputStream(client.getOutputStream()))
            val clipboard = qr.optBoolean("clipboard", false)
            val hello = JSONObject().put("token", qr.getString("token")).put("w", width).put("h", height)
                .put("liveTouch", true)
                .put("privacyMode", ControlService.instance != null)
                .put("clipboard", clipboard)
            output.write((hello.toString() + "\n").toByteArray(Charsets.UTF_8))
            output.flush()
            clipboardConnected = clipboard
            main.post { if (running) status = "Connected" }
            Thread({ readCommands(client) }, "PhoneDock commands").start()
            var previous: ByteArray? = null
            var lastSent = 0L
            var slowFrames = 0
            var fastFrames = 0
            while (running && !client.isClosed) {
                val packet = nextPacket(previous, lastSent) ?: break
                val frame = packet.bytes
                if (packet.clipboard) {
                    output.writeInt(Int.MIN_VALUE or frame.size)
                    output.write(frame)
                    output.flush()
                    continue
                }
                lastSent = SystemClock.elapsedRealtimeNanos()
                output.writeInt(frame.size)
                output.write(frame)
                output.flush()
                val sendTime = SystemClock.elapsedRealtimeNanos() - lastSent
                if (frame !== previous) {
                    // Reduce JPEG size only when repeated writes cannot keep up.
                    if (sendTime > FRAME_INTERVAL_NS) {
                        fastFrames = 0
                        if (++slowFrames >= 3) {
                            if (jpegQuality > 40) jpegQuality = max(40, jpegQuality - 5)
                            else capture.post { reduceCaptureSize() }
                            slowFrames = 0
                        }
                    } else {
                        slowFrames = 0
                        if (sendTime < FRAME_INTERVAL_NS / 2) {
                            if (++fastFrames >= 30) {
                                jpegQuality = min(60, jpegQuality + 5)
                                fastFrames = 0
                            }
                        } else {
                            fastFrames = 0
                        }
                    }
                }
                previous = frame
            }
            finish("Disconnected")
        } catch (exception: Exception) {
            Log.i(TAG, "Network connection ended", exception)
            finish("Disconnected: ${exception.message}")
        } finally {
            closeSocket()
        }
    }

    private fun readCommands(client: Socket) {
        try {
            val input = client.getInputStream().bufferedReader(Charsets.UTF_8)
            while (running) {
                val line = input.readLine() ?: break
                if (line.length > 1048576) throw IOException("Command too large")
                val command = JSONObject(line)
                main.post {
                    if (running) {
                        val service = ControlService.instance
                        when (command.optString("t")) {
                            "clipboard" -> receiveClipboard(command)
                            "clipboard_get" -> {
                                if (clipboardConnected && service != null) {
                                    val copy = command.optBoolean("copy", false)
                                    if (copy) service.copySelection()
                                    main.postDelayed({
                                        if (running && clipboardConnected) ControlService.instance?.openClipboardTransfer()
                                    }, if (copy) 180L else 0L)
                                }
                            }
                            "privacy" -> service?.updatePrivacyScreen(privacyOwner, command.optString("mode", "off"))
                            else -> if (service == null) Log.w(TAG, "Accessibility is disabled") else service.handle(command)
                        }
                    }
                }
            }
            finish("Disconnected")
        } catch (exception: Exception) {
            Log.i(TAG, "Control connection ended", exception)
            finish("Disconnected: ${exception.message}")
        } finally {
            main.post { ControlService.instance?.restorePrivacyScreen(privacyOwner) }
            closeSocket()
        }
    }

    private fun receiveClipboard(command: JSONObject) {
        if (!clipboardConnected) return
        try {
            val text = command.getString("s")
            require(text.toByteArray(Charsets.UTF_8).size <= MAX_CLIPBOARD_BYTES) { "Clipboard text too large" }
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("PhoneDock", text))
            if (command.optBoolean("paste", false)) ControlService.instance?.pasteClipboard()
        } catch (exception: Exception) {
            Log.w(TAG, "Could not apply shared clipboard", exception)
        }
    }

    private fun queueClipboard(bytes: ByteArray): Boolean {
        synchronized(frameSignal) {
            if (!running || !clipboardConnected) return false
            pendingClipboard = bytes
            frameSignal.notifyAll()
            return true
        }
    }

    private fun finish(reason: String) {
        main.post {
            if (running) {
                status = reason
                running = false
                clipboardConnected = false
                ControlService.instance?.restorePrivacyScreen(privacyOwner)
                publishFrame(null)
                stopSelf()
            }
        }
    }

    private fun closeSocket() {
        synchronized(socketLock) {
            try {
                socket?.close()
            } catch (exception: IOException) {
                Log.w(TAG, "Socket cleanup failed", exception)
            }
            socket = null
        }
    }

    override fun onDestroy() {
        if (running) status = "Disconnected"
        running = false
        clipboardConnected = false
        if (instance === this) instance = null
        ControlService.instance?.restorePrivacyScreen(privacyOwner)
        publishFrame(null)
        active = false
        ControlService.instance?.releaseRemoteTouch()
        if (screenReceiverRegistered) {
            unregisterReceiver(screenReceiver)
            screenReceiverRegistered = false
        }
        closeSocket()
        if (::capture.isInitialized) {
            capture.post {
                try {
                    capture.removeCallbacks(encodeTask)
                    val actions = listOf<() -> Unit>(
                        { getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener) },
                        { virtualDisplay?.release() },
                        { reader?.close() },
                        { bitmap?.recycle() },
                        { projection?.unregisterCallback(projectionCallback) },
                        { projection?.stop() }
                    )
                    for (action in actions) {
                        try {
                            action()
                        } catch (exception: Exception) {
                            Log.w(TAG, "Capture cleanup failed", exception)
                        }
                    }
                } finally {
                    publishFrame(null)
                    captureThread.quitSafely()
                }
            }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PhoneDock"
        private const val FRAME_INTERVAL_NS = 16_666_667L
        private const val MAX_CLIPBOARD_BYTES = 128 * 1024
        @Volatile private var instance: CaptureService? = null
        val clipboardAvailable: Boolean
            get() = instance?.let { it.running && it.clipboardConnected } == true

        fun sendLocalClipboard(context: Context): String {
            val service = instance ?: return "Connect to the PC first"
            if (!clipboardAvailable) return "Clipboard sharing requires a connected, updated Windows app"
            return try {
                val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
                val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                    ?: return "No text on the phone clipboard"
                val bytes = text.toByteArray(Charsets.UTF_8)
                if (bytes.size > MAX_CLIPBOARD_BYTES) return "Clipboard text is too large"
                if (service.queueClipboard(bytes)) "Clipboard sent to Windows" else "PC disconnected"
            } catch (exception: Exception) {
                Log.w(TAG, "Could not read phone clipboard", exception)
                "Could not read the phone clipboard"
            }
        }

        @Volatile var active = false
        @Volatile var status = "Disconnected"
    }
}
