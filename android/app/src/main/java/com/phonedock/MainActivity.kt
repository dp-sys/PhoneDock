package com.phonedock

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import org.json.JSONObject

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var scan: Button
    private lateinit var disconnect: Button
    private lateinit var accessibility: Button
    private lateinit var sendClipboard: Button
    private var pendingQr: String? = null
    private var scanning = false
    private var message = ""

    private val refresh = object : Runnable {
        override fun run() {
            updateUi()
            handler.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        val main = findViewById<View>(R.id.main)
        val padding = main.paddingTop
        main.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(padding + bars.left, padding + bars.top,
                padding + bars.right, padding + bars.bottom)
            insets
        }
        main.requestApplyInsets()
        status = findViewById(R.id.status)
        scan = findViewById(R.id.scan)
        disconnect = findViewById(R.id.disconnect)
        accessibility = findViewById(R.id.accessibility)
        sendClipboard = findViewById(R.id.send_clipboard)
        pendingQr = savedInstanceState?.getString("qr")
        scan.setOnClickListener { scanQr() }
        disconnect.setOnClickListener {
            message = ""
            stopService(Intent(this, CaptureService::class.java))
            updateUi()
        }
        accessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        sendClipboard.setOnClickListener {
            Toast.makeText(this, CaptureService.sendLocalClipboard(this), Toast.LENGTH_SHORT).show()
        }
        updateUi()
        if (savedInstanceState == null && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(refresh)
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("qr", pendingQr)
        super.onSaveInstanceState(outState)
    }

    private fun updateUi() {
        val enabled = ControlService.instance != null
        accessibility.visibility = if (enabled) View.GONE else View.VISIBLE
        scan.isEnabled = !CaptureService.active && !scanning && pendingQr == null
        disconnect.isEnabled = CaptureService.active
        sendClipboard.isEnabled = CaptureService.clipboardAvailable
        status.text = when {
            scanning -> "Scanning…"
            pendingQr != null -> "Waiting for screen capture permission…"
            message.isNotEmpty() -> message
            else -> CaptureService.status
        }
    }

    private fun scanQr() {
        message = ""
        scanning = true
        updateUi()
        try {
            val options = GmsBarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
            GmsBarcodeScanning.getClient(this, options).startScan()
                .addOnSuccessListener { barcode ->
                    scanning = false
                    try {
                        val raw = barcode.rawValue ?: error("Empty QR code")
                        validateQr(raw)
                        pendingQr = raw
                        val manager = getSystemService(MediaProjectionManager::class.java)
                        val intent = if (Build.VERSION.SDK_INT >= 34) {
                            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                        } else {
                            manager.createScreenCaptureIntent()
                        }
                        startActivityForResult(intent, CAPTURE_REQUEST)
                    } catch (exception: Exception) {
                        Log.e(TAG, "Cannot start connection", exception)
                        pendingQr = null
                        message = "Cannot connect: ${exception.message}"
                    }
                    updateUi()
                }
                .addOnCanceledListener {
                    scanning = false
                    message = "Scan canceled"
                    updateUi()
                }
                .addOnFailureListener { scanFailed(it) }
        } catch (exception: Exception) {
            scanFailed(exception)
        } catch (error: LinkageError) {
            scanFailed(error)
        }
    }

    private fun scanFailed(error: Throwable) {
        Log.e(TAG, "QR scanner failed", error)
        scanning = false
        message = "Scan failed: ${error.message ?: error.javaClass.simpleName}"
        updateUi()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != CAPTURE_REQUEST) return
        val qr = pendingQr
        pendingQr = null
        if (resultCode != RESULT_OK || data == null || qr == null) {
            message = "Screen capture canceled"
        } else {
            try {
                CaptureService.active = true
                CaptureService.status = "Connecting…"
                startForegroundService(Intent(this, CaptureService::class.java)
                    .putExtra("qr", qr).putExtra("consent", data))
            } catch (exception: Exception) {
                Log.e(TAG, "Cannot start capture service", exception)
                CaptureService.active = false
                CaptureService.status = "Connection failed: ${exception.message}"
            }
        }
        updateUi()
    }

    companion object {
        private const val TAG = "PhoneDock"
        private const val CAPTURE_REQUEST = 1

        fun validateQr(raw: String): JSONObject {
            val qr = JSONObject(raw)
            require(qr.getInt("v") == 1 && qr.getInt("port") == 8765) { "Unsupported PhoneDock QR" }
            require(qr.getString("token").matches(Regex("[0-9a-f]{32}"))) { "Invalid QR token" }
            val addresses = qr.getJSONArray("ips")
            require(addresses.length() > 0) { "Invalid IP list" }
            for (index in 0 until addresses.length()) {
                val parts = addresses.getString(index).split(".")
                require(parts.size == 4 && parts.all {
                    it.matches(Regex("[0-9]{1,3}")) && it.toInt() in 0..255
                }) { "Invalid IPv4 address" }
                require(parts[0].toInt() !in listOf(0, 127)) { "Invalid IPv4 address" }
            }
            return qr
        }
    }
}
