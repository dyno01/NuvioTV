package com.nuvio.tv.core.diagnostics

import org.junit.Assert.*
import org.junit.Test

class LumoraMemoryPolicyTest {
    private val mb = 1024L * 1024L
    @Test fun lowRamCacheAndConcurrencyAreBounded() {
        val p = LumoraMemoryPolicy.forDevice(1024, false)
        assertTrue(p.constrained)
        assertTrue(p.cacheBytes(512 * mb) <= 24 * mb)
        assertEquals(8, p.requests)
        assertEquals(4, p.requestsPerHost)
        assertEquals(2, p.decoders)
    }
    @Test fun platformLowRamFlagWins() {
        assertTrue(LumoraMemoryPolicy.forDevice(4096, true).constrained)
    }
    @Test fun normalDeviceRetainsConcurrency() {
        val p = LumoraMemoryPolicy.forDevice(4096, false)
        assertFalse(p.constrained)
        assertEquals(32, p.requests)
        assertEquals(4, p.decoders)
        assertEquals(128 * mb, p.cacheBytes(1024 * mb))
    }
}
