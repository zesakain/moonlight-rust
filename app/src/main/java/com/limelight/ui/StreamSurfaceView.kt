package com.limelight.ui

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection

/**
 * Video surface that is also a valid IME target. Without [onCreateInputConnection] Android shows
 * the keyboard but delivers nothing to the app (the pre-fix behaviour of the "KB" buttons).
 *
 * Mirrors upstream Moonlight's `StreamView`: TYPE_NULL so IMEs send raw [KeyEvent]s, with
 * `commitText` forwarded as literal text for IMEs (swipe/voice/emoji) that bypass key events.
 */
class StreamSurfaceView(
    context: Context,
    private val onKeyFromIme: (KeyEvent) -> Boolean,
    private val onTextFromIme: (CharSequence) -> Unit,
) : SurfaceView(context) {

    init {
        isFocusable = true
        isFocusableInTouchMode = true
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
