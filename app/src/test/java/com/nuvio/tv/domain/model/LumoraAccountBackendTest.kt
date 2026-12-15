package com.nuvio.tv.domain.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LumoraAccountBackendTest {
    private fun config(url: String, key: String) = ServerConfiguration(
        backendUrl = url, publishableKey = key,
        capabilities = ServerCapabilities(emailPasswordAuth = false, tvLogin = true),
        isCustom = false
    )
    @Test fun missingConfigurationUsesLocalMode() {
        assertFalse(config("", "").hasAccountBackend)
        assertFalse(config("https://example.test", "").hasAccountBackend)
        assertFalse(config("", "test-key").hasAccountBackend)
    }
    @Test fun invalidEndpointUsesLocalMode() {
        assertFalse(config("invalid", "test-key").hasAccountBackend)
    }
    @Test fun configuredBackendRetainsAccountSupport() {
        assertTrue(config("https://example.test", "test-key").hasAccountBackend)
        assertTrue(config("http://192.168.1.5:8000", "test-key").hasAccountBackend)
    }
}
