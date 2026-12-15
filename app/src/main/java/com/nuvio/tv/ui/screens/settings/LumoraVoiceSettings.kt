package com.nuvio.tv.ui.screens.settings

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.tv.material3.Button
import androidx.tv.material3.Text
import androidx.tv.material3.MaterialTheme
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.voice.VoiceProviderSearch
import com.nuvio.tv.data.local.VoiceSearchPreferences
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.repository.AddonRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class LumoraVoiceSettingsViewModel @Inject constructor(
    private val preferences: VoiceSearchPreferences,
    private val profiles: ProfileManager,
    addonRepository: AddonRepository,
    @ApplicationContext private val context: Context
) : ViewModel() {
    val settings = preferences.settings
    val addons = addonRepository.getInstalledAddons()
    val profile = profiles.activeProfileId
    private fun write(profileId: Int, block: suspend () -> Unit) {
        viewModelScope.launch {
            if (profile.value != profileId) return@launch
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { Toast.makeText(context, "Unable to save voice settings", Toast.LENGTH_SHORT).show() }
        }
    }
    fun enable(enabled: Boolean, profileId: Int) = write(profileId) { preferences.setEnabled(enabled, profileId) }
    fun move(addons: List<Addon>, key: String, direction: Int, profileId: Int) =
        write(profileId) { preferences.move(addons, key, direction, profileId) }
    fun togglePin(key: String, profileId: Int) = write(profileId) { preferences.togglePin(key, profileId) }
    fun moveCatalog(addons: List<Addon>, key: String, direction: Int, profileId: Int) =
        write(profileId) { preferences.moveCatalog(addons, key, direction, profileId) }
    fun reset(profileId: Int) = write(profileId) { preferences.reset(profileId) }
}

@OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)
@Composable
fun LumoraVoiceSettings(viewModel: LumoraVoiceSettingsViewModel = hiltViewModel()) {
    val profile by viewModel.profile.collectAsStateWithLifecycle()
    key(profile) {
        val prefs by viewModel.settings.collectAsStateWithLifecycle(initialValue = null)
        val addons by viewModel.addons.collectAsStateWithLifecycle(initialValue = emptyList())
        val current = prefs
        if (current != null) {
        val ordered = VoiceProviderSearch.ordered(addons, current.providerOrder).sortedBy { if (VoiceProviderSearch.key(it) in current.pinnedProviders) 0 else 1 }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Voice playback", style = MaterialTheme.typography.titleMedium)
            Text("Say Play Zee Talkies using the Search microphone. Provider priority applies to exact matches.", style = MaterialTheme.typography.bodySmall)
            Button(onClick = { viewModel.enable(!current.enabled, profile) }) {
                Text(if (current.enabled) "Voice autoplay: On" else "Voice autoplay: Off")
            }
            if (ordered.isEmpty()) Text("Install and enable a provider first.")
            ordered.forEachIndexed { index, addon ->
                val providerKey = VoiceProviderSearch.key(addon)
                key(providerKey) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("${index + 1}. ${addon.displayName}", modifier = Modifier.weight(1f))
                        Button(onClick = { viewModel.togglePin(providerKey, profile) }) { Text(if (providerKey in current.pinnedProviders) "Unpin" else "Pin") }
                        Button(onClick = { viewModel.move(addons, providerKey, -1, profile) }, enabled = index > 0) { Text("↑") }
                        Button(onClick = { viewModel.move(addons, providerKey, 1, profile) }, enabled = index < ordered.lastIndex) { Text("↓") }
                    }
                }
            }
            Text("Live TV source priority", style = MaterialTheme.typography.titleMedium)
            Text("Order individual TV catalogues within bridge add-ons.", style = MaterialTheme.typography.bodySmall)
            val sources = VoiceProviderSearch.orderedCatalogs(addons, current.catalogOrder)
                .filter { VoiceProviderSearch.isLive(it.second.type) }
            sources.forEachIndexed { index, (addon, catalog) ->
                val sourceKey = VoiceProviderSearch.catalogKey(addon, catalog)
                key(sourceKey) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("${index + 1}. ${VoiceProviderSearch.catalogName(catalog)}", modifier = Modifier.weight(1f))
                        Button(onClick = { viewModel.moveCatalog(addons, sourceKey, -1, profile) }, enabled = index > 0) { Text("↑") }
                        Button(onClick = { viewModel.moveCatalog(addons, sourceKey, 1, profile) }, enabled = index < sources.lastIndex) { Text("↓") }
                    }
                }
            }
            Button(onClick = { viewModel.reset(profile) }) { Text("Reset provider priority") }
            Text("Say Play Zee Talkies from Crown TV to request one provider. If no unique match is found, choose in Search.", style = MaterialTheme.typography.bodySmall)
        }
        }
    }
}
