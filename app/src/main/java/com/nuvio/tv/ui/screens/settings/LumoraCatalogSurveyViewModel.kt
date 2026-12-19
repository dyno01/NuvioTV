package com.nuvio.tv.ui.screens.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import com.nuvio.tv.core.diagnostics.LumoraDiagnostics
import com.nuvio.tv.core.diagnostics.LumoraLiveDiagnostics
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.CatalogRepository
import com.nuvio.tv.domain.repository.StreamRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/** Manual, rate-limited metadata survey; never opens video URLs or starts extra decoders. */
@HiltViewModel
class LumoraCatalogSurveyViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val addons: AddonRepository,
    private val catalogs: CatalogRepository,
    private val streams: StreamRepository
) : ViewModel() {
    suspend fun scan(): String = withContext(Dispatchers.IO) {
        check(LumoraDiagnostics.enabled(context))
        val installed = withTimeoutOrNull(6_000) {
            addons.installedAddonsLoaded.first { it }
            addons.getInstalledAddons().first()
        } ?: return@withContext "Addon list not ready. Try again shortly."
        LumoraLiveDiagnostics.manifests(context, installed)
        val allCatalogs = installed.filter { it.enabled }.flatMap { addon ->
            addon.catalogs.filter { it.type == ContentType.TV || it.type == ContentType.CHANNEL }.map { addon to it }
        }
        var checked = 0
        var successful = 0
        var skipped = 0
        var channelCount = 0
        val samples = mutableListOf<Triple<com.nuvio.tv.domain.model.Addon, String, String>>()
        for (batch in allCatalogs.take(64).chunked(2)) {
            if (!LumoraDiagnostics.enabled(context)) return@withContext "Collection disabled; scan stopped."
            val results = coroutineScope {
                batch.map { (addon, catalog) -> async {
                    val args = mutableMapOf<String, String>()
                    for (extra in catalog.extra.filter { it.isRequired && !it.name.equals("skip", true) }) {
                        // A required search term cannot be inferred honestly; leave it unprobed.
                        if (extra.name.equals("search", true)) return@async Triple(addon, false, null)
                        args[extra.name] = extra.defaultValue ?: extra.options?.firstOrNull()
                            ?: return@async Triple(addon, false, null)
                    }
                    if (catalog.extraRequired.any { it !in args && !it.equals("skip", true) }) {
                        return@async Triple(addon, false, null)
                    }
                    val supportsSkip = catalog.extra.any { it.name.equals("skip", true) } ||
                        catalog.extraSupported.any { it.equals("skip", true) }
                    val result = withTimeoutOrNull(6_000) {
                        catalogs.getCatalog(addon.baseUrl, addon.id, addon.displayName, catalog.id, catalog.name,
                            catalog.apiType, skipStep = catalog.pageSize ?: 100, extraArgs = args,
                            supportsSkip = supportsSkip, bypassPrefetch = true).first { it !is NetworkResult.Loading }
                    }
                    Triple(addon, true, (result as? NetworkResult.Success)?.data)
                } }.awaitAll()
            }
            for ((addon, attempted, row) in results) {
                if (!attempted) { skipped++; continue }
                checked++
                if (row == null) continue
                successful++
                channelCount += row.items.size
                row.items.firstOrNull { it.type == ContentType.CHANNEL || it.type == ContentType.TV }?.let {
                    samples += Triple(addon, it.apiType, it.id)
                }
            }
        }
        // One representative channel per returned catalog, deduplicated; at most 24 metadata lookups.
        val sampleList = samples.distinctBy { (addon, type, id) -> Triple(addon.baseUrl, type, id) }.take(24)
        var sampleSuccess = 0
        for (batch in sampleList.chunked(2)) {
            if (!LumoraDiagnostics.enabled(context)) return@withContext "Collection disabled; scan stopped."
            sampleSuccess += coroutineScope {
                batch.map { (addon, type, id) -> async {
                    val result = withTimeoutOrNull(5_000) { streams.getStreamsFromAddon(addon, type, id) }
                    (result as? NetworkResult.Success)?.data?.isNotEmpty() == true
                } }.awaitAll().count { it }
            }
        }
        "${successful}/${checked} catalogs responded • $channelCount channel entries • $sampleSuccess/${sampleList.size} server samples returned streams • ${skipped + (allCatalogs.size - 64).coerceAtLeast(0)} not probed. Export for details."
    }
}
