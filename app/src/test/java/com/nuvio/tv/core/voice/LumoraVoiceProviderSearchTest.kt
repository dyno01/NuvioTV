package com.nuvio.tv.core.voice

import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.core.sync.androidtv.SavedLauncherRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class LumoraVoiceProviderSearchTest {
    private fun addon(id: String, name: String, enabled: Boolean = true) =
        Addon(id = id, name = name, version = "1", description = null, logo = null,
            baseUrl = "https://example.test/" + id, catalogs = emptyList(), types = emptyList(),
            resources = emptyList(), enabled = enabled)

    @Test fun priorityFiltersDisabledAndDeduplicates() {
        val jio = addon("jio", "Jio TV")
        val crown = addon("crown", "Crown TV")
        val disabled = addon("disabled", "Disabled", false)
        assertEquals(listOf(crown, jio), VoiceProviderSearch.ordered(
            listOf(jio, disabled, crown, crown), listOf(VoiceProviderSearch.key(disabled), VoiceProviderSearch.key(crown))))
    }
    @Test fun explicitProviderOverridesPriority() {
        val crown = addon("crown", "Crown TV")
        val result = VoiceProviderSearch.parse("Play Zee Talkies from Crown TV on Lumora", listOf(crown))
        assertEquals("Zee Talkies", result.title)
        assertEquals(VoiceProviderSearch.key(crown), result.providerKey)
    }
    @Test fun providerNameSpacingAndDisabledExplicitProvider() {
        val jio = addon("jio", "Jio TV", false)
        val result = VoiceProviderSearch.parse("Play Zee Talkies from JioTV", listOf(jio))
        assertEquals("Zee Talkies", result.title)
        assertEquals(VoiceProviderSearch.key(jio), result.providerKey)
        assertEquals(emptyList<Addon>(), VoiceProviderSearch.ordered(listOf(jio), emptyList()))
    }
    @Test fun duplicateExplicitProviderNamesAreAmbiguous() {
        val a = addon("a", "TV")
        val b = addon("b", "TV")
        assertEquals(true, VoiceProviderSearch.parse("Play Zee Talkies from TV", listOf(a, b)).ambiguousProvider)
    }
    @Test fun providerKeysAreStableAndDistinct() {
        val crown = addon("crown", "Crown TV")
        assertEquals(VoiceProviderSearch.key(crown), VoiceProviderSearch.key(crown.copy(baseUrl = crown.baseUrl + "/")))
        assertNotEquals(VoiceProviderSearch.key(crown), VoiceProviderSearch.key(addon("jio", "Jio TV")))
    }
    @Test fun normalizationRetainsIndicTextAndRemovesCommandSyntax() {
        assertEquals("झीटॉकीज", SavedLauncherRows.normalizeVoice("Play झी टॉकीज on Lumora"))
        assertEquals("zeetalkies", SavedLauncherRows.normalizeVoice("Play Zee Talkies on Lumora"))
    }
}
