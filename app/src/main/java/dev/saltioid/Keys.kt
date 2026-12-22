package dev.saltioid

import android.view.KeyEvent

/** Linux key codes (input-event-codes.h) for Android's. */
object Keys {
    const val SHIFT = 42
    const val CTRL = 29
    const val ALT = 56
    const val BACK = 158
    const val META = 125
    const val VOLUME_DOWN = 114
    const val VOLUME_UP = 115

    private val letters = "a30b48c46d32e18f33g34h35i23j36k37l38m50n49o24p25q16r19s31t20u22v47w17x45y21z44"
        .let { Regex("([a-z])(\\d+)").findAll(it).associate { m -> m.groupValues[1][0] to m.groupValues[2].toInt() } }

    private val others = mapOf(
        KeyEvent.KEYCODE_ENTER to 28, KeyEvent.KEYCODE_NUMPAD_ENTER to 96, KeyEvent.KEYCODE_DEL to 14,
        KeyEvent.KEYCODE_FORWARD_DEL to 111, KeyEvent.KEYCODE_TAB to 15, KeyEvent.KEYCODE_SPACE to 57,
        KeyEvent.KEYCODE_ESCAPE to 1, KeyEvent.KEYCODE_MINUS to 12, KeyEvent.KEYCODE_EQUALS to 13,
        KeyEvent.KEYCODE_LEFT_BRACKET to 26, KeyEvent.KEYCODE_RIGHT_BRACKET to 27, KeyEvent.KEYCODE_SEMICOLON to 39,
        KeyEvent.KEYCODE_APOSTROPHE to 40, KeyEvent.KEYCODE_GRAVE to 41, KeyEvent.KEYCODE_BACKSLASH to 43,
        KeyEvent.KEYCODE_COMMA to 51, KeyEvent.KEYCODE_PERIOD to 52, KeyEvent.KEYCODE_SLASH to 53,
        KeyEvent.KEYCODE_SHIFT_LEFT to 42, KeyEvent.KEYCODE_SHIFT_RIGHT to 54, KeyEvent.KEYCODE_CTRL_LEFT to 29,
        KeyEvent.KEYCODE_CTRL_RIGHT to 97, KeyEvent.KEYCODE_ALT_LEFT to 56, KeyEvent.KEYCODE_ALT_RIGHT to 100,
        KeyEvent.KEYCODE_META_LEFT to 125, KeyEvent.KEYCODE_META_RIGHT to 126, KeyEvent.KEYCODE_CAPS_LOCK to 58,
        KeyEvent.KEYCODE_DPAD_UP to 103, KeyEvent.KEYCODE_DPAD_DOWN to 108, KeyEvent.KEYCODE_DPAD_LEFT to 105,
        KeyEvent.KEYCODE_DPAD_RIGHT to 106, KeyEvent.KEYCODE_MOVE_HOME to 102, KeyEvent.KEYCODE_MOVE_END to 107,
        KeyEvent.KEYCODE_PAGE_UP to 104, KeyEvent.KEYCODE_PAGE_DOWN to 109, KeyEvent.KEYCODE_INSERT to 110,
        KeyEvent.KEYCODE_F11 to 87, KeyEvent.KEYCODE_F12 to 88,
    )

    fun fromKeyCode(k: Int): Int = when (k) {
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> letters.getValue('a' + (k - KeyEvent.KEYCODE_A))
        KeyEvent.KEYCODE_0 -> 11
        in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 -> 2 + k - KeyEvent.KEYCODE_1
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F10 -> 59 + k - KeyEvent.KEYCODE_F1
        else -> others[k] ?: 0
    }

    /** A real keyboard already says Linux codes; on-screen ones do not. */
    fun of(e: KeyEvent): Int = if (e.scanCode in 1..248) e.scanCode else fromKeyCode(e.keyCode)
}
