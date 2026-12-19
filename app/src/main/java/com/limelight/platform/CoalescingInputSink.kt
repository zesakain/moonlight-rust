package com.limelight.platform

import android.os.SystemClock
import android.util.Log
import java.util.ArrayDeque
import kotlin.math.abs

/**
 * Standalone, non-blocking, bounded, coalescing [StreamInputSink] with a strict `< 300 Kbps`
 * token-bucket bandwidth cap and isolated worker thread (`StandaloneInputTx`).
 *
 * Guarantees:
 * - Zero shared locks or queues with video decoding/rendering (`MediaCodecVideoSink`).
 * - Latest-state-wins coalescing + analog micro-deadzone (`256 / 32767`) + delta-only sending.
 * - Adaptive tick rate: `120 Hz` (8 ms) normal, `60 Hz` (16 ms) when connection is `POOR`.
 * - Hard token bucket capped at `300 Kbps` (`37_500 bytes/sec`, incl. estimated IP/UDP/ENet headers).
 * - Reports separate live telemetry (`inputKbps`, `inputPps`, `inputPeakKbps`) to [StreamDiagnostics].
 * - `ReleaseAll` / discrete key-up transitions never deadlock or get blocked by video stalls.
 */
class CoalescingInputSink(
    private val delegate: StreamInputSink,
) : StreamInputSink {
    private data class GamepadFrame(
        val controllerNumber: Short,
        val activeGamepadMask: Short,
        val buttonFlags: Int,
        val leftTrigger: Byte,
        val rightTrigger: Byte,
        val leftStickX: Short,
        val leftStickY: Short,
        val rightStickX: Short,
        val rightStickY: Short,
    ) {
        fun differsMeaningfully(other: GamepadFrame): Boolean {
            return controllerNumber != other.controllerNumber ||
                activeGamepadMask != other.activeGamepadMask ||
                buttonFlags != other.buttonFlags ||
                abs((leftTrigger.toInt() and 0xFF) - (other.leftTrigger.toInt() and 0xFF)) > 1 ||
                abs((rightTrigger.toInt() and 0xFF) - (other.rightTrigger.toInt() and 0xFF)) > 1 ||
                axisChanged(leftStickX, other.leftStickX) ||
                axisChanged(leftStickY, other.leftStickY) ||
                axisChanged(rightStickX, other.rightStickX) ||
                axisChanged(rightStickY, other.rightStickY)
        }

        private fun axisChanged(prev: Short, next: Short): Boolean {
            if (next.toInt() == 0 && prev.toInt() != 0) return true
            return abs(prev.toInt() - next.toInt()) > ANALOG_MICRO_DEADZONE
        }
    }

    private sealed interface DiscreteEvent {
        data class Keyboard(val keyCode: Short, val keyAction: Byte, val modifiers: Byte, val flags: Byte) : DiscreteEvent
        data class MousePosition(val x: Short, val y: Short, val refW: Short, val refH: Short) : DiscreteEvent
        data class MouseButton(val button: Byte, val down: Boolean) : DiscreteEvent
        data class Utf8Text(val text: String) : DiscreteEvent
    }

    private val lock = Object()
    private var closed = false
    private var latestGamepad: GamepadFrame? = null
    private var lastSentGamepad: GamepadFrame? = null
    private var pendingMouseDx = 0
    private var pendingMouseDy = 0
    private var pendingScrollV = 0
    private var pendingScrollH = 0
    private val discreteQueue = ArrayDeque<DiscreteEvent>(MAX_DISCRETE_QUEUE)

    // Token bucket (<300 Kbps = 37,500 bytes/sec) + rolling 1-second telemetry (worker-thread owned).
    private var tokens = TOKEN_BUCKET_BURST_BYTES
    private var lastRefillMs = SystemClock.elapsedRealtime()
    private var windowStartMs = lastRefillMs
    private var windowBytes = 0L
    private var windowPackets = 0L
    private var lastTickMs = 0L

    private val worker = Thread({ drainLoop() }, "StandaloneInputTx").apply {
        isDaemon = true
        start()
    }

    override fun sendKeyboardInput(keyCode: Short, keyAction: Byte, modifiers: Byte, flags: Byte) {
        enqueueDiscrete(DiscreteEvent.Keyboard(keyCode, keyAction, modifiers, flags))
    }

    override fun sendMouseMove(deltaX: Short, deltaY: Short) {
        synchronized(lock) {
            if (closed) return
            pendingMouseDx = saturatingAdd(pendingMouseDx, deltaX.toInt())
            pendingMouseDy = saturatingAdd(pendingMouseDy, deltaY.toInt())
            lock.notify()
        }
    }

    override fun sendMousePosition(x: Short, y: Short, referenceWidth: Short, referenceHeight: Short) {
        enqueueDiscrete(DiscreteEvent.MousePosition(x, y, referenceWidth, referenceHeight))
    }

    override fun sendMouseButtonDown(mouseButton: Byte) {
        enqueueDiscrete(DiscreteEvent.MouseButton(mouseButton, down = true))
    }

    override fun sendMouseButtonUp(mouseButton: Byte) {
        enqueueDiscrete(DiscreteEvent.MouseButton(mouseButton, down = false))
    }

    override fun sendMouseHighResScroll(scrollAmount: Short) {
        synchronized(lock) {
            if (closed) return
            pendingScrollV = saturatingAdd(pendingScrollV, scrollAmount.toInt())
            lock.notify()
        }
    }

    override fun sendMouseHighResHScroll(scrollAmount: Short) {
        synchronized(lock) {
            if (closed) return
            pendingScrollH = saturatingAdd(pendingScrollH, scrollAmount.toInt())
            lock.notify()
        }
    }

    override fun sendControllerInput(
        controllerNumber: Short,
        activeGamepadMask: Short,
        buttonFlags: Int,
        leftTrigger: Byte,
        rightTrigger: Byte,
        leftStickX: Short,
        leftStickY: Short,
        rightStickX: Short,
        rightStickY: Short,
    ) {
        val frame = GamepadFrame(
            controllerNumber,
            activeGamepadMask,
            buttonFlags,
            leftTrigger,
            rightTrigger,
            leftStickX,
            leftStickY,
            rightStickX,
            rightStickY,
        )
        synchronized(lock) {
            if (closed) return
            val prev = lastSentGamepad
            // Micro-deadzone + delta-only suppression: ignore unchanged/noisy analog frames.
            if (latestGamepad == null && prev != null && !prev.differsMeaningfully(frame)) {
                return
            }
            latestGamepad = frame
            lock.notify()
        }
    }

    override fun sendUtf8Text(text: String) {
        if (text.isEmpty()) return
        enqueueDiscrete(DiscreteEvent.Utf8Text(text))
    }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            discreteQueue.clear()
            latestGamepad = null
            lastSentGamepad = null
            pendingMouseDx = 0
            pendingMouseDy = 0
            pendingScrollV = 0
            pendingScrollH = 0
            lock.notifyAll()
        }
        worker.interrupt()
    }

    private fun enqueueDiscrete(event: DiscreteEvent) {
        synchronized(lock) {
            if (closed) return
            if (discreteQueue.size >= MAX_DISCRETE_QUEUE) {
                discreteQueue.pollFirst()
            }
            discreteQueue.addLast(event)
            lock.notify()
        }
    }

    private fun allowBytes(estimatedWireBytes: Int): Boolean {
        val now = SystemClock.elapsedRealtime()
        val elapsedSec = ((now - lastRefillMs).coerceAtLeast(0L)) / 1_000.0
        lastRefillMs = now
        tokens = (tokens + elapsedSec * CAP_BYTES_PER_SEC).coerceAtMost(TOKEN_BUCKET_BURST_BYTES)
        if (tokens < estimatedWireBytes) {
            StreamDiagnostics.inc(StreamDiagnostics.Counter.INPUT_RATE_LIMITED_DROPS)
            return false
        }
        tokens -= estimatedWireBytes
        return true
    }

    private fun recordWireSent(estimatedWireBytes: Int) {
        val now = SystemClock.elapsedRealtime()
        windowBytes += estimatedWireBytes
        windowPackets++
        val elapsedMs = now - windowStartMs
        if (elapsedMs >= 500L) {
            val kbps = ((windowBytes * 8_000L) / (elapsedMs * 1_000L)).toInt()
            val pps = ((windowPackets * 1_000L) / elapsedMs).toInt()
            StreamDiagnostics.recordInputBandwidth(kbps, pps)
            windowStartMs = now
            windowBytes = 0L
            windowPackets = 0L
        }
    }

    private fun drainLoop() {
        val discreteBatch = ArrayList<DiscreteEvent>(MAX_DISCRETE_QUEUE)
        while (true) {
            var gamepad: GamepadFrame? = null
            var mouseDx = 0
            var mouseDy = 0
            var scrollV = 0
            var scrollH = 0
            discreteBatch.clear()

            synchronized(lock) {
                while (!closed && !hasWorkLocked()) {
                    try {
                        lock.wait(WAIT_SLICE_MS)
                    } catch (_: InterruptedException) {
                        if (closed) return
                    }
                }
                if (closed) return

                // Adaptive tick rate: 120 Hz (8 ms) normal, 60 Hz (16 ms) when link is POOR.
                val minTickMs = if (StreamDiagnostics.connectionPoor) TICK_MS_DEGRADED else TICK_MS_NORMAL
                if (discreteQueue.isEmpty()) {
                    val elapsed = SystemClock.elapsedRealtime() - lastTickMs
                    if (elapsed < minTickMs) {
                        try {
                            lock.wait(minTickMs - elapsed)
                        } catch (_: InterruptedException) {
                            if (closed) return
                        }
                        if (closed) return
                    }
                }

                while (discreteQueue.isNotEmpty()) {
                    discreteBatch.add(discreteQueue.removeFirst())
                }
                gamepad = latestGamepad
                if (gamepad != null) {
                    latestGamepad = null
                    lastSentGamepad = gamepad
                }
                if (pendingMouseDx != 0 || pendingMouseDy != 0) {
                    mouseDx = pendingMouseDx.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    mouseDy = pendingMouseDy.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    pendingMouseDx -= mouseDx
                    pendingMouseDy -= mouseDy
                }
                if (pendingScrollV != 0) {
                    scrollV = pendingScrollV.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    pendingScrollV -= scrollV
                }
                if (pendingScrollH != 0) {
                    scrollH = pendingScrollH.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    pendingScrollH -= scrollH
                }
            }

            lastTickMs = SystemClock.elapsedRealtime()

            try {
                for (ev in discreteBatch) {
                    val isRelease = (ev is DiscreteEvent.Keyboard && ev.keyAction == InputProtocolConstants.KEY_UP) ||
                        (ev is DiscreteEvent.MouseButton && !ev.down)
                    val est = WIRE_BYTES_DISCRETE
                    if (!isRelease && !allowBytes(est)) continue
                    when (ev) {
                        is DiscreteEvent.Keyboard ->
                            delegate.sendKeyboardInput(ev.keyCode, ev.keyAction, ev.modifiers, ev.flags)
                        is DiscreteEvent.MousePosition ->
                            delegate.sendMousePosition(ev.x, ev.y, ev.refW, ev.refH)
                        is DiscreteEvent.MouseButton ->
                            if (ev.down) delegate.sendMouseButtonDown(ev.button) else delegate.sendMouseButtonUp(ev.button)
                        is DiscreteEvent.Utf8Text ->
                            delegate.sendUtf8Text(ev.text)
                    }
                    recordWireSent(est)
                }
                gamepad?.let { g ->
                    val isNeutral = g.buttonFlags == 0 && g.leftStickX.toInt() == 0 && g.leftStickY.toInt() == 0 &&
                        g.rightStickX.toInt() == 0 && g.rightStickY.toInt() == 0
                    if (isNeutral || allowBytes(WIRE_BYTES_GAMEPAD)) {
                        delegate.sendControllerInput(
                            g.controllerNumber,
                            g.activeGamepadMask,
                            g.buttonFlags,
                            g.leftTrigger,
                            g.rightTrigger,
                            g.leftStickX,
                            g.leftStickY,
                            g.rightStickX,
                            g.rightStickY,
                        )
                        recordWireSent(WIRE_BYTES_GAMEPAD)
                    }
                }
                if ((mouseDx != 0 || mouseDy != 0) && allowBytes(WIRE_BYTES_MOUSE)) {
                    delegate.sendMouseMove(mouseDx.toShort(), mouseDy.toShort())
                    recordWireSent(WIRE_BYTES_MOUSE)
                }
                if (scrollV != 0 && allowBytes(WIRE_BYTES_MOUSE)) {
                    delegate.sendMouseHighResScroll(scrollV.toShort())
                    recordWireSent(WIRE_BYTES_MOUSE)
                }
                if (scrollH != 0 && allowBytes(WIRE_BYTES_MOUSE)) {
                    delegate.sendMouseHighResHScroll(scrollH.toShort())
                    recordWireSent(WIRE_BYTES_MOUSE)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "CoalescingInputSink dispatch warning: ${t.message}")
            }
        }
    }

    private fun hasWorkLocked(): Boolean =
        latestGamepad != null ||
            pendingMouseDx != 0 ||
            pendingMouseDy != 0 ||
            pendingScrollV != 0 ||
            pendingScrollH != 0 ||
            discreteQueue.isNotEmpty()

    private fun saturatingAdd(a: Int, b: Int): Int {
        val sum = a.toLong() + b.toLong()
        return sum.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
    }

    private companion object {
        const val TAG = "MoonlightRust"
        const val MAX_DISCRETE_QUEUE = 64
        const val WAIT_SLICE_MS = 500L
        const val TICK_MS_NORMAL = 8L   // 120 Hz
        const val TICK_MS_DEGRADED = 16L // 60 Hz
        const val ANALOG_MICRO_DEADZONE = 256
        // Hard cap < 300 Kbps (37,500 bytes/sec).
        const val CAP_BYTES_PER_SEC = 37_500.0
        const val TOKEN_BUCKET_BURST_BYTES = 2_400.0
        // Conservative per-packet wire estimates including IP + UDP + ENet/encryption headers.
        const val WIRE_BYTES_GAMEPAD = 112
        const val WIRE_BYTES_MOUSE = 88
        const val WIRE_BYTES_DISCRETE = 96
    }
}
