package com.limelight.ui

import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.limelight.platform.ControllerOnlyInputSink
import com.limelight.platform.ControllerPowerGuard
import com.limelight.platform.InputProtocolConstants
import com.limelight.platform.KeyEventTranslator
import com.limelight.platform.StreamDiagnostics
import com.limelight.platform.StreamTouchpadController
import com.limelight.ui.controller.LiveInputDispatcher
import com.limelight.ui.controller.LiveStreamOverlayHost

/**
 * Genuine Controller-Only Mode Activity.
 *
 * Connects directly to `moonlight-controller-host` over ChaCha20-Poly1305 encrypted UDP with
 * ZERO video decoding, ZERO audio playback, and ZERO Sunshine RTSP session.
 */
class ControllerOnlyActivity : ComponentActivity() {
    private lateinit var rootContainer: FrameLayout
    private lateinit var inputSurface: StreamSurfaceView
    private var sink: ControllerOnlyInputSink? = null
    private var inputDispatcher: LiveInputDispatcher? = null
    private var powerGuard: ControllerPowerGuard? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveFullscreen()

        val host = intent.getStringExtra(EXTRA_HOST)?.trim().orEmpty()
        val port = intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)
        val secret = intent.getStringExtra(EXTRA_SECRET).orEmpty()

        if (host.isBlank() || secret.length < 8) {
            Toast.makeText(this, "Invalid host or pairing secret (min 8 chars)", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        StreamDiagnostics.reset()
        StreamDiagnostics.transition("STARTING", "controller_only @ $host:$port")
        powerGuard = ControllerPowerGuard(this).also { it.acquire() }

        val udpSink = ControllerOnlyInputSink(host, port, secret)
        sink = udpSink

        val sinkSupplier = { if (udpSink.isConnected) udpSink else null }
        val touchpadController = StreamTouchpadController(sinkSupplier)

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0A0D14"))
        }
        inputSurface = StreamSurfaceView(
            context = this,
            onKeyFromIme = { ev -> dispatchKeyEvent(ev) },
            onTextFromIme = { text -> udpSink.sendUtf8Text(text.toString()) },
            touchpadController = touchpadController,
        )
        rootContainer.addView(
            inputSurface,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        setContentView(rootContainer)

        inputDispatcher = LiveStreamOverlayHost.attachSink(
            activity = this,
            rootContainer = rootContainer,
            operatingMode = LiveStreamOverlayHost.MODE_CONTROLLER_ONLY,
            sinkSupplier = sinkSupplier,
            touchpadController = touchpadController,
            onToggleKeyboard = { toggleSoftwareKeyboard() },
            onDisconnect = {
                cleanupSession()
                finish()
            },
        )

        // Connect off the main thread (DNS resolution / UDP bind).
        Thread {
            val ok = udpSink.connect()
            runOnUiThread {
                if (ok) {
                    Toast.makeText(
                        this,
                        "Controller-Only connected (UDP $host:$port · no video/audio)",
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    Toast.makeText(
                        this,
                        "Controller-Only failed to connect to $host:$port",
                        Toast.LENGTH_LONG,
                    ).show()
                    finish()
                }
            }
        }.start()
    }

    override fun onPause() {
        super.onPause()
        inputDispatcher?.releaseAll()
        sink?.releaseAll()
    }

    override fun onDestroy() {
        super.onDestroy()
        cleanupSession()
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val activeSink = sink?.takeIf { it.isConnected }
        if (activeSink != null && (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)) {
            val vk = KeyEventTranslator.toWindowsVk(event.keyCode)
            if (vk != 0) {
                val action = if (event.action == KeyEvent.ACTION_DOWN) {
                    InputProtocolConstants.KEY_DOWN
                } else {
                    InputProtocolConstants.KEY_UP
                }
                activeSink.sendKeyboardInput(
                    (0x8000 or vk).toShort(),
                    action,
                    KeyEventTranslator.modifierByte(event.metaState),
                    0,
                )
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun cleanupSession() {
        inputDispatcher?.releaseAll()
        inputDispatcher?.destroy()
        inputDispatcher = null
        sink?.close()
        sink = null
        powerGuard?.release()
        powerGuard = null
        StreamDiagnostics.dumpToLogcat("controllerOnlyStop")
    }

    private fun toggleSoftwareKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        inputSurface.requestFocus()
        if (!imm.showSoftInput(inputSurface, InputMethodManager.SHOW_IMPLICIT)) {
            @Suppress("DEPRECATION")
            imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
        }
    }

    private fun applyImmersiveFullscreen() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    companion object {
        const val EXTRA_HOST = "ControllerOnlyHost"
        const val EXTRA_PORT = "ControllerOnlyPort"
        const val EXTRA_SECRET = "ControllerOnlySecret"
        const val DEFAULT_PORT = 48099
    }
}
