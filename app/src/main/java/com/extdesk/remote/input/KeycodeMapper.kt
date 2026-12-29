package com.extdesk.remote.input

import android.view.KeyEvent
import com.limelight.nvstream.input.KeyboardPacket

/**
 * Translates USB HID Usage IDs (Route 1), Linux Evdev KEY_* codes (Route 2),
 * and Android KeyEvent.KEYCODE_* (Route 3) into standard Windows Virtual-Key (VK_*)
 * codes expected by Sunshine / Apollo / Moonlight.
 */
object KeycodeMapper {

    fun vkToMoonlightModifierBit(vk: Int): Int = when (vk) {
        0x10, 0xA0, 0xA1 -> KeyboardPacket.MODIFIER_SHIFT.toInt()
        0x11, 0xA2, 0xA3 -> KeyboardPacket.MODIFIER_CTRL.toInt()
        0x12, 0xA4, 0xA5 -> KeyboardPacket.MODIFIER_ALT.toInt()
        0x5B, 0x5C -> KeyboardPacket.MODIFIER_META.toInt()
        else -> 0
    }

    /** USB HID Usage Page 0x07 -> Windows VK */
    fun usbHidToWindowsVk(usage: Int): Int = when (usage) {
        in 0x04..0x1D -> 0x41 + (usage - 0x04) // A..Z
        in 0x1E..0x26 -> 0x31 + (usage - 0x1E) // 1..9
        0x27 -> 0x30 // 0
        0x28 -> 0x0D // Enter
        0x29 -> 0x1B // Esc
        0x2A -> 0x08 // Backspace
        0x2B -> 0x09 // Tab
        0x2C -> 0x20 // Space
        0x2D -> 0xBD // - _
        0x2E -> 0xBB // = +
        0x2F -> 0xDB // [ {
        0x30 -> 0xDD // ] }
        0x31, 0x32 -> 0xDC // \ |
        0x33 -> 0xBA // ; :
        0x34 -> 0xDE // ' "
        0x35 -> 0xC0 // ` ~
        0x36 -> 0xBC // , <
        0x37 -> 0xBE // . >
        0x38 -> 0xBF // / ?
        0x39 -> 0x14 // CapsLock
        in 0x3A..0x45 -> 0x70 + (usage - 0x3A) // F1..F12
        0x46 -> 0x2C // PrintScreen
        0x47 -> 0x91 // ScrollLock
        0x48 -> 0x13 // Pause
        0x49 -> 0x2D // Insert
        0x4A -> 0x24 // Home
        0x4B -> 0x21 // PageUp
        0x4C -> 0x2E // Delete
        0x4D -> 0x23 // End
        0x4E -> 0x22 // PageDown
        0x4F -> 0x27 // Right
        0x50 -> 0x25 // Left
        0x51 -> 0x28 // Down
        0x52 -> 0x26 // Up
        0x53 -> 0x90 // NumLock
        0x54 -> 0x6F // KP /
        0x55 -> 0x6A // KP *
        0x56 -> 0x6D // KP -
        0x57 -> 0x6B // KP +
        0x58 -> 0x0D // KP Enter
        in 0x59..0x61 -> 0x61 + (usage - 0x59) // KP 1..9
        0x62 -> 0x60 // KP 0
        0x63 -> 0x6E // KP .
        0x65 -> 0x5D // Menu/Apps
        0xE0 -> 0xA2 // Left Ctrl
        0xE1 -> 0xA0 // Left Shift
        0xE2 -> 0xA4 // Left Alt
        0xE3 -> 0x5B // Left Meta/Win
        0xE4 -> 0xA3 // Right Ctrl
        0xE5 -> 0xA1 // Right Shift
        0xE6 -> 0xA5 // Right Alt
        0xE7 -> 0x5C // Right Meta/Win
        else -> 0
    }

