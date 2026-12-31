package com.extdesk.remote.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class HidAndKeycodeTest {

    @Test
    fun parseStandardBootMouseDescriptor() {
        // Standard 4-byte USB HID Mouse descriptor (3 buttons + 5-bit padding, X, Y, Wheel signed 8-bit)
        val desc = byteArrayOf(
            0x05, 0x01, // Usage Page (Generic Desktop)
            0x09, 0x02, // Usage (Mouse)
            0xA1.toByte(), 0x01, // Collection (Application)
            0x09, 0x01, //   Usage (Pointer)
            0xA1.toByte(), 0x00, //   Collection (Physical)
            0x05, 0x09, //     Usage Page (Button)
            0x19, 0x01, //     Usage Minimum (1)
            0x29, 0x03, //     Usage Maximum (3)
            0x15, 0x00, //     Logical Minimum (0)
            0x25, 0x01, //     Logical Maximum (1)
            0x95.toByte(), 0x03, // Report Count (3)
            0x75, 0x01, //     Report Size (1)
            0x81.toByte(), 0x02, // Input (Data,Var,Abs)
            0x95.toByte(), 0x01, // Report Count (1)
            0x75, 0x05, //     Report Size (5)
            0x81.toByte(), 0x01, // Input (Const)
            0x05, 0x01, //     Usage Page (Generic Desktop)
            0x09, 0x30, //     Usage (X)
            0x09, 0x31, //     Usage (Y)
            0x09, 0x38, //     Usage (Wheel)
            0x15, 0x81.toByte(), // Logical Minimum (-127)
            0x25, 0x7F, //     Logical Maximum (127)
            0x75, 0x08, //     Report Size (8)
            0x95.toByte(), 0x03, // Report Count (3)
            0x81.toByte(), 0x06, // Input (Data,Var,Rel)
            0xC0.toByte(),
            0xC0.toByte()
        )
        val layouts = HidReportDescriptorParser.parseDescriptor(desc, desc.size)
        val layout = layouts[0]
        assertNotNull(layout)
        val pkt = HidReportDescriptorParser.decodeWithLayout(
            byteArrayOf(0x03, 0x0A, (-5).toByte(), 0x01),
            4,
            layouts
        )
        assertNotNull(pkt)
        assertEquals(3, pkt!!.buttons)
        assertEquals(10, pkt.dx)
        assertEquals(-5, pkt.dy)
        assertEquals(1, pkt.vWheel)
    }

    @Test
    fun parseWireless16BitReportIdMouseDescriptor() {
        // Common 2.4G wireless mouse descriptor with Report ID 0x02 and 16-bit signed X/Y
        val desc = byteArrayOf(
            0x05, 0x01, 0x09, 0x02, 0xA1.toByte(), 0x01,
            0x85.toByte(), 0x02, // Report ID (2)
            0x05, 0x09, 0x19, 0x01, 0x29, 0x05, 0x15, 0x00, 0x25, 0x01,
            0x95.toByte(), 0x05, 0x75, 0x01, 0x81.toByte(), 0x02,
            0x95.toByte(), 0x01, 0x75, 0x03, 0x81.toByte(), 0x01,
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31,
            0x16, 0x01, 0x80.toByte(), // Logical Min (-32767)
            0x26, 0xFF.toByte(), 0x7F, // Logical Max (32767)
            0x75, 0x10, 0x95.toByte(), 0x02, 0x81.toByte(), 0x06,
            0x09, 0x38, 0x15, 0x81.toByte(), 0x25, 0x7F,
            0x75, 0x08, 0x95.toByte(), 0x01, 0x81.toByte(), 0x06,
            0xC0.toByte()
        )
        val layouts = HidReportDescriptorParser.parseDescriptor(desc, desc.size)
        assertNotNull(layouts[2])
        // Report: [id=2, buttons=1, dx=-300 (0xD4, 0xFE), dy=250 (0xFA, 0x00), wheel=-1]
        val pkt = HidReportDescriptorParser.decodeWithLayout(
            byteArrayOf(0x02, 0x01, 0xD4.toByte(), 0xFE.toByte(), 0xFA.toByte(), 0x00, (-1).toByte()),
            7,
            layouts
        )
        assertNotNull(pkt)
        assertEquals(1, pkt!!.buttons)
        assertEquals(-300, pkt.dx)
        assertEquals(250, pkt.dy)
        assertEquals(-1, pkt.vWheel)
    }

    @Test
    fun verifyKeycodeMappingsAcrossAllThreeBackends() {
        assertEquals(0x41, KeycodeMapper.usbHidToWindowsVk(0x04)) // A
        assertEquals(0x0D, KeycodeMapper.usbHidToWindowsVk(0x28)) // Enter
        assertEquals(0xA2, KeycodeMapper.usbHidToWindowsVk(0xE0)) // Left Ctrl

        assertEquals(0x41, KeycodeMapper.linuxEvdevToWindowsVk(30)) // KEY_A
        assertEquals(0x0D, KeycodeMapper.linuxEvdevToWindowsVk(28)) // KEY_ENTER
        assertEquals(0x1B, KeycodeMapper.linuxEvdevToWindowsVk(1))  // KEY_ESC
        assertEquals(0x5B, KeycodeMapper.linuxEvdevToWindowsVk(125)) // KEY_LEFTMETA
    }

    @Test
    fun verifyRememberedDeviceMatchingAcrossEventRenumbering() {
        val remembered = setOf(
            "MX Master 3S B Mouse|046d:b035",
            "VGN V98pro BT2 Keyboard|320f:5055"
        )
        // Reconnected Bluetooth devices assigned brand-new /dev/input/eventN numbers
        val scanned = listOf(
            InputDeviceCandidate("/dev/input/event19", "MX Master 3S B Mouse", "BLUETOOTH", "MOUSE(HiRes)", InputMode.SHIZUKU_EVDEV, "MX Master 3S B Mouse|046d:b035"),
            InputDeviceCandidate("/dev/input/event20", "VGN V98pro BT2 Mouse", "BLUETOOTH", "MOUSE", InputMode.SHIZUKU_EVDEV, "VGN V98pro BT2 Mouse|320f:5055"),
            InputDeviceCandidate("/dev/input/event21", "VGN V98pro BT2 Keyboard", "BLUETOOTH", "KEYBOARD", InputMode.SHIZUKU_EVDEV, "VGN V98pro BT2 Keyboard|320f:5055")
        )
        val matched = ExclusiveInputCoordinator.matchRememberedPaths(scanned, remembered)
        assertEquals(listOf("/dev/input/event19", "/dev/input/event21"), matched)
    }

    @Test
    fun verifyTrafficStatsFormattingAndHourlyEstimate() {
        assertEquals("512 B", com.extdesk.remote.stream.TrafficStatsRepository.formatBytes(512L))
        assertEquals("12.50 MB", com.extdesk.remote.stream.TrafficStatsRepository.formatBytes((12.5 * 1024 * 1024).toLong()))
        assertEquals("1.50 GB", com.extdesk.remote.stream.TrafficStatsRepository.formatBytes((1.5 * 1024 * 1024 * 1024).toLong()))
        assertEquals("05:09", com.extdesk.remote.stream.TrafficStatsRepository.formatDuration(309L))
        assertEquals("01:02:03", com.extdesk.remote.stream.TrafficStatsRepository.formatDuration(3723L))

        val summary = com.extdesk.remote.stream.TrafficSummary(
            sessionBytes = 512L * 1024 * 1024, // 0.5 GB in 30 minutes
            sessionDurationSec = 1800L
        )
        assertEquals(1.0f, summary.estimatedGbPerHour(), 0.01f)
    }
}
