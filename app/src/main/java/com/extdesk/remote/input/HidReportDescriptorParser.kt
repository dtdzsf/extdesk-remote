package com.extdesk.remote.input

import android.hardware.usb.UsbDeviceConnection
import com.extdesk.remote.diag.DiagLogger

data class BitField(val bitOffset: Int, val bitSize: Int, val isSigned: Boolean)

data class MouseReportLayout(
    val reportId: Int, // 0 means no Report ID byte prefix
    val buttonsField: BitField? = null,
    val xField: BitField? = null,
    val yField: BitField? = null,
    val wheelField: BitField? = null,
    val hWheelField: BitField? = null
) {
    fun isUsable(): Boolean = xField != null && yField != null
}

data class ParsedMousePacket(
    val buttons: Int,
    val dx: Int,
    val dy: Int,
    val vWheel: Int,
    val hWheel: Int
)

/**
 * Parses real USB HID Report Descriptors (GET_DESCRIPTOR type 0x22) so 2.4G wireless
 * receivers and gaming mice from any vendor (Logitech, Razer, Keychron, Rapoo, etc.)
 * with arbitrary Report IDs and 8/12/16-bit X/Y fields work accurately out of the box.
 */
object HidReportDescriptorParser {
    private const val TAG = "HidDesc"

    fun fetchMouseLayouts(conn: UsbDeviceConnection, interfaceId: Int): Map<Int, MouseReportLayout> {
        val descBuf = ByteArray(1024)
        // Standard HID GET_DESCRIPTOR (bmRequestType=0x81, bRequest=0x06, wValue=0x2200, wIndex=interfaceId)
        val len = conn.controlTransfer(0x81, 0x06, 0x2200, interfaceId, descBuf, descBuf.size, 300)
        if (len <= 0) {
            DiagLogger.w(TAG, "HID Report Descriptor unavailable on iface #$interfaceId (len=$len), using fallback parser")
            return emptyMap()
        }
        val layouts = parseDescriptor(descBuf, len)
        if (layouts.isNotEmpty()) {
            DiagLogger.i(TAG, "Parsed ${layouts.size} mouse report layout(s) on iface #$interfaceId: $layouts")
        }
        return layouts
    }

