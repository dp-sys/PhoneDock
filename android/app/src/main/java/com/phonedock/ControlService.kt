package com.phonedock

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject

class ControlService : AccessibilityService() {
    private data class Touch(val action: String, val point: PointF)
    private val touches = ArrayDeque<Touch>()
    private var incomingPoint: PointF? = null
    private var stroke: GestureDescription.StrokeDescription? = null
    private var strokePoint: PointF? = null
    private var dispatching = false
    private val privacyHandler = Handler(Looper.getMainLooper())
    private var privacyOwner: Any? = null
    private var privacyMode = "off"
    private var privacyView: View? = null
    private var privacyManager: WindowManager? = null
    private val privacyExpiry = Runnable { restorePrivacyScreen() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        restorePrivacyScreen()
        releaseRemoteTouch()
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() {
        Log.w(TAG, "Accessibility interrupted")
        restorePrivacyScreen()
        releaseRemoteTouch()
    }

    fun updatePrivacyScreen(owner: Any, mode: String) {
        if (mode == "off") {
            restorePrivacyScreen(owner)
            return
        }
        if (mode !in listOf("dim", "black")) {
            Log.w(TAG, "Unknown privacy mode")
            restorePrivacyScreen(owner)
            return
        }
        privacyHandler.removeCallbacks(privacyExpiry)
        if (privacyOwner !== owner || privacyMode != mode || privacyView == null) {
            restorePrivacyScreen()
            try {
                val manager = getSystemService(WindowManager::class.java)
                val view = View(this).apply {
                    setBackgroundColor(if (mode == "black") Color.BLACK else Color.TRANSPARENT)
                }
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
                    buttonBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    setFitInsetsTypes(0)
                    setTitle("PhoneDock screen privacy")
                }
                manager.addView(view, params)
                privacyManager = manager
                privacyView = view
                privacyOwner = owner
                privacyMode = mode
            } catch (exception: Exception) {
                Log.e(TAG, "Cannot enable phone display privacy", exception)
                restorePrivacyScreen()
            }
        }
        if (privacyOwner === owner && privacyView != null) {
            // The PC must keep renewing this temporary window.
            privacyHandler.postDelayed(privacyExpiry, 1500)
        }
    }

    fun restorePrivacyScreen(owner: Any? = null) {
        if (owner != null && privacyOwner !== owner) return
        privacyHandler.removeCallbacks(privacyExpiry)
        val view = privacyView
        val manager = privacyManager
        privacyView = null
        privacyManager = null
        privacyOwner = null
        privacyMode = "off"
        if (view != null && manager != null) {
            view.setBackgroundColor(Color.TRANSPARENT)
            view.visibility = View.GONE
            try {
                manager.removeViewImmediate(view)
            } catch (exception: Exception) {
                Log.w(TAG, "Failed to remove privacy window", exception)
                if (view.isAttachedToWindow) {
                    try {
                        val params = view.layoutParams as WindowManager.LayoutParams
                        params.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                        params.buttonBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                        manager.updateViewLayout(view, params)
                    } catch (restoreError: Exception) {
                        Log.e(TAG, "Failed to restore window brightness", restoreError)
                    }
                }
            }
        }
    }

    fun pasteClipboard() {
        try {
            inputMethod?.currentInputConnection?.performContextMenuAction(android.R.id.paste)
        } catch (exception: Exception) {
            Log.w(TAG, "Clipboard paste rejected", exception)
        }
    }

    fun copySelection() {
        try {
            inputMethod?.currentInputConnection?.performContextMenuAction(android.R.id.copy)
        } catch (exception: Exception) {
            Log.w(TAG, "Clipboard copy rejected", exception)
        }
    }

