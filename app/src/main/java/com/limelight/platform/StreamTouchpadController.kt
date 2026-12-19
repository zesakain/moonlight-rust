package com.limelight.platform

import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import com.limelight.platform.StreamDiagnostics.Counter
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Original-Moonlight-parity touchscreen trackpad & physical mouse handler.
 *
 * Gestures on the video surface (and on unhit empty space of the virtual controller overlay):
 * - 1-finger drag: relative mouse cursor movement (with fractional accumulator for fine control)
 * - 1-finger tap: left mouse click
 * - 2-finger tap: right mouse click
 * - 2-finger drag: vertical / horizontal high-res scroll
 * - Physical mouse / trackpad (`SOURCE_MOUSE`): hover/drag move, buttons, and wheel scroll
 */
class StreamTouchpadController(
    private val sinkProvider: () -> StreamInputSink?,
    var sensitivity: Float = 1.25f,
) {
    private var primaryPointerId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downTimeMs = 0L
    private var maxPointers = 0
    private var moved = false

    // Fractional accumulators prevent slow drags from rounding to 0.
    private var accumDx = 0f
    private var accumDy = 0f
    private var scrollAccumX = 0f
    private var scrollAccumY = 0f

    // Track last physical mouse position for relative delta if not captured
    private var lastMouseX = Float.NaN
    private var lastMouseY = Float.NaN

    private fun sinkOrDrop(): StreamInputSink? {
        val s = sinkProvider()
        if (s == null) {
            StreamDiagnostics.inc(Counter.SINK_UNAVAILABLE_DROPS)
            StreamDiagnostics.warnRateLimited(
                "touchpad_sink_null",
                "Touchpad mouse input DROPPED: sink unavailable (state=${StreamDiagnostics.sessionState})",
            )
        } else {
            StreamDiagnostics.inc(Counter.SINK_AVAILABLE)
        }
        return s
    }

    fun onTouchEvent(event: MotionEvent): Boolean {
        if ((event.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE) {
            return handleMouseTouchEvent(event)
        }
        StreamDiagnostics.inc(Counter.TOUCH_EVENTS)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                primaryPointerId = event.getPointerId(0)
                downX = event.x
                downY = event.y
                lastX = downX
                lastY = downY
                downTimeMs = event.eventTime
                maxPointers = 1
                moved = false
                accumDx = 0f
                accumDy = 0f
                scrollAccumX = 0f
                scrollAccumY = 0f
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount > maxPointers) maxPointers = event.pointerCount
                val idx = event.findPointerIndex(primaryPointerId)
                if (idx >= 0) {
                    lastX = event.getX(idx)
                    lastY = event.getY(idx)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(primaryPointerId)
                if (idx < 0) return true
                val curX = event.getX(idx)
                val curY = event.getY(idx)
                val dx = curX - lastX
                val dy = curY - lastY
                lastX = curX
                lastY = curY

                if (!moved && hypot(curX - downX, curY - downY) > TOUCH_SLOP_PX) {
                    moved = true
                }
                if (moved) {
                    if (event.pointerCount >= 2) {
                        sendScrollDelta(dx, dy)
                    } else {
                        sendRelativeMove(dx, dy)
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                val elapsed = event.eventTime - downTimeMs
                if (!moved && elapsed < TAP_TIMEOUT_MS) {
                    val sink = sinkOrDrop()
                    if (sink != null) {
                        StreamDiagnostics.inc(Counter.INPUT_EVENTS_GENERATED)
                        val btn = if (maxPointers >= 2) {
                            InputProtocolConstants.MOUSE_RIGHT
                        } else {
                            InputProtocolConstants.MOUSE_LEFT
                        }
                        sink.sendMouseButtonDown(btn)
                        sink.sendMouseButtonUp(btn)
                    }
                }
                reset()
            }
            MotionEvent.ACTION_CANCEL -> reset()
        }
        return true
    }

    fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if ((event.source and InputDevice.SOURCE_CLASS_POINTER) == 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE -> {
                val x = event.x
                val y = event.y
                if (!lastMouseX.isNaN() && !lastMouseY.isNaN()) {
                    sendRelativeMove(x - lastMouseX, y - lastMouseY)
                }
                lastMouseX = x
                lastMouseY = y
                return true
            }
            MotionEvent.ACTION_SCROLL -> {
                val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                val h = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
                val sink = sinkOrDrop() ?: return true
                if (v != 0f) {
                    sink.sendMouseHighResScroll((v * 120f).roundToInt().coerceIn(-32768, 32767).toShort())
                }
                if (h != 0f) {
                    sink.sendMouseHighResHScroll((h * 120f).roundToInt().coerceIn(-32768, 32767).toShort())
                }
                return true
            }
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                val down = event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS
                val actionBtn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    event.actionButton
                } else {
                    event.buttonState
                }
                val btn = when (actionBtn) {
                    MotionEvent.BUTTON_PRIMARY -> InputProtocolConstants.MOUSE_LEFT
                    MotionEvent.BUTTON_SECONDARY -> InputProtocolConstants.MOUSE_RIGHT
                    MotionEvent.BUTTON_TERTIARY -> InputProtocolConstants.MOUSE_MIDDLE
                    else -> return false
                }
                val sink = sinkOrDrop() ?: return true
                if (down) sink.sendMouseButtonDown(btn) else sink.sendMouseButtonUp(btn)
                return true
            }
        }
        return false
    }

    private fun handleMouseTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastMouseX = event.x
                lastMouseY = event.y
                val sink = sinkOrDrop() ?: return true
                val btn = when (event.buttonState) {
                    MotionEvent.BUTTON_SECONDARY -> InputProtocolConstants.MOUSE_RIGHT
                    MotionEvent.BUTTON_TERTIARY -> InputProtocolConstants.MOUSE_MIDDLE
                    else -> InputProtocolConstants.MOUSE_LEFT
                }
                sink.sendMouseButtonDown(btn)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!lastMouseX.isNaN() && !lastMouseY.isNaN()) {
                    sendRelativeMove(event.x - lastMouseX, event.y - lastMouseY)
                }
                lastMouseX = event.x
                lastMouseY = event.y
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val sink = sinkOrDrop() ?: return true
                sink.sendMouseButtonUp(InputProtocolConstants.MOUSE_LEFT)
                sink.sendMouseButtonUp(InputProtocolConstants.MOUSE_RIGHT)
                sink.sendMouseButtonUp(InputProtocolConstants.MOUSE_MIDDLE)
                return true
            }
        }
        return false
    }

    /** Relative cursor move from pixel delta (usable both by MotionEvent and Compose pointerInput). */
    fun sendRelativeMove(dxPx: Float, dyPx: Float) {
        accumDx += dxPx * sensitivity
        accumDy += dyPx * sensitivity
        val sx = accumDx.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        val sy = accumDy.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        if (sx != 0 || sy != 0) {
            accumDx -= sx
            accumDy -= sy
            val sink = sinkOrDrop() ?: return
            StreamDiagnostics.inc(Counter.INPUT_EVENTS_GENERATED)
            sink.sendMouseMove(sx.toShort(), sy.toShort())
        }
    }

    fun sendScrollDelta(dxPx: Float, dyPx: Float) {
        scrollAccumX += dxPx * SCROLL_SCALE
        scrollAccumY += dyPx * SCROLL_SCALE
        val sx = scrollAccumX.toInt()
        val sy = scrollAccumY.toInt()
        if (abs(sy) >= 15) {
            scrollAccumY -= sy
            sinkOrDrop()?.sendMouseHighResScroll(sy.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        }
        if (abs(sx) >= 15) {
            scrollAccumX -= sx
            sinkOrDrop()?.sendMouseHighResHScroll((-sx).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        }
    }

    fun sendLeftClick() {
        val sink = sinkOrDrop() ?: return
        StreamDiagnostics.inc(Counter.INPUT_EVENTS_GENERATED)
        sink.sendMouseButtonDown(InputProtocolConstants.MOUSE_LEFT)
        sink.sendMouseButtonUp(InputProtocolConstants.MOUSE_LEFT)
    }

    fun sendRightClick() {
        val sink = sinkOrDrop() ?: return
        StreamDiagnostics.inc(Counter.INPUT_EVENTS_GENERATED)
        sink.sendMouseButtonDown(InputProtocolConstants.MOUSE_RIGHT)
        sink.sendMouseButtonUp(InputProtocolConstants.MOUSE_RIGHT)
    }

    private fun reset() {
        primaryPointerId = MotionEvent.INVALID_POINTER_ID
        maxPointers = 0
        moved = false
        accumDx = 0f
        accumDy = 0f
        scrollAccumX = 0f
        scrollAccumY = 0f
    }

    private companion object {
        const val TOUCH_SLOP_PX = 14f
        const val TAP_TIMEOUT_MS = 280L
        const val SCROLL_SCALE = 1.5f
    }
}
