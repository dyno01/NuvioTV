package com.nuvio.tv.ui.util

import org.junit.Assert.*
import org.junit.Test

class LumoraInterfaceModeTest {
    @Test fun autoFollowsHardware() {
        assertTrue(LumoraInterfaceMode.AUTO.usesTvLayout(true))
        assertFalse(LumoraInterfaceMode.AUTO.usesTvLayout(false))
    }
    @Test fun overridesWorkOnEitherDevice() {
        assertTrue(LumoraInterfaceMode.TV.usesTvLayout(false))
        assertTrue(LumoraInterfaceMode.TV.usesTvLayout(true))
        assertFalse(LumoraInterfaceMode.MOBILE.usesTvLayout(true))
        assertFalse(LumoraInterfaceMode.MOBILE.usesTvLayout(false))
    }
    @Test fun invalidAndMissingPreferencesFallBackToAuto() {
        assertEquals(LumoraInterfaceMode.AUTO, LumoraInterfaceMode.parse(null))
        assertEquals(LumoraInterfaceMode.AUTO, LumoraInterfaceMode.parse("unknown"))
        assertEquals(LumoraInterfaceMode.MOBILE, LumoraInterfaceMode.parse("MOBILE"))
        assertEquals(LumoraInterfaceMode.TV, LumoraInterfaceMode.parse("TV"))
    }
}
