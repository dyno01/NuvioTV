package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.voice.VoiceProviderSearch
import com.nuvio.tv.domain.model.Addon
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

data class VoiceSearchSettings(
    val enabled: Boolean = false,
    val providerOrder: List<String> = emptyList(),
    val pinnedProviders: Set<String> = emptySet(),
    val catalogOrder: List<String> = emptyList()
)

@Singleton
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceSearchPreferences @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profiles: ProfileManager
) {
    private val enabledKey = booleanPreferencesKey("enabled")
    private val pinKey = stringPreferencesKey("pinned_providers")
    private val orderKey = stringPreferencesKey("provider_order")
    private val catalogOrderKey = stringPreferencesKey("catalog_order")
    private fun store(profile: Int) = factory.get(profile, "lumora_voice_search")

    fun settingsFor(profile: Int) = store(profile).data.map { prefs ->
            VoiceSearchSettings(prefs[enabledKey] ?: false, prefs[orderKey].orEmpty()
                .split(',').filter { it.matches(Regex("[a-f0-9]{64}")) }.distinct(),
                prefs[pinKey].orEmpty().split(',').filter { it.matches(Regex("[a-f0-9]{64}")) }.toSet(),
                prefs[catalogOrderKey].orEmpty().split(',').filter { it.matches(Regex("[a-f0-9]{64}")) }.distinct())
        }

    val settings = profiles.activeProfileId.flatMapLatest(::settingsFor)

    suspend fun prioritize(addons: List<Addon>): List<Addon> = prioritize(addons, profiles.activeProfileId.value)

    suspend fun prioritize(addons: List<Addon>, profile: Int): List<Addon> {
        val prefs = settingsFor(profile).first()
        val orderedKeys = (prefs.providerOrder.filter { it in prefs.pinnedProviders } + prefs.pinnedProviders + prefs.providerOrder).distinct()
        return VoiceProviderSearch.ordered(addons, orderedKeys)
    }

    suspend fun setEnabled(enabled: Boolean, profile: Int = profiles.activeProfileId.value) {
        store(profile).edit { it[enabledKey] = enabled }
    }

    suspend fun move(addons: List<Addon>, key: String, direction: Int, profile: Int = profiles.activeProfileId.value) {
        if (direction !in listOf(-1, 1)) return
        store(profile).edit { prefs ->
            val ordered = VoiceProviderSearch.ordered(addons, prefs[orderKey].orEmpty().split(','))
                .map(VoiceProviderSearch::key).toMutableList()
            val index = ordered.indexOf(key)
            if (index < 0 || index + direction !in ordered.indices) return@edit
            val old = ordered[index]
            ordered[index] = ordered[index + direction]
            ordered[index + direction] = old
            prefs[orderKey] = ordered.joinToString(",")
        }
    }

    suspend fun togglePin(key: String, profile: Int = profiles.activeProfileId.value) {
        if (!key.matches(Regex("[a-f0-9]{64}"))) return
        store(profile).edit { prefs ->
            val pins = prefs[pinKey].orEmpty().split(',').filter { it.matches(Regex("[a-f0-9]{64}")) }.toMutableSet()
            if (!pins.add(key)) pins.remove(key)
            prefs[pinKey] = pins.joinToString(",")
        }
    }

    suspend fun catalogPriority(): List<String> = settingsFor(profiles.activeProfileId.value).first().catalogOrder

    suspend fun moveCatalog(addons: List<Addon>, key: String, direction: Int, profile: Int) {
        if (direction !in listOf(-1, 1)) return
        store(profile).edit { prefs ->
            val order = VoiceProviderSearch.orderedCatalogs(addons, prefs[catalogOrderKey].orEmpty().split(','))
                .filter { VoiceProviderSearch.isLive(it.second.type) }
                .map { VoiceProviderSearch.catalogKey(it.first, it.second) }.distinct().toMutableList()
            val index = order.indexOf(key)
            if (index < 0 || index + direction !in order.indices) return@edit
            val other = order[index + direction]
            order[index + direction] = order[index]
            order[index] = other
            prefs[catalogOrderKey] = order.joinToString(",")
        }
    }

    suspend fun reset(profile: Int = profiles.activeProfileId.value) {
        store(profile).edit { it.remove(orderKey); it.remove(catalogOrderKey) }
    }
}
