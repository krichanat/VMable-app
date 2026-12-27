package com.vmable.dev.input

import android.view.KeyEvent

/**
 * Android keycode -> Linux evdev keycode, used when an event has no hardware scancode
 * (soft keyboards, our own key strip). Hardware keyboards already report the Linux code in
 * KeyEvent.scanCode, which keeps the physical layout intact so Windows applies its own
 * layout (US / Thai Kedmanee) exactly like on a PC.
 */
object KeyMap {
    private val map = HashMap<Int, Int>().apply {
        val letters = "QWERTYUIOPASDFGHJKLZXCVBNM"
        val codes = intArrayOf(16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 30, 31, 32, 33, 34, 35, 36, 37, 38, 44, 45, 46, 47, 48, 49, 50)
        letters.forEachIndexed { i, c -> put(KeyEvent.KEYCODE_A + (c - 'A'), codes[i]) }
        put(KeyEvent.KEYCODE_1, 2); put(KeyEvent.KEYCODE_2, 3); put(KeyEvent.KEYCODE_3, 4)
        put(KeyEvent.KEYCODE_4, 5); put(KeyEvent.KEYCODE_5, 6); put(KeyEvent.KEYCODE_6, 7)
        put(KeyEvent.KEYCODE_7, 8); put(KeyEvent.KEYCODE_8, 9); put(KeyEvent.KEYCODE_9, 10)
        put(KeyEvent.KEYCODE_0, 11)
        put(KeyEvent.KEYCODE_ESCAPE, 1); put(KeyEvent.KEYCODE_MINUS, 12); put(KeyEvent.KEYCODE_EQUALS, 13)
        put(KeyEvent.KEYCODE_DEL, 14); put(KeyEvent.KEYCODE_TAB, 15)
        put(KeyEvent.KEYCODE_LEFT_BRACKET, 26); put(KeyEvent.KEYCODE_RIGHT_BRACKET, 27)
        put(KeyEvent.KEYCODE_ENTER, 28); put(KeyEvent.KEYCODE_CTRL_LEFT, 29)
        put(KeyEvent.KEYCODE_SEMICOLON, 39); put(KeyEvent.KEYCODE_APOSTROPHE, 40); put(KeyEvent.KEYCODE_GRAVE, 41)
        put(KeyEvent.KEYCODE_SHIFT_LEFT, 42); put(KeyEvent.KEYCODE_BACKSLASH, 43)
        put(KeyEvent.KEYCODE_COMMA, 51); put(KeyEvent.KEYCODE_PERIOD, 52); put(KeyEvent.KEYCODE_SLASH, 53)
        put(KeyEvent.KEYCODE_SHIFT_RIGHT, 54); put(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, 55)
        put(KeyEvent.KEYCODE_ALT_LEFT, 56); put(KeyEvent.KEYCODE_SPACE, 57); put(KeyEvent.KEYCODE_CAPS_LOCK, 58)
        for (i in 0 until 10) put(KeyEvent.KEYCODE_F1 + i, 59 + i)
        put(KeyEvent.KEYCODE_F11, 87); put(KeyEvent.KEYCODE_F12, 88)
        put(KeyEvent.KEYCODE_NUM_LOCK, 69); put(KeyEvent.KEYCODE_SCROLL_LOCK, 70)
        put(KeyEvent.KEYCODE_NUMPAD_7, 71); put(KeyEvent.KEYCODE_NUMPAD_8, 72); put(KeyEvent.KEYCODE_NUMPAD_9, 73)
        put(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, 74); put(KeyEvent.KEYCODE_NUMPAD_4, 75); put(KeyEvent.KEYCODE_NUMPAD_5, 76)
        put(KeyEvent.KEYCODE_NUMPAD_6, 77); put(KeyEvent.KEYCODE_NUMPAD_ADD, 78); put(KeyEvent.KEYCODE_NUMPAD_1, 79)
        put(KeyEvent.KEYCODE_NUMPAD_2, 80); put(KeyEvent.KEYCODE_NUMPAD_3, 81); put(KeyEvent.KEYCODE_NUMPAD_0, 82)
        put(KeyEvent.KEYCODE_NUMPAD_DOT, 83); put(KeyEvent.KEYCODE_NUMPAD_ENTER, 96)
        put(KeyEvent.KEYCODE_CTRL_RIGHT, 97); put(KeyEvent.KEYCODE_NUMPAD_DIVIDE, 98); put(KeyEvent.KEYCODE_SYSRQ, 99)
        put(KeyEvent.KEYCODE_ALT_RIGHT, 100); put(KeyEvent.KEYCODE_MOVE_HOME, 102); put(KeyEvent.KEYCODE_DPAD_UP, 103)
        put(KeyEvent.KEYCODE_PAGE_UP, 104); put(KeyEvent.KEYCODE_DPAD_LEFT, 105); put(KeyEvent.KEYCODE_DPAD_RIGHT, 106)
        put(KeyEvent.KEYCODE_MOVE_END, 107); put(KeyEvent.KEYCODE_DPAD_DOWN, 108); put(KeyEvent.KEYCODE_PAGE_DOWN, 109)
        put(KeyEvent.KEYCODE_INSERT, 110); put(KeyEvent.KEYCODE_FORWARD_DEL, 111)
        put(KeyEvent.KEYCODE_VOLUME_MUTE, 113); put(KeyEvent.KEYCODE_VOLUME_DOWN, 114); put(KeyEvent.KEYCODE_VOLUME_UP, 115); put(KeyEvent.KEYCODE_BREAK, 119)
        put(KeyEvent.KEYCODE_META_LEFT, 125); put(KeyEvent.KEYCODE_META_RIGHT, 126); put(KeyEvent.KEYCODE_MENU, 127)
        put(KeyEvent.KEYCODE_LANGUAGE_SWITCH, 0) // handled separately
    }

    const val KEY_LEFTCTRL = 29
    const val KEY_LEFTSHIFT = 42
    const val KEY_LEFTALT = 56
    const val KEY_LEFTMETA = 125
    const val KEY_SPACE = 57
    const val KEY_GRAVE = 41
    const val KEY_DELETE = 111
    const val KEY_TAB = 15
    const val KEY_ENTER = 28
    const val KEY_BACKSPACE = 14
    const val KEY_ESC = 1

    /** Linux keycode for [event], preferring the hardware scancode. 0 = unknown. */
    fun linuxCode(event: KeyEvent): Int {
        val sc = event.scanCode
        if (sc in 1..0x2ff && event.deviceId > 0 && !event.isVirtualKey()) return sc
        return map[event.keyCode] ?: 0
    }

    fun forKeycode(keyCode: Int): Int = map[keyCode] ?: 0

    private fun KeyEvent.isVirtualKey() = device?.isVirtual == true
}
