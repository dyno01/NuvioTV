package com.nuvio.tv.core.diagnostics

import org.junit.Assert.*
import org.junit.Test

class LumoraDiagnosticPolicyTest {
    @Test fun `normal addon and channel names remain useful`() {
        assertEquals("Penguplay", LumoraDiagnosticPolicy.label("Penguplay"))
        assertEquals("Zee Talkies HD", LumoraDiagnosticPolicy.label("Zee Talkies\nHD"))
        assertEquals("Server 2 • 720p", LumoraDiagnosticPolicy.label("Server 2 • 720p"))
    }

    @Test fun `untrusted labels cannot disclose common credential formats`() {
        listOf("https://example.test/private?token=secret", "Bearer abcdef", "api_key=abc",
            "me@example.test", "user:password@example.test", "1234567890abcdefghijklmnopqrstuvwxyz").forEach {
            assertEquals("[redacted]", LumoraDiagnosticPolicy.label(it))
        }
    }

    @Test fun `source references correlate rotating query tokens without exporting URLs`() {
        val first = LumoraDiagnosticPolicy.sourceRef("https://example.test/live/1?token=first")
        val second = LumoraDiagnosticPolicy.sourceRef("https://example.test/live/1?token=second")
        assertEquals(first, second)
        assertNotEquals(first, LumoraDiagnosticPolicy.sourceRef("https://example.test/live/2"))
        assertTrue(first.matches(Regex("[0-9a-f]{24}")))
        assertEquals("", LumoraDiagnosticPolicy.sourceRef(null))
    }

    @Test fun `only live types collect channel and stream inventories`() {
        assertTrue(LumoraDiagnosticPolicy.liveType("TV"))
        assertTrue(LumoraDiagnosticPolicy.liveType("channel"))
        assertFalse(LumoraDiagnosticPolicy.liveType("movie"))
        assertFalse(LumoraDiagnosticPolicy.liveType(null))
    }
}
