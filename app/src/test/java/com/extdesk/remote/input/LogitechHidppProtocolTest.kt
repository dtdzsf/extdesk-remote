package com.extdesk.remote.input

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogitechHidppProtocolTest {

    @Test
    fun buildGetFeatureRequest_19ByteAnd20Byte() {
        val req19 = LogitechHidppProtocol.buildGetFeatureRequest(
            LogitechHidppProtocol.FEATURE_ID_CHANGE_HOST,
            includeReportId = false
        )
        assertEquals(19, req19.size)
        assertEquals(0xFF, req19[0].toInt() and 0xFF)
        assertEquals(0x00, req19[1].toInt() and 0xFF)
        assertEquals(LogitechHidppProtocol.SW_ID, req19[2].toInt() and 0xFF)
        assertEquals(0x18, req19[3].toInt() and 0xFF)
        assertEquals(0x14, req19[4].toInt() and 0xFF)

        val req20 = LogitechHidppProtocol.buildGetFeatureRequest(
            LogitechHidppProtocol.FEATURE_ID_CHANGE_HOST,
            includeReportId = true
        )
        assertEquals(20, req20.size)
        assertEquals(0x11, req20[0].toInt() and 0xFF)
        assertArrayEquals(req19, req20.copyOfRange(1, 20))
    }

    @Test
    fun buildSetCurrentHostRequest_encodesChannelAndFunction1() {
        val req = LogitechHidppProtocol.buildSetCurrentHostRequest(
            changeHostFeatureIndex = 0x0A,
            targetHostIndex = 0, // Channel 1
            includeReportId = false
        )
        assertEquals(19, req.size)
        assertEquals(0xFF, req[0].toInt() and 0xFF)
        assertEquals(0x0A, req[1].toInt() and 0xFF)
        assertEquals((1 shl 4) or LogitechHidppProtocol.SW_ID, req[2].toInt() and 0xFF)
        assertEquals(0x00, req[3].toInt() and 0xFF)
    }

    @Test
    fun parseGetFeatureAndHostInfoResponses_bothFramings() {
        // 19-byte response (HOGP stripped Report ID): featureIndex=0x09 for 0x1814
        val raw19 = ByteArray(19)
        raw19[0] = 0xFF.toByte()
        raw19[1] = 0x00
        raw19[2] = LogitechHidppProtocol.SW_ID.toByte()
        raw19[3] = 0x09

        val parsed19 = LogitechHidppProtocol.parseResponse(raw19)
        assertNotNull(parsed19)
        assertFalse(parsed19!!.hadReportIdPrefix)
        assertEquals(9, LogitechHidppProtocol.parseGetFeatureIndex(parsed19))

        // 20-byte response (with 0x11 prefix): getHostInfo -> 3 hosts, currently on Ch2 (index 1)
        val raw20 = ByteArray(20)
        raw20[0] = 0x11
        raw20[1] = 0xFF.toByte()
        raw20[2] = 0x09
        raw20[3] = LogitechHidppProtocol.SW_ID.toByte()
        raw20[4] = 0x03 // numHosts
        raw20[5] = 0x01 // currentHostIndex (Channel 2)
        raw20[6] = 0x00 // flags

        val parsed20 = LogitechHidppProtocol.parseResponse(raw20)
        assertNotNull(parsed20)
        assertTrue(parsed20!!.hadReportIdPrefix)
        val hostInfo = LogitechHidppProtocol.parseHostInfo(parsed20, 0x09)
        assertNotNull(hostInfo)
        assertEquals(3, hostInfo!!.hostCount)
        assertEquals(1, hostInfo.currentHostIndex)
        assertEquals(2, hostInfo.currentChannelNumber)
    }

    @Test
    fun easySwitchButtonInterceptor_swallowsOnlyConfiguredButtonWhenEnabled() {
        val backDown = RemoteInputEvent.MouseButton(RemoteInputEvent.BUTTON_SIDE_1, true, "SHZ-EV")
        val backUp = RemoteInputEvent.MouseButton(RemoteInputEvent.BUTTON_SIDE_1, false, "SHZ-EV")
        val leftDown = RemoteInputEvent.MouseButton(RemoteInputEvent.BUTTON_LEFT, true, "SHZ-EV")
        val fwdDown = RemoteInputEvent.MouseButton(RemoteInputEvent.BUTTON_SIDE_2, true, "SHZ-EV")

        assertTrue(
            ExclusiveInputCoordinator.shouldInterceptForEasySwitch(
                backDown, enabled = true, trigger = LogiEasySwitchTrigger.BACK_BUTTON
            )
        )
        assertTrue(
            ExclusiveInputCoordinator.shouldInterceptForEasySwitch(
                backUp, enabled = true, trigger = LogiEasySwitchTrigger.BACK_BUTTON
            )
        )
        assertFalse(
            ExclusiveInputCoordinator.shouldInterceptForEasySwitch(
                leftDown, enabled = true, trigger = LogiEasySwitchTrigger.BACK_BUTTON
            )
        )
        assertFalse(
            ExclusiveInputCoordinator.shouldInterceptForEasySwitch(
                fwdDown, enabled = true, trigger = LogiEasySwitchTrigger.BACK_BUTTON
            )
        )
        assertFalse(
            ExclusiveInputCoordinator.shouldInterceptForEasySwitch(
                backDown, enabled = false, trigger = LogiEasySwitchTrigger.BACK_BUTTON
            )
        )
    }
}