    fun parseDescriptor(data: ByteArray, length: Int): Map<Int, MouseReportLayout> {
        var usagePage = 0
        var reportSize = 0
        var reportCount = 0
        var reportId = 0
        var logicalMin = 0

        val usages = mutableListOf<Int>()
        var usageMin = -1
        var usageMax = -1

        val bitOffsetsByReportId = mutableMapOf<Int, Int>()
        val builders = mutableMapOf<Int, MutableLayoutBuilder>()

        var i = 0
        while (i < length) {
            val prefix = data[i].toInt() and 0xFF
            if (prefix == 0xFE) {
                // Long item
                if (i + 2 >= length) break
                val dataLen = data[i + 1].toInt() and 0xFF
                i += 3 + dataLen
                continue
            }
            val sizeCode = prefix and 0x03
            val itemSize = if (sizeCode == 3) 4 else sizeCode
            val itemType = (prefix shr 2) and 0x03
            val itemTag = (prefix shr 4) and 0x0F

            if (i + 1 + itemSize > length) break

            var uVal = 0
            for (b in 0 until itemSize) {
                uVal = uVal or ((data[i + 1 + b].toInt() and 0xFF) shl (b * 8))
            }
            val sVal = when (itemSize) {
                1 -> data[i + 1].toInt()
                2 -> (data[i + 1].toInt() and 0xFF) or (data[i + 2].toInt() shl 8)
                4 -> uVal
                else -> 0
            }

            when (itemType) {
                1 -> { // Global
                    when (itemTag) {
                        0x0 -> usagePage = uVal
                        0x1 -> logicalMin = sVal
                        0x7 -> reportSize = uVal
                        0x8 -> {
                            reportId = uVal
                            // First byte (8 bits) is the Report ID itself
                            bitOffsetsByReportId.putIfAbsent(reportId, 8)
                        }
                        0x9 -> reportCount = uVal
                    }
                }
                2 -> { // Local
                    when (itemTag) {
                        0x0 -> usages.add(uVal)
                        0x1 -> usageMin = uVal
                        0x2 -> usageMax = uVal
                    }
                }
                0 -> { // Main
                    if (itemTag == 0x8) { // INPUT
                        val isConst = (uVal and 0x01) != 0
                        val startBit = bitOffsetsByReportId.getOrDefault(reportId, 0)
                        val totalBits = reportSize * reportCount

                        if (!isConst && totalBits > 0) {
                            val builder = builders.getOrPut(reportId) { MutableLayoutBuilder(reportId) }
                            val isSigned = logicalMin < 0

                            if (usagePage == 0x09) {
                                // Button page
                                if (builder.buttons == null) {
                                    builder.buttons = BitField(startBit, totalBits.coerceAtMost(8), false)
                                }
                            } else {
                                val resolvedUsages = if (usages.isNotEmpty()) {
                                    usages.toList()
                                } else if (usageMin >= 0 && usageMax >= usageMin) {
                                    (usageMin..usageMax).toList()
                                } else {
                                    emptyList()
                                }

                                for (idx in 0 until reportCount) {
                                    val usage = resolvedUsages.getOrElse(idx) { resolvedUsages.lastOrNull() ?: -1 }
                                    val fieldBit = startBit + idx * reportSize
                                    val bf = BitField(fieldBit, reportSize, isSigned)
                                    if (usagePage == 0x01) { // Generic Desktop
                                        when (usage) {
                                            0x30 -> if (builder.x == null) builder.x = bf
                                            0x31 -> if (builder.y == null) builder.y = bf
                                            0x38 -> if (builder.wheel == null) builder.wheel = bf
                                        }
                                    } else if (usagePage == 0x0C && usage == 0x0238) { // AC Pan (H-Wheel)
                                        if (builder.hWheel == null) builder.hWheel = bf
                                    }
                                }
                            }
                        }

                        bitOffsetsByReportId[reportId] = startBit + totalBits
                    }
                    // Clear local items after every Main item
                    usages.clear()
                    usageMin = -1
                    usageMax = -1
                }
            }
            i += 1 + itemSize
        }

        return builders.values
            .map { it.build() }
            .filter { it.isUsable() }
            .associateBy { it.reportId }
    }

    fun decodeWithLayout(buf: ByteArray, len: Int, layouts: Map<Int, MouseReportLayout>): ParsedMousePacket? {
        if (layouts.isEmpty() || len <= 0) return null
        val layout = layouts[0] ?: layouts[buf[0].toInt() and 0xFF] ?: return null
        val buttons = layout.buttonsField?.let { extractBits(buf, len, it) } ?: 0
        val dx = layout.xField?.let { extractBits(buf, len, it) } ?: 0
        val dy = layout.yField?.let { extractBits(buf, len, it) } ?: 0
        val vWheel = layout.wheelField?.let { extractBits(buf, len, it) } ?: 0
        val hWheel = layout.hWheelField?.let { extractBits(buf, len, it) } ?: 0
        return ParsedMousePacket(buttons and 0x1F, dx, dy, vWheel, hWheel)
    }

    fun extractBits(buf: ByteArray, len: Int, field: BitField): Int {
        if (field.bitSize <= 0 || field.bitSize > 32) return 0
        val endByte = (field.bitOffset + field.bitSize - 1) / 8
        if (endByte >= len) return 0

        var value = 0
        for (bit in 0 until field.bitSize) {
            val absBit = field.bitOffset + bit
            val byteVal = buf[absBit / 8].toInt() and 0xFF
            val b = (byteVal shr (absBit % 8)) and 1
            value = value or (b shl bit)
        }
        if (field.isSigned && field.bitSize < 32) {
            val signMask = 1 shl (field.bitSize - 1)
            if ((value and signMask) != 0) {
                value = value or (-1 shl field.bitSize)
            }
        }
        return value
    }

    private class MutableLayoutBuilder(val reportId: Int) {
        var buttons: BitField? = null
        var x: BitField? = null
        var y: BitField? = null
        var wheel: BitField? = null
        var hWheel: BitField? = null
        fun build() = MouseReportLayout(reportId, buttons, x, y, wheel, hWheel)
    }
}