    /** Linux input-event-codes.h (evdev KEY_*) -> Windows VK */
    fun linuxEvdevToWindowsVk(code: Int): Int = when (code) {
        1 -> 0x1B // KEY_ESC
        2 -> 0x31; 3 -> 0x32; 4 -> 0x33; 5 -> 0x34; 6 -> 0x35
        7 -> 0x36; 8 -> 0x37; 9 -> 0x38; 10 -> 0x39; 11 -> 0x30
        12 -> 0xBD // -
        13 -> 0xBB // =
        14 -> 0x08 // Backspace
        15 -> 0x09 // Tab
        16 -> 0x51; 17 -> 0x57; 18 -> 0x45; 19 -> 0x52; 20 -> 0x54 // Q W E R T
        21 -> 0x59; 22 -> 0x55; 23 -> 0x49; 24 -> 0x4F; 25 -> 0x50 // Y U I O P
        26 -> 0xDB; 27 -> 0xDD // [ ]
        28 -> 0x0D // Enter
        29 -> 0xA2 // Left Ctrl
        30 -> 0x41; 31 -> 0x53; 32 -> 0x44; 33 -> 0x46; 34 -> 0x47 // A S D F G
        35 -> 0x48; 36 -> 0x4A; 37 -> 0x4B; 38 -> 0x4C // H J K L
        39 -> 0xBA; 40 -> 0xDE; 41 -> 0xC0 // ; ' `
        42 -> 0xA0 // Left Shift
        43 -> 0xDC // \
        44 -> 0x5A; 45 -> 0x58; 46 -> 0x43; 47 -> 0x56; 48 -> 0x42; 49 -> 0x4E; 50 -> 0x4D // Z X C V B N M
        51 -> 0xBC; 52 -> 0xBE; 53 -> 0xBF // , . /
        54 -> 0xA1 // Right Shift
        55 -> 0x6A // KP *
        56 -> 0xA4 // Left Alt
        57 -> 0x20 // Space
        58 -> 0x14 // CapsLock
        in 59..68 -> 0x70 + (code - 59) // F1..F10
        69 -> 0x90 // NumLock
        70 -> 0x91 // ScrollLock
        71 -> 0x67; 72 -> 0x68; 73 -> 0x69; 74 -> 0x6D
        75 -> 0x64; 76 -> 0x65; 77 -> 0x66; 78 -> 0x6B
        79 -> 0x61; 80 -> 0x62; 81 -> 0x63; 82 -> 0x60; 83 -> 0x6E
        87 -> 0x7A // F11
        88 -> 0x7B // F12
        96 -> 0x0D // KP Enter
        97 -> 0xA3 // Right Ctrl
        98 -> 0x6F // KP /
        99 -> 0x2C // SysRq/PrintScreen
        100 -> 0xA5 // Right Alt
        102 -> 0x24 // Home
        103 -> 0x26 // Up
        104 -> 0x21 // PageUp
        105 -> 0x25 // Left
        106 -> 0x27 // Right
        107 -> 0x23 // End
        108 -> 0x28 // Down
        109 -> 0x22 // PageDown
        110 -> 0x2D // Insert
        111 -> 0x2E // Delete
        119 -> 0x13 // Pause
        125 -> 0x5B // Left Meta/Win
        126 -> 0x5C // Right Meta/Win
        127 -> 0x5D // Compose/Menu
        else -> 0
    }

    /** Android KeyEvent.KEYCODE_* -> Windows VK */
    fun androidKeycodeToWindowsVk(keyCode: Int): Int = when (keyCode) {
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> 0x41 + (keyCode - KeyEvent.KEYCODE_A)
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> 0x30 + (keyCode - KeyEvent.KEYCODE_0)
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> 0x70 + (keyCode - KeyEvent.KEYCODE_F1)
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> 0x0D
        KeyEvent.KEYCODE_ESCAPE -> 0x1B
        KeyEvent.KEYCODE_DEL -> 0x08
        KeyEvent.KEYCODE_FORWARD_DEL -> 0x2E
        KeyEvent.KEYCODE_TAB -> 0x09
        KeyEvent.KEYCODE_SPACE -> 0x20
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
        else -> 0
    }
}
