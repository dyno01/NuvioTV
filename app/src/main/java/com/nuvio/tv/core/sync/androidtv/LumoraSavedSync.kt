package com.nuvio.tv.core.sync.androidtv

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.repository.LibraryRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import javax.inject.Inject
import javax.inject.Singleton

/** Observe the library even when its screen is not open. Publishing remains opt-in. */
@Singleton
class LumoraSavedSync @Inject constructor(
    @ApplicationContext private val context: Context,
    private val profiles: ProfileManager,
    private val library: LibraryRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
    fun start() {
        if (!SavedLauncherRows.isSupported(context) || !started.compareAndSet(false, true)) return
        scope.launch {
            profiles.activeProfileReady.first { it }
            val prefs = context.getSharedPreferences("lumora_launcher_optin", Context.MODE_PRIVATE)
            val changes = callbackFlow {
                val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(Unit) }
                prefs.registerOnSharedPreferenceChangeListener(listener)
                trySend(Unit)
                awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
            }
            combine(profiles.activeProfileId, changes) { profile, _ ->
                profile to prefs.getBoolean("enabled_$profile", false)
            }.distinctUntilChanged().flatMapLatest { (profile, enabled) ->
                LumoraSearchIndex.clear()
                if (!enabled) flowOf(Triple(profile, false, emptyList<com.nuvio.tv.domain.model.LibraryEntry>()))
                else combine(library.libraryItems, library.isSyncing) { items, syncing ->
                    if (syncing) null else Triple(profile, true, items)
                }.filterNotNull().debounce(750L)
            }.collectLatest { (profile, enabled, items) ->
                if (profiles.activeProfileId.value != profile || prefs.getBoolean("enabled_$profile", false) != enabled) return@collectLatest
                try {
                    if (enabled) {
                        LumoraSearchIndex.update(profile, items)
                        SavedLauncherRows.publish(context, profile, items, false, requestBrowsable = false)
                        if (profiles.activeProfileId.value == profile && prefs.getBoolean("enabled_$profile", false)) {
                            SavedLauncherRows.publish(context, profile, items, true, requestBrowsable = false)
                        }
                    } else {
                        SavedLauncherRows.remove(context)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    com.nuvio.tv.core.diagnostics.LumoraDiagnostics.record(context, "launcher_sync_failed")
                    Log.w("LumoraSavedSync", "Unable to refresh launcher rows", e)
                }
            }
        }
    }
}
