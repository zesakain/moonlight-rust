package com.limelight.ui.controller

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import com.limelight.platform.StreamInputSink
import com.limelight.platform.StreamTouchpadController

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
