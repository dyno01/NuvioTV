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
    var qualityVerificationAt = 0L
    var url = ""
    var samples = LiveBufferWindow()
    var healthySeconds = 0
    var startupSeconds = 0
    var observedAtMs = 0L
    var firstFrameRecorded = false
    var bufferStartMs = 0L
    var networkOffline = false
    var switchCount = 0
    var nextBufferFailoverAt = 0L
    var bandwidthBps = 0L
    var bandwidthAtMs = 0L
    var quality = LiveSourcePolicy.Quality.UNKNOWN
    val triedUrls = mutableSetOf<String>()
    var resolvedIds: List<LiveCatalogMatch>? = null
}

internal data class LiveCatalogMatch(
    val addon: Addon, val type: String, val id: String,
    val declaredQuality: LiveSourcePolicy.Quality, val genericHd: Boolean = false
)

private fun CatalogDescriptor.liveCatalog() = type == ContentType.TV || type == ContentType.CHANNEL

/** The search is metadata-only; no parallel players or video probes are opened. */
private suspend fun PlayerRuntimeController.findLiveCatalogMatches(
    addons: List<Addon>, identity: LiveSourcePolicy.Identity, actualQuality: LiveSourcePolicy.Quality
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
                                LiveSourcePolicy.sameChannelForPlayback(identity, LiveSourcePolicy.identity(item.name), actualQuality)
                        }.forEach { matches += LiveCatalogMatch(addon, it.apiType, it.id,
                            LiveSourcePolicy.identity(it.name).quality, LiveSourcePolicy.genericHd(it.name)) }
                        if (!page.hasMore || page.items.isEmpty() || matches.isNotEmpty()) return matches
                        skip = page.nextSkip.takeIf { it > skip } ?: (skip + page.skipStep.coerceAtLeast(1))
                    }
                    return matches
                }
                // Search the canonical name (not CRIC/provider decoration or quality suffix).
                // Some addons advertise search but do not index all their channels.
                val found = if (supportsSearch) findPages(LiveSourcePolicy.catalogSearch(identity), 3) else emptyList()
                if (found.isNotEmpty() || searchRequired) found
                else findPages(null, 2)
            } }.awaitAll().flatten()
        }
    }
    val unique = result.distinctBy { Triple(it.addon.baseUrl, it.type, it.id) }
    // Report each installed live addon's match count, including 0.
    addons.filter { addon -> addon.catalogs.any { it.liveCatalog() } }.forEach { addon ->
        LumoraLiveDiagnostics.playback(context, "catalog_matches_by_addon", addon.displayName,
            channelTitle(), null, null, actualQuality,
            count = unique.count { it.addon.baseUrl == addon.baseUrl })
    }
    unique
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun PlayerRuntimeController.liveDiagnostic(event: String, durationMs: Long? = null, count: Int? = null, reason: String? = null) {
    LumoraLiveDiagnostics.playback(
        context, event, currentAddonName, channelTitle(), _uiState.value.currentStreamName, currentStreamUrl,
        LiveSourcePolicy.heightQuality(currentVideoHeight).takeUnless { it == LiveSourcePolicy.Quality.UNKNOWN }
            ?: lumoraLiveSession.quality, durationMs, count, reason,
        bandwidthBps = lumoraLiveSession.bandwidthBps.takeIf {
            it > 0 && android.os.SystemClock.elapsedRealtime() - lumoraLiveSession.bandwidthAtMs < 15_000L
        },
        videoBitrateBps = _exoPlayer?.videoFormat?.bitrate?.takeIf { it > 0 },
        bufferedMs = _exoPlayer?.totalBufferedDuration?.coerceAtLeast(0L)
    )
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun PlayerRuntimeController.liveNetworkConstrained(): Boolean {
    val session = lumoraLiveSession
    val video = _exoPlayer?.videoFormat?.bitrate ?: return false
    return LiveSourcePolicy.networkConstrained(
        session.bandwidthBps, video, android.os.SystemClock.elapsedRealtime() - session.bandwidthAtMs
    )
}

/** ABR may start below the feed's supported quality. Do not mistake this for another channel. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun PlayerRuntimeController.supportsLiveQuality(quality: LiveSourcePolicy.Quality): Boolean =
    _exoPlayer?.currentTracks?.groups?.any { group ->
        group.type == androidx.media3.common.C.TRACK_TYPE_VIDEO && group.isSelected &&
            (0 until group.length).any { index ->
                group.isTrackSupported(index) &&
                    LiveSourcePolicy.heightQuality(group.getTrackFormat(index).height) == quality
            }
    } == true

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
                session.qualityVerificationAt = 0L
                session.nextBufferFailoverAt = 0L
                session.bandwidthBps = 0L
                session.bandwidthAtMs = 0L
                liveDiagnostic("source_selected")
            }
            if (sourceFallbackJob?.isActive == true || state.error != null || currentStreamUrl.isBlank()) continue
            if (hasRenderedFirstFrame) {
                val actual = LiveSourcePolicy.heightQuality(currentVideoHeight)
                if (session.expectedQuality != LiveSourcePolicy.Quality.UNKNOWN) {
                    if (session.qualityVerificationAt == 0L) session.qualityVerificationAt = now
                    val supported = supportsLiveQuality(session.expectedQuality)
                    if (actual == LiveSourcePolicy.Quality.UNKNOWN && !supported) {
                        if (now - session.qualityVerificationAt >= 8_000L) {
                            tryLumoraLiveFailover("Replacement server quality could not be verified")
                        }
                        continue
                    }
                    if (actual != session.expectedQuality && !supported) {
                        tryLumoraLiveFailover("Replacement server reported a different picture quality")
                        continue
                    }
                    session.quality = session.expectedQuality
                    session.expectedQuality = LiveSourcePolicy.Quality.UNKNOWN
                }
                if (actual != LiveSourcePolicy.Quality.UNKNOWN &&
                    (session.quality == LiveSourcePolicy.Quality.UNKNOWN || actual.ordinal > session.quality.ordinal)) {
                    session.quality = actual
                }
                // A selected adaptive group identifies the feed even when the current
                // representation is temporarily lower due to poor throughput.
                if (!session.firstFrameRecorded) {
                    val feedQuality = listOf(LiveSourcePolicy.Quality.UHD, LiveSourcePolicy.Quality.FHD,
                        LiveSourcePolicy.Quality.HD, LiveSourcePolicy.Quality.SD).firstOrNull { supportsLiveQuality(it) }
                    if (feedQuality != null && (session.quality == LiveSourcePolicy.Quality.UNKNOWN ||
                            feedQuality.ordinal > session.quality.ordinal)) session.quality = feedQuality
                }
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
                    if (session.samples.sample(true) && now >= session.nextBufferFailoverAt) {
                        tryLumoraLiveFailover("Live stream keeps buffering", recoverable = true)
                    }
                } else if (state.isPlaying) {
                    if (session.bufferStartMs != 0L) {
                        val bufferedMs = now - session.bufferStartMs
                        if (!liveNetworkConstrained()) lumoraHealth.measurement(activeLumoraHealthKey(), bufferMs = bufferedMs)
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
                                session.resolvedIds = findLiveCatalogMatches(ordered, LiveSourcePolicy.identity(channelTitle()), session.quality)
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
                        session.nextBufferFailoverAt = 0L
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
        ?: session.quality.takeUnless { it == LiveSourcePolicy.Quality.UNKNOWN }
        ?: actual.takeUnless { it == LiveSourcePolicy.Quality.UNKNOWN }
        ?: LiveSourcePolicy.streamQuality(_uiState.value.currentStreamName, currentStreamDescription)
            .takeUnless { it == LiveSourcePolicy.Quality.UNKNOWN } ?: identity.quality
    session.quality = requiredQuality
    val networkConstrained = recoverable && liveNetworkConstrained()
    val key = activeLumoraHealthKey()
    if (session.bufferStartMs != 0L) {
        val duration = android.os.SystemClock.elapsedRealtime() - session.bufferStartMs
        if (!networkConstrained) lumoraHealth.measurement(key, bufferMs = duration)
        liveDiagnostic("buffer_threshold", durationMs = duration)
        session.bufferStartMs = 0
    }
    session.nextBufferFailoverAt = android.os.SystemClock.elapsedRealtime() + 30_000L
    liveDiagnostic("failover_started", count = session.switchCount, reason = when {
        networkConstrained -> "possible_bandwidth_shortfall"
        recoverable -> "rebuffer_threshold"
        message.contains("quality", true) -> "quality_mismatch"
        !hasRenderedFirstFrame -> "startup_or_playback_error"
        else -> "playback_error"
    })
    sourceFallbackJob = scope.launch {
        session.discoveryJob?.let { job -> withTimeoutOrNull(2500) { job.join() }; job.cancel() }
        if (!recoverable) showRecoveryOverlay()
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
                    val found = (response as? NetworkResult.Success)?.data.orEmpty()
                    if (found.isEmpty()) LumoraLiveDiagnostics.playback(context, "replacement_candidates",
                        match.addon.displayName, channel, null, null, requiredQuality, count = 0,
                        reason = "empty_or_lookup_failed")
                    found.map { stream ->
                        val labels = arrayOf(stream.quality, stream.name, stream.title, stream.description)
                        val announced = LiveSourcePolicy.streamQuality(*labels)
                        val quality = announced.takeUnless { it == LiveSourcePolicy.Quality.UNKNOWN } ?: match.declaredQuality
                        val generic = if (announced == LiveSourcePolicy.Quality.UNKNOWN) match.genericHd
                            else LiveSourcePolicy.genericHd(*labels) &&
                                (match.declaredQuality != LiveSourcePolicy.Quality.HD || match.genericHd)
                        Triple(stream, quality, generic)
                    }
                } }.awaitAll().flatten() }
                fun eligibleSource(stream: Stream) = LumoraLiveHealth.direct(stream) &&
                    stream.url != failedUrl && stream.url !in session.triedUrls
                fun qualityEligible(quality: LiveSourcePolicy.Quality, generic: Boolean) =
                    LiveSourcePolicy.replacementQuality(identity, requiredQuality, quality, generic) ||
                        LiveSourcePolicy.unlabelledProbe(identity, requiredQuality, quality)
                val eligible = lumoraHealth.available(channel, streams.filter { (stream, quality, generic) ->
                    eligibleSource(stream) && qualityEligible(quality, generic)
                }.map { it.first })
                // Explain why matching catalog entries did or did not yield a usable stream.
                streams.groupBy { it.first.addonName }.forEach { (addonName, candidates) ->
                    val qualityRejected = candidates.count { (stream, quality, generic) ->
                        eligibleSource(stream) && !qualityEligible(quality, generic)
                    }
                    val available = eligible.count { it.addonName == addonName }
                    LumoraLiveDiagnostics.playback(context, "replacement_candidates", addonName, channel,
                        null, null, requiredQuality, count = available)
                    if (qualityRejected > 0) LumoraLiveDiagnostics.playback(context, "replacement_rejected_quality",
                        addonName, channel, null, null, requiredQuality, count = qualityRejected)
                    val unavailable = candidates.size - qualityRejected - available
                    if (unavailable > 0) LumoraLiveDiagnostics.playback(context, "replacement_rejected_unavailable",
                        addonName, channel, null, null, requiredQuality, count = unavailable,
                        reason = "non_direct_paid_tried_or_cooldown")
                }
                val exactAdvertised = streams.filter { (_, quality, _) -> quality == requiredQuality }
                    .map { it.first.url }.toSet()
                val unlabelled = streams.filter { (_, quality, _) -> quality == LiveSourcePolicy.Quality.UNKNOWN }
                    .map { it.first.url }.toSet()
                val ranked = LumoraServerPreferences.ordered(context, profileId, eligible)
                    .sortedWith(compareBy<Stream> { when (it.url) { in exactAdvertised -> 0; in unlabelled -> 2; else -> 1 } }
                        .thenBy { lumoraHealth.failures(lumoraHealth.key(channel, it)) }
                        .thenBy { lumoraHealth.playbackCost(lumoraHealth.key(channel, it)) })
                ranked.firstOrNull()?.let { return it }
            }
            return null
        }
        suspend fun matchingCatalogs(): List<LiveCatalogMatch> {
            // A previously empty or expired discovery is not evidence that other addons are unavailable.
            val matches = session.resolvedIds?.takeIf {
                it.isNotEmpty() && android.os.SystemClock.elapsedRealtime() - session.discoveryAt < 300_000L
            } ?: findLiveCatalogMatches(orderedAddons, identity, requiredQuality).also {
                session.resolvedIds = it
                session.discoveryAt = android.os.SystemClock.elapsedRealtime()
                liveDiagnostic("catalog_matches_found", count = it.size)
            }
            return matches.filter { match -> orderedAddons.any { it.baseUrl == match.addon.baseUrl } }
        }
        val next = withTimeoutOrNull(32_000) {
            // Sustained buffering: prefer another addon's backend instead of repeatedly
            // visiting the same backend. For hard startup errors try the fast direct ID first.
            if (!recoverable) candidate(directMatches)?.let { return@withTimeoutOrNull it }
            val matches = matchingCatalogs()
            candidate(matches.filter { it.addon.displayName != failedProvider })
                ?: (if (recoverable) candidate(directMatches) else null)
                ?: candidate(matches.filter { it.addon.displayName == failedProvider })
        }
        if (currentStreamUrl != failedUrl || isInBackground || userPausedManually || !connectedForFailover()) return@launch
        if (recoverable && _uiState.value.isPlaying && !_uiState.value.isBuffering) {
            session.samples.reset()
            liveDiagnostic("failover_recovered")
            return@launch
        }
        if (next != null) {
            if (!networkConstrained) {
                lumoraHealth.failure(key)
                liveDiagnostic("source_quarantined", durationMs = LiveBufferWindow.cooldownMs(lumoraHealth.failures(key)))
            }
            session.switchCount++
            session.expectedQuality = requiredQuality
            session.triedUrls += failedUrl
            session.triedUrls += next.url.orEmpty()
            session.samples.reset()
            session.startupSeconds = 0
            session.hasSwitchedProvider = session.hasSwitchedProvider || next.addonName != failedProvider
            LumoraLiveDiagnostics.playback(context, "replacement_selected", next.addonName, channel,
                next.name, next.url, requiredQuality, count = session.switchCount)
            switchToSourceStream(next)
            autoSelectedSourceUrl = currentStreamUrl
            com.nuvio.tv.core.diagnostics.LumoraDiagnostics.record(context, "live_failover_switched")
        } else if (recoverable && _exoPlayer?.playerError == null && _uiState.value.error == null) {
            // A temporary drop on the shared connection is not proof the source is dead.
            // Let the active loader recover; periodically reconsider alternatives.
            session.samples.reset()
            session.nextBufferFailoverAt = android.os.SystemClock.elapsedRealtime() + 30_000L
            liveDiagnostic("failover_deferred_no_backup")
        } else {
            lumoraHealth.failure(key)
            liveDiagnostic("source_quarantined", durationMs = LiveBufferWindow.cooldownMs(lumoraHealth.failures(key)))
            liveDiagnostic("failover_exhausted", count = session.switchCount)
            streamCacheKey?.let { streamLinkCacheDataStore.remove(it) }
            _uiState.update { it.copy(error = message, isBuffering = false, showLoadingOverlay = false, showPauseOverlay = false) }
        }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            liveDiagnostic("failover_error", count = session.switchCount)
            if (recoverable && _exoPlayer?.playerError == null && _uiState.value.error == null) {
                session.samples.reset()
                session.nextBufferFailoverAt = android.os.SystemClock.elapsedRealtime() + 30_000L
            } else if (currentStreamUrl == failedUrl && !isInBackground) _uiState.update {
                it.copy(error = message, isBuffering = false, showLoadingOverlay = false, showPauseOverlay = false)
            }
        }
    }
    return true
}
