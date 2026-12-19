package com.limelight.ui

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.limelight.platform.StreamTouchpadController

/**
 * Video surface that is also a valid IME target and trackpad/mouse receiver.
 *
 * - Without [onCreateInputConnection] Android shows the keyboard but delivers nothing to the app.
 * - Without [onTouchEvent] / [onGenericMotionEvent] dragging on the video surface (when the
 *   virtual controller is OFF or with a physical mouse) produces zero cursor movement.
 */
class StreamSurfaceView(
    context: Context,
    private val onKeyFromIme: (KeyEvent) -> Boolean,
    private val onTextFromIme: (CharSequence) -> Unit,
    private val touchpadController: StreamTouchpadController? = null,
) : SurfaceView(context) {

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        return touchpadController?.onTouchEvent(event) ?: super.onTouchEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        return touchpadController?.onGenericMotionEvent(event) ?: super.onGenericMotionEvent(event)
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_NULL
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, false) {
            override fun sendKeyEvent(event: KeyEvent): Boolean = onKeyFromIme(event)

            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                if (text.isNotEmpty()) onTextFromIme(text)
                return true
            }

            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
                // Composition is committed on finish; forward nothing until then.
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength.coerceAtLeast(1)) {
                    onKeyFromIme(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                    onKeyFromIme(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
                }
                return true
            }
        }
    }
}
