package com.limelight.ui.controller

import android.preference.PreferenceManager
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.limelight.platform.StreamDiagnostics
import com.limelight.platform.StreamInputSink
import com.limelight.platform.StreamTouchpadController
import kotlinx.coroutines.delay

/**
 * Mounts either [LiveStreamControllerOverlay] (for GameStreaming & ControllerOnly)
 * or [LiveRemoteDesktopOverlay] (for RemoteDesktop) inside [com.limelight.ui.StreamingActivity].
 */
object LiveStreamOverlayHost {
    const val EXTRA_OPERATING_MODE = "MoonlightRustOperatingMode"
    const val MODE_GAME_STREAMING = "game_streaming"
    const val MODE_REMOTE_DESKTOP = "remote_desktop"
    const val MODE_CONTROLLER_ONLY = "controller_only"

    fun attachSink(
        activity: ComponentActivity,
        rootContainer: FrameLayout,
        operatingMode: String?,
        sinkSupplier: () -> StreamInputSink?,
        touchpadController: StreamTouchpadController? = null,
        onToggleKeyboard: () -> Unit,
        onDisconnect: () -> Unit,
    ): LiveInputDispatcher {
        val dispatcher = LiveInputDispatcher(
            connProvider = sinkSupplier,
            onInvokeKeyboard = onToggleKeyboard,
        )
        val touchpad = touchpadController ?: StreamTouchpadController(sinkSupplier)
        val isRemoteDesktop = operatingMode == MODE_REMOTE_DESKTOP
        val composeView = ComposeView(activity).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                Box(modifier = Modifier.fillMaxSize()) {
                    if (isRemoteDesktop) {
                        LiveRemoteDesktopOverlay(
                            connProvider = sinkSupplier,
                            touchpadController = touchpad,
                            onToggleKeyboard = onToggleKeyboard,
                            onDisconnect = onDisconnect,
                        )
                    } else {
                        LiveStreamControllerOverlay(
                            dispatcher = dispatcher,
                            touchpadController = touchpad,
                            onToggleKeyboard = onToggleKeyboard,
                            onDisconnect = onDisconnect,
                        )
                    }
                    LivePerfOverlayHud(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 10.dp, end = 12.dp),
                    )
                }
            }
        }
        rootContainer.addView(
            composeView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        return dispatcher
    }
}

@Composable
private fun LivePerfOverlayHud(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val enabled = remember {
        PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean("checkbox_enable_perf_overlay", false)
    }
    if (!enabled) return

    var text by remember { mutableStateOf(StreamDiagnostics.perfOverlayText()) }
    LaunchedEffect(Unit) {
        while (true) {
            text = StreamDiagnostics.perfOverlayText()
            delay(500L)
        }
    }

    Text(
        text = text,
        color = Color(0xFFE6F1FF),
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontFamily = FontFamily.Monospace,
        modifier = modifier
            .background(Color(0xA60B1018), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}
