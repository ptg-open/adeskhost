package dev.adeskhost

import android.view.KeyEvent

internal data class DesktopKey(val code: Int, val shift: Boolean = false, val modifier: Int = 0)
internal data class DesktopPointer(val buttons: Int, val scroll: Int)

internal object DesktopKeys {
    const val META_MASK = KeyEvent.META_SHIFT_ON or KeyEvent.META_CTRL_ON or
        KeyEvent.META_ALT_ON or KeyEvent.META_META_ON

    private val leftShift = DesktopKey(KeyEvent.KEYCODE_SHIFT_LEFT, modifier = KeyEvent.META_SHIFT_ON)
    private val rightShift = DesktopKey(KeyEvent.KEYCODE_SHIFT_RIGHT, modifier = KeyEvent.META_SHIFT_ON)
    private val leftControl = DesktopKey(KeyEvent.KEYCODE_CTRL_LEFT, modifier = KeyEvent.META_CTRL_ON)
    private val rightControl = DesktopKey(KeyEvent.KEYCODE_CTRL_RIGHT, modifier = KeyEvent.META_CTRL_ON)
    private val leftAlt = DesktopKey(KeyEvent.KEYCODE_ALT_LEFT, modifier = KeyEvent.META_ALT_ON)
    private val rightAlt = DesktopKey(KeyEvent.KEYCODE_ALT_RIGHT, modifier = KeyEvent.META_ALT_ON)
    private val leftMeta = DesktopKey(KeyEvent.KEYCODE_META_LEFT, modifier = KeyEvent.META_META_ON)
    private val rightMeta = DesktopKey(KeyEvent.KEYCODE_META_RIGHT, modifier = KeyEvent.META_META_ON)
    private val special = mapOf(
        0xff08 to DesktopKey(KeyEvent.KEYCODE_DEL),
        0xff09 to DesktopKey(KeyEvent.KEYCODE_TAB),
        0xff0d to DesktopKey(KeyEvent.KEYCODE_ENTER),
        0xff1b to DesktopKey(KeyEvent.KEYCODE_ESCAPE),
        0xff50 to DesktopKey(KeyEvent.KEYCODE_MOVE_HOME),
        0xff51 to DesktopKey(KeyEvent.KEYCODE_DPAD_LEFT),
        0xff52 to DesktopKey(KeyEvent.KEYCODE_DPAD_UP),
        0xff53 to DesktopKey(KeyEvent.KEYCODE_DPAD_RIGHT),
        0xff54 to DesktopKey(KeyEvent.KEYCODE_DPAD_DOWN),
        0xff55 to DesktopKey(KeyEvent.KEYCODE_PAGE_UP),
        0xff56 to DesktopKey(KeyEvent.KEYCODE_PAGE_DOWN),
        0xff57 to DesktopKey(KeyEvent.KEYCODE_MOVE_END),
        0xff58 to DesktopKey(KeyEvent.KEYCODE_DPAD_CENTER),
        0xff63 to DesktopKey(KeyEvent.KEYCODE_INSERT),
        0xff8d to DesktopKey(KeyEvent.KEYCODE_NUMPAD_ENTER),
        0xffe1 to leftShift, 0xffe2 to rightShift,
        0xffe3 to leftControl, 0xffe4 to rightControl,
        0xffe7 to leftMeta, 0xffe8 to rightMeta,
        0xffe9 to leftAlt, 0xffea to rightAlt,
        0xffeb to leftMeta, 0xffec to rightMeta,
        0xffff to DesktopKey(KeyEvent.KEYCODE_FORWARD_DEL),
    )
    private const val DIGIT_SHIFT = ")!@#$%^&*("
    private const val PLAIN_PUNCTUATION = "`-=[]\\;',./"
    private const val SHIFT_PUNCTUATION = "~_+{}|:\"<>?"
    private val punctuation = intArrayOf(
        KeyEvent.KEYCODE_GRAVE, KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_EQUALS,
        KeyEvent.KEYCODE_LEFT_BRACKET, KeyEvent.KEYCODE_RIGHT_BRACKET, KeyEvent.KEYCODE_BACKSLASH,
        KeyEvent.KEYCODE_SEMICOLON, KeyEvent.KEYCODE_APOSTROPHE, KeyEvent.KEYCODE_COMMA,
        KeyEvent.KEYCODE_PERIOD, KeyEvent.KEYCODE_SLASH,
    )

    fun fromKeysym(symbol: Int): DesktopKey? {
        special[symbol]?.let { return it }
        return when (symbol) {
            in 0xffbe..0xffc9 -> DesktopKey(KeyEvent.KEYCODE_F1 + symbol - 0xffbe)
            in 0xffb0..0xffb9 -> DesktopKey(KeyEvent.KEYCODE_NUMPAD_0 + symbol - 0xffb0)
            in 'a'.code..'z'.code -> DesktopKey(KeyEvent.KEYCODE_A + symbol - 'a'.code)
            in 'A'.code..'Z'.code -> DesktopKey(KeyEvent.KEYCODE_A + symbol - 'A'.code, shift = true)
            in '0'.code..'9'.code -> DesktopKey(KeyEvent.KEYCODE_0 + symbol - '0'.code)
            ' '.code -> DesktopKey(KeyEvent.KEYCODE_SPACE)
            in 0x20..0x7e -> {
                val char = symbol.toChar()
                val digits = DIGIT_SHIFT.indexOf(char)
                val plain = PLAIN_PUNCTUATION.indexOf(char)
                val shifted = SHIFT_PUNCTUATION.indexOf(char)
                when {
                    digits >= 0 -> DesktopKey(KeyEvent.KEYCODE_0 + digits, shift = true)
                    plain >= 0 -> DesktopKey(punctuation[plain])
                    shifted >= 0 -> DesktopKey(punctuation[shifted], shift = true)
                    else -> null
                }
            }
            else -> null
        }
    }

    fun allowed(code: Int): Boolean =
        code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z ||
            code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ||
            code in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 ||
            code in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 ||
            code == KeyEvent.KEYCODE_SPACE || code in punctuation || special.values.any { it.code == code }
}

internal fun desktopPointer(previous: Int, current: Int): DesktopPointer {
    val buttons = (current and 1) or ((current and 2) shl 1) or ((current and 4) shr 1)
    val newBits = current and previous.inv()
    val scroll = when {
        newBits and 8 != 0 -> 1
        newBits and 16 != 0 -> -1
        else -> 0
    }
    return DesktopPointer(buttons, scroll)
}
