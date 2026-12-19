package com.limelight.platform

import android.view.KeyEvent

/**
 * Maps Android [KeyEvent] key codes to Windows Virtual-Key codes (the values GameStream/Sunshine
 * expects, sent as `0x8000 | vk`). Replaces the legacy Java `KeyboardTranslator`.
 */
object KeyEventTranslator {
    /** Returns the Windows VK code for [keyCode] or 0 if the key has no host equivalent. */
    fun toWindowsVk(keyCode: Int): Int = when (keyCode) {
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> 0x41 + (keyCode - KeyEvent.KEYCODE_A)
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> 0x30 + (keyCode - KeyEvent.KEYCODE_0)
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> 0x60 + (keyCode - KeyEvent.KEYCODE_NUMPAD_0)
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> 0x70 + (keyCode - KeyEvent.KEYCODE_F1)
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> 0x0D
        KeyEvent.KEYCODE_DEL -> 0x08
        KeyEvent.KEYCODE_FORWARD_DEL -> 0x2E
        KeyEvent.KEYCODE_SPACE -> 0x20
        KeyEvent.KEYCODE_ESCAPE -> 0x1B
        KeyEvent.KEYCODE_TAB -> 0x09
        KeyEvent.KEYCODE_CAPS_LOCK -> 0x14
        KeyEvent.KEYCODE_SHIFT_LEFT -> 0xA0
        KeyEvent.KEYCODE_SHIFT_RIGHT -> 0xA1
        KeyEvent.KEYCODE_CTRL_LEFT -> 0xA2
        KeyEvent.KEYCODE_CTRL_RIGHT -> 0xA3
        KeyEvent.KEYCODE_ALT_LEFT -> 0xA4
        KeyEvent.KEYCODE_ALT_RIGHT -> 0xA5
        KeyEvent.KEYCODE_META_LEFT -> 0x5B
        KeyEvent.KEYCODE_META_RIGHT -> 0x5C
        KeyEvent.KEYCODE_DPAD_UP -> 0x26
        KeyEvent.KEYCODE_DPAD_DOWN -> 0x28
        KeyEvent.KEYCODE_DPAD_LEFT -> 0x25
        KeyEvent.KEYCODE_DPAD_RIGHT -> 0x27
        KeyEvent.KEYCODE_MOVE_HOME -> 0x24
        KeyEvent.KEYCODE_MOVE_END -> 0x23
        KeyEvent.KEYCODE_PAGE_UP -> 0x21
        KeyEvent.KEYCODE_PAGE_DOWN -> 0x22
        KeyEvent.KEYCODE_INSERT -> 0x2D
        KeyEvent.KEYCODE_SYSRQ -> 0x2C
        KeyEvent.KEYCODE_SCROLL_LOCK -> 0x91
        KeyEvent.KEYCODE_BREAK -> 0x13
        KeyEvent.KEYCODE_NUM_LOCK -> 0x90
        KeyEvent.KEYCODE_MINUS -> 0xBD
        KeyEvent.KEYCODE_EQUALS -> 0xBB
        KeyEvent.KEYCODE_LEFT_BRACKET -> 0xDB
        KeyEvent.KEYCODE_RIGHT_BRACKET -> 0xDD
        KeyEvent.KEYCODE_BACKSLASH -> 0xDC
        KeyEvent.KEYCODE_SEMICOLON -> 0xBA
        KeyEvent.KEYCODE_APOSTROPHE -> 0xDE
        KeyEvent.KEYCODE_GRAVE -> 0xC0
        KeyEvent.KEYCODE_COMMA -> 0xBC
        KeyEvent.KEYCODE_PERIOD -> 0xBE
        KeyEvent.KEYCODE_SLASH -> 0xBF
        KeyEvent.KEYCODE_NUMPAD_ADD -> 0x6B
        KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> 0x6D
        KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> 0x6A
        KeyEvent.KEYCODE_NUMPAD_DIVIDE -> 0x6F
        KeyEvent.KEYCODE_NUMPAD_DOT -> 0x6E
        KeyEvent.KEYCODE_MENU -> 0x5D
        else -> 0
    }

    /** GameStream modifier byte for the current meta state. */
    fun modifierByte(metaState: Int): Byte {
        var m = 0
        if (metaState and KeyEvent.META_SHIFT_ON != 0) m = m or InputProtocolConstants.MODIFIER_SHIFT.toInt()
        if (metaState and KeyEvent.META_CTRL_ON != 0) m = m or InputProtocolConstants.MODIFIER_CTRL.toInt()
        if (metaState and KeyEvent.META_ALT_ON != 0) m = m or InputProtocolConstants.MODIFIER_ALT.toInt()
        if (metaState and KeyEvent.META_META_ON != 0) m = m or InputProtocolConstants.MODIFIER_META.toInt()
        return m.toByte()
    }

    /** Characters that need Shift on a US layout when typed through the soft keyboard. */
    fun shiftedBaseKey(ch: Char): Pair<Int, Boolean>? {
        return when (ch) {
            in 'a'..'z' -> (0x41 + (ch - 'a')) to false
            in 'A'..'Z' -> (0x41 + (ch - 'A')) to true
            in '0'..'9' -> (0x30 + (ch - '0')) to false
            ')' -> 0x30 to true
            '!' -> 0x31 to true
            '@' -> 0x32 to true
            '#' -> 0x33 to true
            '$' -> 0x34 to true
            '%' -> 0x35 to true
            '^' -> 0x36 to true
            '&' -> 0x37 to true
            '*' -> 0x38 to true
            '(' -> 0x39 to true
            ' ' -> 0x20 to false
            '\n' -> 0x0D to false
            '\t' -> 0x09 to false
            '-' -> 0xBD to false
            '_' -> 0xBD to true
            '=' -> 0xBB to false
            '+' -> 0xBB to true
            '[' -> 0xDB to false
            '{' -> 0xDB to true
            ']' -> 0xDD to false
            '}' -> 0xDD to true
            '\\' -> 0xDC to false
            '|' -> 0xDC to true
            ';' -> 0xBA to false
            ':' -> 0xBA to true
            '\'' -> 0xDE to false
            '"' -> 0xDE to true
            ',' -> 0xBC to false
            '<' -> 0xBC to true
            '.' -> 0xBE to false
            '>' -> 0xBE to true
            '/' -> 0xBF to false
            '?' -> 0xBF to true
            '`' -> 0xC0 to false
            '~' -> 0xC0 to true
            else -> null
        }
    }
}