    fun openClipboardTransfer() {
        try {
            startActivity(Intent(this, ClipboardTransferActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        } catch (exception: Exception) {
            Log.w(TAG, "Could not open clipboard transfer; use PhoneDock notification", exception)
        }
    }

    fun handle(command: JSONObject) {
        try {
            when (command.getString("t")) {
                "touch" -> receiveTouch(command)
                "gesture" -> gesture(command)
                "global" -> {
                    val action = when (command.getString("a")) {
                        "back" -> GLOBAL_ACTION_BACK
                        "home" -> GLOBAL_ACTION_HOME
                        "recents" -> GLOBAL_ACTION_RECENTS
                        "lock" -> GLOBAL_ACTION_LOCK_SCREEN
                        else -> error("Unknown global action")
                    }
                    if (!performGlobalAction(action)) Log.w(TAG, "Global action rejected")
                }
                "text" -> {
                    val connection = inputMethod?.currentInputConnection
                    if (connection == null) Log.w(TAG, "No focused text input")
                    else connection.commitText(command.getString("s"), 1, null)
                }
                "key" -> key(command.getString("k"))
                else -> error("Unknown command")
            }
        } catch (exception: Exception) {
            Log.e(TAG, "Control command failed", exception)
        }
    }

    @Suppress("DEPRECATION")
    private fun displayMetrics(): DisplayMetrics {
        val metrics = DisplayMetrics()
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?: error("Default display unavailable")
        display.getRealMetrics(metrics)
        return metrics
    }

    private fun position(x: Double, y: Double, metrics: DisplayMetrics): PointF {
        require(x.isFinite() && y.isFinite()) { "Invalid gesture coordinates" }
        return PointF((x.coerceIn(0.0, 1.0) * (metrics.widthPixels - 1)).toFloat(),
            (y.coerceIn(0.0, 1.0) * (metrics.heightPixels - 1)).toFloat())
    }

    private fun receiveTouch(command: JSONObject) {
        val action = command.getString("a")
        val point = position(command.getDouble("x"), command.getDouble("y"), displayMetrics())
        when (action) {
            "down" -> {
                incomingPoint?.let { touches.addLast(Touch("up", it)) }
                incomingPoint = point
            }
            "move", "up" -> {
                if (incomingPoint == null) return
                if (touches.lastOrNull()?.action == "move") touches.removeLast()
                incomingPoint = if (action == "up") null else point
            }
            else -> error("Unknown touch action")
        }
        touches.addLast(Touch(action, point))
        dispatchTouch()
    }

    private fun dispatchTouch() {
        if (dispatching) return
        try {
            dispatchQueuedTouch()
        } catch (exception: Exception) {
            Log.e(TAG, "Live touch failed", exception)
            resetTouch()
        }
    }

    private fun dispatchQueuedTouch() {
        while (touches.isNotEmpty()) {
            val touch = touches.removeFirst()
            val previous = stroke
            val start = strokePoint
            val continuing = touch.action != "up"
            val path = Path()
            val next = if (touch.action == "down") {
                path.moveTo(touch.point.x, touch.point.y)
                GestureDescription.StrokeDescription(path, 0, 1, true)
            } else {
                if (previous == null || start == null || !previous.willContinue()) continue
                path.moveTo(start.x, start.y)
                path.lineTo(touch.point.x, touch.point.y)
                previous.continueStroke(path, 0, if (start == touch.point) 1 else 8, continuing)
            }
            stroke = next
            strokePoint = touch.point
            dispatching = true
            val description = GestureDescription.Builder().addStroke(next).build()
            val callback = object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription) {
                    if (stroke !== next) return
                    dispatching = false
                    if (!continuing) {
                        stroke = null
                        strokePoint = null
                    }
                    dispatchTouch()
                }

                override fun onCancelled(gestureDescription: GestureDescription) {
                    if (stroke === next) {
                        Log.w(TAG, "Live touch canceled")
                        resetTouch()
                    }
                }
            }
            if (!dispatchGesture(description, callback, null)) {
                Log.w(TAG, "Live touch rejected")
                resetTouch()
            }
            return
        }
    }

    private fun resetTouch() {
        touches.clear()
        incomingPoint = null
        stroke = null
        strokePoint = null
        dispatching = false
    }

    fun releaseRemoteTouch() {
        touches.clear()
        incomingPoint = null
        val point = strokePoint
        if (point != null && stroke?.willContinue() == true) {
            touches.addLast(Touch("up", point))
            dispatchTouch()
        }
    }

    private fun gesture(command: JSONObject) {
        val points = command.getJSONArray("points")
        require(points.length() in 1..4096) { "Invalid gesture length" }
        val metrics = displayMetrics()
        val path = Path()
        for (index in 0 until points.length()) {
            val point = points.getJSONArray(index)
            val pixel = position(point.getDouble(0), point.getDouble(1), metrics)
            if (index == 0) path.moveTo(pixel.x, pixel.y) else path.lineTo(pixel.x, pixel.y)
        }
        val duration = points.getJSONArray(points.length() - 1).getLong(2)
            .coerceIn(1L, GestureDescription.getMaxGestureDuration())
        val stroke = GestureDescription.StrokeDescription(path, 0, duration)
        val description = GestureDescription.Builder().addStroke(stroke).build()
        if (!dispatchGesture(description, null, null)) Log.w(TAG, "Gesture rejected")
    }

    private fun key(name: String) {
        val keyCode = when (name) {
            "DEL" -> KeyEvent.KEYCODE_DEL
            "ENTER" -> KeyEvent.KEYCODE_ENTER
            "LEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
            "RIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "UP" -> KeyEvent.KEYCODE_DPAD_UP
            "DOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
            else -> error("Unknown key")
        }
        val connection = inputMethod?.currentInputConnection
        if (connection == null) {
            Log.w(TAG, "No focused text input")
            return
        }
        connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    companion object {
        private const val TAG = "PhoneDock"
        @Volatile var instance: ControlService? = null
            private set
    }
}
