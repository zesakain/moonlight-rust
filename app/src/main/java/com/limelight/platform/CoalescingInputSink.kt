package com.limelight.platform

import android.util.Log
import java.util.ArrayDeque

/**
 * Non-blocking, bounded, coalescing [StreamInputSink] wrapper for Controller-Only Mode.
 *
 * Prevents high-frequency touch/analog stick events (120–240 Hz) from blocking the Android UI
 * thread or overflowing native input queues during long sessions:
 * - Analog/gamepad state: single-slot latest-state coalescing + identical-frame deduplication.
 * - Relative mouse & scroll: saturating delta accumulation.
 * - Discrete events (keyboard, mouse buttons, text): bounded FIFO (64) with drop-oldest policy.
 *
 * Used exclusively by Controller-Only Mode; normal/high-bandwidth video mode is untouched.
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
    )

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

    private val worker = Thread({ drainLoop() }, "ControllerOnlyInputTx").apply {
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
            // Skip exact duplicates when nothing is pending to eliminate redundant JNI traffic.
            if (latestGamepad == null && frame == lastSentGamepad) return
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

            try {
                for (ev in discreteBatch) {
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
                }
                gamepad?.let { g ->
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
                }
                if (mouseDx != 0 || mouseDy != 0) {
                    delegate.sendMouseMove(mouseDx.toShort(), mouseDy.toShort())
                }
                if (scrollV != 0) {
                    delegate.sendMouseHighResScroll(scrollV.toShort())
                }
                if (scrollH != 0) {
                    delegate.sendMouseHighResHScroll(scrollH.toShort())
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
    }
}
