package com.extdesk.remote.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateManagerTest {

    @Test
    fun compareVersions_handlesLeadingVAndMultiDigitSegments() {
        assertTrue(AppUpdateManager.compareVersions("v1.2.0", "1.1.0") > 0)
        assertTrue(AppUpdateManager.compareVersions("v1.0.10", "1.0.9") > 0)
        assertTrue(AppUpdateManager.compareVersions("v2.0.0", "1.9.9") > 0)
        assertEquals(0, AppUpdateManager.compareVersions("v1.2.0", "1.2.0"))
        assertEquals(0, AppUpdateManager.compareVersions("1.2.0-release", "v1.2.0"))
        assertTrue(AppUpdateManager.compareVersions("v1.1.0", "1.2.0") < 0)
    }
}
