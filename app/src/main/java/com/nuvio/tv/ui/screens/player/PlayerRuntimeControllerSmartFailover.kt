package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.nuvio.tv.core.lumora.LiveBufferWindow
import com.nuvio.tv.core.diagnostics.LumoraLiveDiagnostics
import com.nuvio.tv.core.lumora.LiveSourcePolicy
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.local.LumoraLiveHealth
import com.nuvio.tv.data.local.LumoraServerPreferences
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.CatalogDescriptor
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Stream
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal fun PlayerRuntimeController.isLumoraLiveChannel(): Boolean =
    contentType.equals("channel", true) || (contentType.equals("tv", true) && (_uiState.value.isLive || lumoraLiveSession.confirmedLive))

private fun PlayerRuntimeController.channelTitle() = contentName?.takeIf { it.isNotBlank() } ?: title
private fun PlayerRuntimeController.connectedForFailover(): Boolean = runCatching {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val caps = manager.getNetworkCapabilities(manager.activeNetwork)
    caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
}.getOrDefault(false)

internal class LumoraLiveSession {
    var confirmedLive = false
    var hasSwitchedProvider = false
    var discoveryJob: Job? = null
    var discoveryAt = 0L
    var expectedQuality = LiveSourcePolicy.Quality.UNKNOWN
    var url = ""
    var samples = LiveBufferWindow()
    var healthySeconds = 0
    var startupSeconds = 0
    var observedAtMs = 0L
    var firstFrameRecorded = false
    var bufferStartMs = 0L
    var networkOffline = false
    var switchCount = 0
    var quality = LiveSourcePolicy.Quality.UNKNOWN
    val triedUrls = mutableSetOf<String>()
    var resolvedIds: List<LiveCatalogMatch>? = null
}

internal data class LiveCatalogMatch(val addon: Addon, val type: String, val id: String, val declaredQuality: LiveSourcePolicy.Quality)

private fun CatalogDescriptor.liveCatalog() = type == ContentType.TV || type == ContentType.CHANNEL

/** The search is metadata-only; no parallel players or video probes are opened. */
private suspend fun PlayerRuntimeController.findLiveCatalogMatches(
    addons: List<Addon>, identity: LiveSourcePolicy.Identity
): List<LiveCatalogMatch> = coroutineScope {
    val jobs = addons.flatMap { addon -> addon.catalogs.filter { it.liveCatalog() }.map { addon to it } }
        // Channel listings are more likely to contain a stable station than event/highlight lists.
        .sortedBy { (_, catalog) -> when {
            catalog.name.contains("channels", true) || catalog.name.contains("iptv", true) ||
                catalog.name.contains("jio tv", true) -> 0
            catalog.name.contains("highlights", true) || catalog.name.contains("upcoming", true) -> 2
            else -> 1
        } }.take(64)
    val result = mutableListOf<LiveCatalogMatch>()
    // Metadata only. Preserve completed batches if slow catalogs hit the overall budget.
    withTimeoutOrNull(21_000L) {
        for (batch in jobs.chunked(4)) {
            result += batch.map { (addon, catalog) -> async {
                val searchRequired = catalog.extra.any { it.name.equals("search", true) && it.isRequired } ||
                    catalog.extraRequired.any { it.equals("search", true) }
                val supportsSearch = searchRequired || catalog.extra.any { it.name.equals("search", true) } ||
                    catalog.extraSupported.any { it.equals("search", true) }
                val supportsSkip = catalog.extra.any { it.name.equals("skip", true) } ||
                    catalog.extraSupported.any { it.equals("skip", true) }
                val args = mutableMapOf<String, String>()
                for (extra in catalog.extra.filter { it.isRequired && !it.name.equals("search", true) && !it.name.equals("skip", true) }) {
                    val value = extra.defaultValue ?: extra.options?.firstOrNull() ?: return@async emptyList()
                    args[extra.name] = value
                }
                if (catalog.extraRequired.any { it !in args.keys && !it.equals("search", true) && !it.equals("skip", true) }) return@async emptyList()

                suspend fun findPages(query: String?, maxPages: Int): List<LiveCatalogMatch> {
                    val requestArgs = args.toMutableMap()
                    if (query != null) requestArgs["search"] = query
                    val matches = mutableListOf<LiveCatalogMatch>()
                    var skip = 0
                    repeat(if (supportsSkip) maxPages else 1) {
                        val row = withTimeoutOrNull(3500) {
                            catalogRepository.getCatalog(
                                addon.baseUrl, addon.id, addon.displayName, catalog.id, catalog.name,
                                catalog.apiType, skip = skip, skipStep = catalog.pageSize ?: 100,
                                extraArgs = requestArgs, supportsSkip = supportsSkip
                            ).first { it !is NetworkResult.Loading }
                        } as? NetworkResult.Success ?: return matches
                        val page = row.data
                        page.items.filter { item ->
                            (item.type == ContentType.CHANNEL || item.type == ContentType.TV) &&
                                LiveSourcePolicy.sameChannel(identity, LiveSourcePolicy.identity(item.name))
                        }.forEach { matches += LiveCatalogMatch(addon, it.apiType, it.id, LiveSourcePolicy.identity(it.name).quality) }
                        if (!page.hasMore || page.items.isEmpty() || matches.isNotEmpty()) return matches
                        skip = page.nextSkip.takeIf { it > skip } ?: (skip + page.skipStep.coerceAtLeast(1))
                    }
                    return matches
                }
                // Search the canonical name (not CRIC/provider decoration or quality suffix).
                // Some addons advertise search but do not index all their channels.
                val found = if (supportsSearch) findPages(identity.name, 3) else emptyList()
                if (found.isNotEmpty() || searchRequired) found
                else findPages(null, 2)
            } }.awaitAll().flatten()
        }
    }
    result.distinctBy { Triple(it.addon.baseUrl, it.type, it.id) }
}

