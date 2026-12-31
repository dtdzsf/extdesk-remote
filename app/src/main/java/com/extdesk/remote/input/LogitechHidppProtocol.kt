package com.extdesk.remote.input

/**
 * Logitech HID++ 2.0 wire protocol helpers for BLE Easy-Switch (Feature 0x1814 CHANGE_HOST).
 *
 * Supports both:
 * - 19-byte HOGP payloads (Report ID 0x11 implied by GATT 0x2A4D characteristic + 0x2908 descriptor)
 * - 20-byte full HID++ Long Reports (explicit 0x11 Report ID prefix, used on hidraw / some vendor GATT)
 */
object LogitechHidppProtocol {

    const val REPORT_ID_SHORT: Byte = 0x10
    const val REPORT_ID_LONG: Byte = 0x11
    const val DEVICE_INDEX_DIRECT: Byte = 0xFF.toByte()

    const val FEATURE_INDEX_ROOT: Byte = 0x00
    const val FEATURE_ID_CHANGE_HOST: Int = 0x1814
    const val FEATURE_ID_HOSTS_INFO: Int = 0x1815

    /** Arbitrary non-zero 4-bit software ID (1..15) so we can match our own replies. */
    const val SW_ID: Int = 0x0E

    const val PING_DATA: Byte = 0xA5.toByte()

    data class HidppResponse(
        val deviceIndex: Int,
        val featureIndex: Int,
        val functionId: Int,
        val swId: Int,
        val params: ByteArray,
        val hadReportIdPrefix: Boolean,
        val isError: Boolean,
        val errorCode: Int = 0
    )

    data class HostInfo(
        val hostCount: Int,
        val currentHostIndex: Int,
        val flags: Int
    ) {
        /** 1-based channel number shown on the bottom of MX Master 3S (1, 2, or 3). */
        val currentChannelNumber: Int get() = currentHostIndex + 1
    }

    /**
     * Builds an IROOT::GetFeature(featureId) request to discover the dynamic feature index
     * of a HID++ 2.0 feature such as 0x1814 (CHANGE_HOST).
     */
    fun buildGetFeatureRequest(featureId: Int, includeReportId: Boolean): ByteArray {
        return buildLongReport(
            featureIndex = FEATURE_INDEX_ROOT,
            functionId = 0,
            params = byteArrayOf(
                ((featureId ushr 8) and 0xFF).toByte(),
                (featureId and 0xFF).toByte()
            ),
            includeReportId = includeReportId
        )
    }

    /** Builds an IROOT::GetProtocolVersion ping (function 1) to verify HID++ 2.0 responsiveness. */
    fun buildPingRequest(includeReportId: Boolean): ByteArray {
        return buildLongReport(
            featureIndex = FEATURE_INDEX_ROOT,
            functionId = 1,
            params = byteArrayOf(0x00, 0x00, PING_DATA),
            includeReportId = includeReportId
        )
    }

    /** Builds a CHANGE_HOST::getHostInfo() request (function 0). */
    fun buildGetHostInfoRequest(changeHostFeatureIndex: Int, includeReportId: Boolean): ByteArray {
        return buildLongReport(
            featureIndex = (changeHostFeatureIndex and 0xFF).toByte(),
            functionId = 0,
            params = ByteArray(0),
            includeReportId = includeReportId
        )
    }

    /**
     * Builds a CHANGE_HOST::setCurrentHost(targetHostIndex) request (function 1).
     * @param targetHostIndex 0-based channel index (0 = Ch1, 1 = Ch2, 2 = Ch3).
     */
    fun buildSetCurrentHostRequest(
        changeHostFeatureIndex: Int,
        targetHostIndex: Int,
        includeReportId: Boolean
    ): ByteArray {
        require(targetHostIndex in 0..2) { "targetHostIndex must be 0..2, got $targetHostIndex" }
        return buildLongReport(
            featureIndex = (changeHostFeatureIndex and 0xFF).toByte(),
            functionId = 1,
            params = byteArrayOf(targetHostIndex.toByte()),
            includeReportId = includeReportId
        )
    }

    fun buildLongReport(
        featureIndex: Byte,
        functionId: Int,
        params: ByteArray,
        includeReportId: Boolean,
        deviceIndex: Byte = DEVICE_INDEX_DIRECT,
        swId: Int = SW_ID
    ): ByteArray {
        val out = ByteArray(if (includeReportId) 20 else 19)
        var offset = 0
        if (includeReportId) {
            out[offset++] = REPORT_ID_LONG
        }
        out[offset++] = deviceIndex
        out[offset++] = featureIndex
        out[offset++] = (((functionId and 0x0F) shl 4) or (swId and 0x0F)).toByte()
        val copyLen = minOf(params.size, out.size - offset)
        if (copyLen > 0) {
            System.arraycopy(params, 0, out, offset, copyLen)
        }
        return out
    }

    /**
     * Parses a raw BLE/hidraw HID++ 2.0 response packet (6/7-byte short or 19/20-byte long).
     */
    fun parseResponse(raw: ByteArray): HidppResponse? {
        if (raw.size < 4) return null
        val hasPrefix = (raw[0] == REPORT_ID_LONG || raw[0] == REPORT_ID_SHORT) &&
            (raw.size == 20 || raw.size == 7 || (raw.size >= 5 && raw[1] == DEVICE_INDEX_DIRECT))
        val offset = if (hasPrefix) 1 else 0
        if (raw.size < offset + 4) return null

        val devIdx = raw[offset].toInt() and 0xFF
        val featIdx = raw[offset + 1].toInt() and 0xFF
        val funcSw = raw[offset + 2].toInt() and 0xFF
        val params = raw.copyOfRange(offset + 3, raw.size)

        if (featIdx == 0xFF && params.size >= 3) {
            // HID++ 2.0 Error frame: [devIdx, 0xFF, origFeatIdx, origFuncSw, errorCode, ...]
            val origFuncSw = params[0].toInt() and 0xFF
            return HidppResponse(
                deviceIndex = devIdx,
                featureIndex = featIdx,
                functionId = (origFuncSw ushr 4) and 0x0F,
                swId = origFuncSw and 0x0F,
                params = params,
                hadReportIdPrefix = hasPrefix,
                isError = true,
                errorCode = params[1].toInt() and 0xFF
            )
        }

        return HidppResponse(
            deviceIndex = devIdx,
            featureIndex = featIdx,
            functionId = (funcSw ushr 4) and 0x0F,
            swId = funcSw and 0x0F,
            params = params,
            hadReportIdPrefix = hasPrefix,
            isError = false
        )
    }

    fun parseGetFeatureIndex(resp: HidppResponse): Int? {
        if (resp.isError || resp.featureIndex != 0 || resp.functionId != 0) return null
        if (resp.params.isEmpty()) return null
        val idx = resp.params[0].toInt() and 0xFF
        return if (idx in 1..254) idx else null
    }

    fun parseHostInfo(resp: HidppResponse, changeHostFeatureIndex: Int): HostInfo? {
        if (resp.isError || resp.featureIndex != changeHostFeatureIndex || resp.functionId != 0) return null
        if (resp.params.size < 2) return null
        val count = resp.params[0].toInt() and 0xFF
        val current = resp.params[1].toInt() and 0xFF
        val flags = if (resp.params.size >= 3) resp.params[2].toInt() and 0xFF else 0
        if (count == 0 || current >= count) return null
        return HostInfo(hostCount = count, currentHostIndex = current, flags = flags)
    }

    fun toHex(bytes: ByteArray): String =
        bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}
