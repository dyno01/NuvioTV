package com.nuvio.tv.ui.util

import android.content.res.Configuration
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LumoraDeviceFormFactorTest {
    @Test fun tvUiModeIsDetected() {
        assertTrue(isTelevisionDevice(Configuration.UI_MODE_TYPE_TELEVISION or Configuration.UI_MODE_NIGHT_YES, false, false))
    }
    @Test fun tvHardwareFeaturesAreDetectedEvenWithoutTvUiMode() {
        assertTrue(isTelevisionDevice(Configuration.UI_MODE_TYPE_NORMAL, true, false))
        assertTrue(isTelevisionDevice(Configuration.UI_MODE_TYPE_NORMAL, false, true))
    }
    @Test fun phonesAndTabletsRemainTouchDevices() {
        assertFalse(isTelevisionDevice(Configuration.UI_MODE_TYPE_NORMAL, false, false))
        assertFalse(isTelevisionDevice(Configuration.UI_MODE_TYPE_UNDEFINED, false, false))
    }
}