private fun PlayerRuntimeController.liveDiagnostic(event: String, durationMs: Long? = null, count: Int? = null, reason: String? = null) {
    LumoraLiveDiagnostics.playback(
        context, event, currentAddonName, channelTitle(), _uiState.value.currentStreamName, currentStreamUrl,
        LiveSourcePolicy.heightQuality(currentVideoHeight).takeUnless { it == LiveSourcePolicy.Quality.UNKNOWN }
            ?: lumoraLiveSession.quality, durationMs, count, reason
    )
}

internal fun PlayerRuntimeController.startLumoraHealthMonitor() {
    lumoraHealthMonitorJob = scope.launch {
        while (true) {
            delay(1000)
            val session = lumoraLiveSession
            val now = android.os.SystemClock.elapsedRealtime()
            if (!isLumoraLiveChannel() || isInBackground || userPausedManually || party.state.value.party != null) {
                session.samples.reset()
                session.startupSeconds = 0
                session.bufferStartMs = 0
                continue
            }
            if (!connectedForFailover()) {
                if (!session.networkOffline) liveDiagnostic("network_unvalidated")
                session.networkOffline = true
                session.samples.reset()
                session.startupSeconds = 0
                session.bufferStartMs = 0
                continue
            }
            if (session.networkOffline) {
                liveDiagnostic("network_restored")
                session.networkOffline = false
                if (!session.firstFrameRecorded) session.observedAtMs = now
            }
            val state = _uiState.value
            session.confirmedLive = true
            if (session.url != currentStreamUrl) {
                session.url = currentStreamUrl
                session.samples.reset()
                session.healthySeconds = 0
                session.startupSeconds = 0
                session.observedAtMs = now
                session.firstFrameRecorded = false
                session.bufferStartMs = 0
                liveDiagnostic("source_selected")
            }
            if (sourceFallbackJob?.isActive == true || state.error != null || currentStreamUrl.isBlank()) continue
            if (hasRenderedFirstFrame) {
                val actual = LiveSourcePolicy.heightQuality(currentVideoHeight)
                if (session.expectedQuality != LiveSourcePolicy.Quality.UNKNOWN && actual != LiveSourcePolicy.Quality.UNKNOWN) {
                    if (actual != session.expectedQuality) {
                        tryLumoraLiveFailover("Replacement server reported a different picture quality")
                        continue
                    }
                    session.expectedQuality = LiveSourcePolicy.Quality.UNKNOWN
                }
                if (actual != LiveSourcePolicy.Quality.UNKNOWN) session.quality = actual
                if (!session.firstFrameRecorded) {
                    session.firstFrameRecorded = true
                    val startupMs = lastPlaybackDiagnosticsForReport.takeIf {
                        it.streamUrl == currentStreamUrl && it.firstFrameMs >= 0
                    }?.firstFrameMs ?: (now - session.observedAtMs).coerceAtLeast(0)
                    lumoraHealth.measurement(activeLumoraHealthKey(), startupMs = startupMs)
                    liveDiagnostic("first_frame", durationMs = startupMs)
                }
                if (state.isBuffering) {
                    if (session.bufferStartMs == 0L) {
                        session.bufferStartMs = now
                        liveDiagnostic("buffer_started")
                    }
                    session.healthySeconds = 0
                    if (session.samples.sample(true)) tryLumoraLiveFailover("Live stream keeps buffering", recoverable = true)
                } else if (state.isPlaying) {
                    if (session.bufferStartMs != 0L) {
                        val bufferedMs = now - session.bufferStartMs
                        lumoraHealth.measurement(activeLumoraHealthKey(), bufferMs = bufferedMs)
                        liveDiagnostic("buffer_ended", durationMs = bufferedMs)
                        session.bufferStartMs = 0L
                    }
                    session.samples.sample(false)
                    session.healthySeconds++
                    if (session.healthySeconds == 3) lumoraHealth.observed(activeLumoraHealthKey())
                    if (session.healthySeconds == 8 && session.discoveryJob?.isActive != true &&
                        (session.resolvedIds == null || android.os.SystemClock.elapsedRealtime() - session.discoveryAt > 300_000L)) {
                        session.discoveryJob = scope.launch {
                            try {
                                val addons = withTimeoutOrNull(2000) { addonRepository.getInstalledAddons().first() }
                                    .orEmpty().filter { it.enabled }
                                val ordered = lumoraProviderPreferences.prioritize(addons, profileId)
                                session.resolvedIds = findLiveCatalogMatches(ordered, LiveSourcePolicy.identity(channelTitle()))
                                liveDiagnostic("catalog_matches_found", count = session.resolvedIds.orEmpty().size)
                                session.discoveryAt = android.os.SystemClock.elapsedRealtime()
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { /* metadata discovery is best-effort */ }
                        }
                    }
                    if (session.healthySeconds == 60) {
                        lumoraHealth.healthy(activeLumoraHealthKey())
                        lumoraHealth.measurement(activeLumoraHealthKey(), bufferMs = 0)
                        liveDiagnostic("stable_playback", durationMs = 60_000)
                        session.switchCount = 0
                        session.triedUrls.clear()
                    }
                } else session.samples.reset()
            } else if (state.isBuffering && ++session.startupSeconds >= 18) {
                tryLumoraLiveFailover("Live stream failed to start")
            }
        }
    }
}

private fun PlayerRuntimeController.activeLumoraHealthKey() =
    lumoraHealth.key(channelTitle(), currentAddonName, _uiState.value.currentStreamName, currentStreamUrl)

internal fun PlayerRuntimeController.tryLumoraLiveFailover(message: String, recoverable: Boolean = false): Boolean {
    if (!isLumoraLiveChannel() || isInBackground || userPausedManually || party.state.value.party != null) return false
    if (sourceFallbackJob?.isActive == true) return true
    if (!connectedForFailover() || currentStreamUrl.isBlank()) return false
    val session = lumoraLiveSession
    val failedUrl = currentStreamUrl
    val channel = channelTitle()
    val identity = LiveSourcePolicy.identity(channel)
    if (identity.name.isBlank() || session.switchCount >= 5) return false
    val failedProvider = currentAddonName
    val actual = LiveSourcePolicy.heightQuality(currentVideoHeight)
    val requiredQuality = session.expectedQuality.takeUnless { it == LiveSourcePolicy.Quality.UNKNOWN }
        ?: actual.takeUnless { it == LiveSourcePolicy.Quality.UNKNOWN }
        ?: session.quality.takeUnless { it == LiveSourcePolicy.Quality.UNKNOWN }
        ?: LiveSourcePolicy.streamQuality(_uiState.value.currentStreamName, currentStreamDescription)
            .takeUnless { it == LiveSourcePolicy.Quality.UNKNOWN } ?: identity.quality
    session.quality = requiredQuality
    session.triedUrls += failedUrl
    val key = activeLumoraHealthKey()
    if (session.bufferStartMs != 0L) {
        val duration = android.os.SystemClock.elapsedRealtime() - session.bufferStartMs
        lumoraHealth.measurement(key, bufferMs = duration)
        liveDiagnostic("buffer_abandoned", durationMs = duration)
        session.bufferStartMs = 0
    }
    lumoraHealth.failure(key)
    session.switchCount++
    liveDiagnostic("source_quarantined", durationMs = LiveBufferWindow.cooldownMs(lumoraHealth.failures(key)))
    liveDiagnostic("failover_started", count = session.switchCount, reason = when {
        recoverable -> "rebuffer_threshold"
        message.contains("quality", true) -> "quality_mismatch"
        !hasRenderedFirstFrame -> "startup_or_playback_error"
        else -> "playback_error"
    })
    sourceFallbackJob = scope.launch {
        session.discoveryJob?.let { job -> withTimeoutOrNull(2500) { job.join() }; job.cancel() }
        showRecoveryOverlay()
        try {
        val addons = withTimeoutOrNull(2000) { addonRepository.getInstalledAddons().first() }
            .orEmpty().filter { it.enabled }
        val orderedAddons = lumoraProviderPreferences.prioritize(addons, profileId)
        val sameProvider = orderedAddons.filter { it.displayName == failedProvider }
        val directId = currentVideoId ?: contentId
        val directMatches = if (directId != null && sameProvider.size == 1 &&
            !session.hasSwitchedProvider) sameProvider.map { LiveCatalogMatch(it, contentType ?: "channel", directId, identity.quality) } else emptyList()
        suspend fun candidate(matches: List<LiveCatalogMatch>): Stream? {
            for (batch in matches.chunked(4)) {
                val streams = coroutineScope { batch.map { match -> async {
                    val response = withTimeoutOrNull(5000) { streamRepository.getStreamsFromAddon(match.addon, match.type, match.id) }
                    (response as? NetworkResult.Success)?.data.orEmpty().map { stream ->
                        val announced = LiveSourcePolicy.streamQuality(stream.quality, stream.name, stream.title, stream.description)
                        stream to announced.takeUnless { it == LiveSourcePolicy.Quality.UNKNOWN }.let { it ?: match.declaredQuality }
                    }
                } }.awaitAll().flatten() }
                val eligible = lumoraHealth.available(channel, streams.filter { (stream, quality) ->
                    LumoraLiveHealth.direct(stream) && stream.url !in session.triedUrls &&
                        LiveSourcePolicy.compatibleQuality(identity, requiredQuality, quality)
                }.map { it.first })
                val ranked = LumoraServerPreferences.ordered(context, profileId, eligible)
                    .sortedWith(compareBy<Stream> { lumoraHealth.failures(lumoraHealth.key(channel, it)) }
                        .thenBy { lumoraHealth.playbackCost(lumoraHealth.key(channel, it)) })
                ranked.firstOrNull()?.let { return it }
            }
            return null
        }
        val next = withTimeoutOrNull(32_000) {
            candidate(directMatches) ?: run {
                // A previously empty or expired discovery is not evidence that other addons are unavailable.
                val matches = session.resolvedIds?.takeIf {
                    it.isNotEmpty() && android.os.SystemClock.elapsedRealtime() - session.discoveryAt < 300_000L
                } ?: findLiveCatalogMatches(orderedAddons, identity).also {
                    session.resolvedIds = it
                    session.discoveryAt = android.os.SystemClock.elapsedRealtime()
                    liveDiagnostic("catalog_matches_found", count = it.size)
                }
                candidate(matches.filter { match -> orderedAddons.any { it.baseUrl == match.addon.baseUrl } }.sortedBy { if (it.addon.displayName == failedProvider) 0 else 1 })
            }
        }
        if (currentStreamUrl != failedUrl || isInBackground || userPausedManually || !connectedForFailover()) return@launch
        if (recoverable && _uiState.value.isPlaying && !_uiState.value.isBuffering) {
            session.samples.reset()
            liveDiagnostic("failover_recovered")
            return@launch
        }
        if (next != null) {
            session.expectedQuality = requiredQuality
            session.triedUrls += next.url.orEmpty()
            session.samples.reset()
            session.startupSeconds = 0
            session.hasSwitchedProvider = session.hasSwitchedProvider || next.addonName != failedProvider
            LumoraLiveDiagnostics.playback(context, "replacement_selected", next.addonName, channel,
                next.name, next.url, requiredQuality, count = session.switchCount)
            switchToSourceStream(next)
            autoSelectedSourceUrl = currentStreamUrl
            com.nuvio.tv.core.diagnostics.LumoraDiagnostics.record(context, "live_failover_switched")
        } else {
            liveDiagnostic("failover_exhausted", count = session.switchCount)
            streamCacheKey?.let { streamLinkCacheDataStore.remove(it) }
            _uiState.update { it.copy(error = message, isBuffering = false, showLoadingOverlay = false, showPauseOverlay = false) }
        }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            liveDiagnostic("failover_error", count = session.switchCount)
            if (currentStreamUrl == failedUrl && !isInBackground) _uiState.update {
                it.copy(error = message, isBuffering = false, showLoadingOverlay = false, showPauseOverlay = false)
            }
        }
    }
    return true
}
