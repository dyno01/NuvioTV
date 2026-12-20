package com.nuvio.tv.core.lumora

import android.content.Context
import com.nuvio.tv.core.diagnostics.LumoraLiveDiagnostics
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.local.LumoraFavouriteRoutes
import com.nuvio.tv.data.local.LumoraLiveHealth
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.repository.CatalogRepository
import com.nuvio.tv.domain.repository.StreamRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Catalog, authorized stream metadata and bounded manifest/header checks. No video segments, decoders, or
 * continuous probing. A single audit at a time, cancelled when the library leaves composition. */
@Singleton
class FavouriteChannelAudit @Inject constructor(
    @ApplicationContext private val context: Context,
    private val catalogs: CatalogRepository,
    private val streams: StreamRepository
) {
    private val gate = Mutex()
    private val probeClient by lazy {
        okhttp3.OkHttpClient.Builder().callTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true).retryOnConnectionFailure(false)
            .addInterceptor(com.nuvio.tv.ui.screens.player.PlayerPlaybackNetworking.userAgentFallbackInterceptor)
            .build()
    }
    private enum class Probe { REACHABLE, REJECTED, UNKNOWN }

    private suspend fun probe(stream: com.nuvio.tv.domain.model.Stream): Probe =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val url = stream.url ?: return@withContext Probe.UNKNOWN
            val manifest = url.substringBefore('?').lowercase().let { it.endsWith(".m3u8") || it.endsWith(".mpd") }
            try {
                val request = okhttp3.Request.Builder().url(url).apply {
                    val headers = com.nuvio.tv.ui.screens.player.PlayerMediaSourceFactory.sanitizeHeaders(
                        stream.behaviorHints?.proxyHeaders?.request)
                    headers.forEach { (key, value) -> header(key, value) }
                    if (headers.keys.none { it.equals("User-Agent", true) }) {
                        header("User-Agent", com.nuvio.tv.ui.screens.player.PlayerMediaSourceFactory.DEFAULT_USER_AGENT)
                    }
                    if (manifest) get() else head()
                }.build()
                probeClient.newCall(request).execute().use { response ->
                    when {
                        manifest && response.code in setOf(401, 403, 404, 410) -> Probe.REJECTED
                        !response.isSuccessful -> Probe.UNKNOWN
                        manifest -> {
                            val text = response.peekBody(4096L).string().trimStart()
                            if (text.startsWith("#EXTM3U") || text.contains("<MPD")) Probe.REACHABLE else Probe.UNKNOWN
                        }
                        response.header("Content-Type")?.contains("text/html", true) == true -> Probe.UNKNOWN
                        else -> Probe.REACHABLE
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { Probe.UNKNOWN }
        }
    private data class Candidate(val addon: Addon, val id: String, val type: String,
                                 val declared: LiveSourcePolicy.Quality)
    private data class Lookup(val candidates: List<Candidate>, val complete: Boolean)
    private data class Source(val candidate: Candidate, val quality: LiveSourcePolicy.Quality, val cost: Long, val probe: Probe)

    suspend fun refresh(profile: Int, entries: List<LibraryEntry>, installed: List<Addon>, canContinue: () -> Boolean = { true }) = gate.withLock {
        val enabled = installed.filter { it.enabled }
        if (enabled.isEmpty()) return@withLock
        val routes = LumoraFavouriteRoutes(context, profile)
        val health = LumoraLiveHealth(context, profile)
        val pending = entries.distinctBy { Triple(it.type, it.id, it.addonBaseUrl) }
            .filter { routes.needsAudit(it, enabled) || routes.needsReplacement(it, installed) }
            .sortedByDescending { routes.needsReplacement(it, installed) }
        for (batch in pending.chunked(3)) {
            if (!canContinue()) return@withLock
            coroutineScope { batch.map { entry -> async {
                auditEntry(entry, enabled, routes, health, canContinue)
            } }.awaitAll() }
        }
    }

    private suspend fun auditEntry(entry: LibraryEntry, enabled: List<Addon>, routes: LumoraFavouriteRoutes,
                                   health: LumoraLiveHealth, canContinue: () -> Boolean) {
            if (!canContinue()) return
            val identity = LiveSourcePolicy.identity(entry.name)
            if (identity.name.isBlank()) return
            val original = enabled.firstOrNull { it.baseUrl == entry.addonBaseUrl }
            val verified = routes.route(entry, enabled)
            val required = identity.quality
            var complete = true
            val candidates = mutableListOf<Candidate>()
            if (original != null) candidates += Candidate(original, entry.id, entry.type, required)
            if (verified != null) enabled.firstOrNull { it.baseUrl == verified.addonBaseUrl }?.let {
                candidates += Candidate(it, verified.id, verified.type, identity.quality)
            }
            // Search each provider independently; a failed search is not proof of absence.
            for (addon in enabled.filter { it.baseUrl != original?.baseUrl && it.catalogs.any { c ->
                    c.type == ContentType.TV || c.type == ContentType.CHANNEL } }) {
                if (!canContinue()) return
                val found = search(addon, identity, required)
                candidates += found.candidates
                if (original == null && routes.route(entry, enabled) == null) {
                    found.candidates.firstOrNull { LiveSourcePolicy.sameChannel(identity,
                        LiveSourcePolicy.Identity(identity.name, it.declared)) }?.let {
                        routes.rememberMapping(entry, it.id, it.type, it.addon, it.declared)
                    }
                }
                complete = complete && found.complete
                delay(250)
            }
            // Disabled or missing providers cannot be played. Promote an exact catalogue
            // match immediately without waiting for slow stream probes.
            if (original == null && verified == null) {
                candidates.firstOrNull { LiveSourcePolicy.sameChannel(identity,
                    LiveSourcePolicy.Identity(identity.name, it.declared)) }?.let {
                    routes.rememberMapping(entry, it.id, it.type, it.addon, it.declared)
                }
            }
            val unique = candidates.distinctBy { Triple(it.addon.baseUrl, it.type, it.id) }
            if (unique.size > 6) complete = false
            val available = mutableListOf<Source>()
            for (candidate in unique.take(6)) {
                if (!canContinue()) return
                if (original == null && available.any { it.probe == Probe.REACHABLE }) break
                val response = withTimeoutOrNull(15_000L) {
                    streams.getStreamsFromAddon(candidate.addon, candidate.type, candidate.id)
                } as? NetworkResult.Success
                if (response == null) {
                    complete = false
                    continue
                }
                val matching = health.available(entry.name, response.data).filter { LumoraLiveHealth.direct(it) }
                val ranked = matching.sortedBy { health.playbackCost(health.key(entry.name, it)) }
                if (ranked.size > 2) complete = false
                for (stream in ranked.take(2)) {
                    if (!canContinue()) return
                    val quality = LiveSourcePolicy.primaryStreamQuality(stream.name, stream.quality, stream.title, stream.description)
                        .takeUnless { it == LiveSourcePolicy.Quality.UNKNOWN } ?: candidate.declared
                    if (LiveSourcePolicy.replacementQuality(identity, required, quality,
                            LiveSourcePolicy.genericHd(stream.name, stream.quality))) {
                        val checked = probe(stream)
                        if (checked == Probe.REJECTED) continue
                        if (checked == Probe.UNKNOWN) complete = false
                        available += Source(candidate, quality, health.playbackCost(health.key(entry.name, stream)), checked)
                    }
                }
            }
            val originalAvailable = available.any { it.candidate.addon.baseUrl == original?.baseUrl }
            val originalReachable = available.any { it.candidate.addon.baseUrl == original?.baseUrl && it.probe == Probe.REACHABLE }
            val backup = available.filter { it.candidate.addon.baseUrl != original?.baseUrl }
                .minWithOrNull(compareBy<Source> { it.probe != Probe.REACHABLE }.thenBy { it.cost })
            if (backup != null) {
                routes.rememberBackup(entry, backup.candidate.id, backup.candidate.type, backup.candidate.addon,
                    backup.quality, useNow = !originalAvailable || (!originalReachable && backup.probe == Probe.REACHABLE))
            } else if (complete && available.isEmpty() && (original != null || entry.addonBaseUrl != null)) {
                for (candidate in unique) routes.forget(candidate.id, candidate.type, entry.name)
                routes.forget(entry.id, entry.type, entry.name)
                routes.markUnavailable(entry.name)
            }
            if (originalReachable || backup?.probe == Probe.REACHABLE) routes.markAvailable(entry.name)
            // Metadata advertisements on their own never clear a prior playback failure.
            if (complete || backup != null || originalReachable) routes.audited(entry, enabled)
            LumoraLiveDiagnostics.playback(context, "favourite_audit", original?.displayName, entry.name,
                null, null, required, count = available.size, reason = when {
                    backup != null -> "backup_advertised"
                    !complete -> "incomplete_lookup"
                    available.isEmpty() -> "no_eligible_stream"
                    else -> "original_advertised"
                })
            delay(250)
    }

    private suspend fun search(addon: Addon, identity: LiveSourcePolicy.Identity,
                               required: LiveSourcePolicy.Quality): Lookup {
        val cached = LiveStationIndex.matches(addon.baseUrl, identity, required)
        if (cached.isNotEmpty()) return Lookup(cached.map { Candidate(addon, it.id, it.type, it.identity.quality) }, false)
        val stations = addon.catalogs.filter {
            (it.type == ContentType.TV || it.type == ContentType.CHANNEL) && LiveSourcePolicy.stationCatalog(it.name)
        }
        if (stations.isEmpty()) return Lookup(emptyList(), false)
        val found = mutableListOf<Candidate>()
        var complete = true
        for (catalog in stations.take(4)) {
            val search = catalog.extra.any { it.name.equals("search", true) } ||
                catalog.extraSupported.any { it.equals("search", true) } || catalog.extraRequired.any { it.equals("search", true) }
            val requiredExtra = catalog.extra.filter { it.isRequired && !it.name.equals("search", true) && !it.name.equals("skip", true) }
            if (!search || requiredExtra.isNotEmpty() || catalog.extraRequired.any {
                    !it.equals("search", true) && !it.equals("skip", true) }) {
                complete = false
                continue
            }
            val page = withTimeoutOrNull(10_000L) {
                catalogs.getCatalog(addon.baseUrl, addon.id, addon.displayName, catalog.id, catalog.name,
                    catalog.apiType, extraArgs = mapOf("search" to LiveSourcePolicy.catalogSearch(identity)),
                    supportsSkip = false).first { it !is NetworkResult.Loading }
            } as? NetworkResult.Success
            if (page == null) {
                complete = false
                continue
            }
            if (page.data.hasMore) complete = false
            page.data.items.filter {
                (it.type == ContentType.TV || it.type == ContentType.CHANNEL) &&
                    LiveSourcePolicy.sameChannelForPlayback(identity, LiveSourcePolicy.identity(it.name), required)
            }.forEach { found += Candidate(addon, it.id, it.apiType, LiveSourcePolicy.identity(it.name).quality) }
        }
        return Lookup(found.distinctBy { it.type to it.id }, complete && stations.size <= 4)
    }
}
