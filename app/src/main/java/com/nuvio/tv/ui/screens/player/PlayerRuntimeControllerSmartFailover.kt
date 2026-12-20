package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.nuvio.tv.core.lumora.LiveBufferWindow
import com.nuvio.tv.core.lumora.LiveReservePolicy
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
import kotlinx.coroutines.yield

internal fun PlayerRuntimeController.isLumoraLiveChannel(): Boolean {
    if (contentType.equals("channel", true)) return true
    if (!contentType.equals("tv", true)) return false
    val session = lumoraLiveSession
    if (_uiState.value.isLive || LiveSourcePolicy.knownStation(contentType, currentAddonName, channelTitle(),
            currentSeason != null || currentEpisode != null)) session.confirmedLive = true
    if (!session.checkedKnownLive) {
        session.checkedKnownLive = true
        val id = contentId
        if (id != null && com.nuvio.tv.data.local.LumoraFavouriteRoutes(context, profileId)
                .confirmed(id, contentType ?: "tv", channelTitle())) session.confirmedLive = true
    }
    return session.confirmedLive
}

private fun PlayerRuntimeController.channelTitle() = contentName?.takeIf { it.isNotBlank() } ?: title
private fun PlayerRuntimeController.connectedForFailover(): Boolean = runCatching {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val caps = manager.getNetworkCapabilities(manager.activeNetwork)
    caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
}.getOrDefault(false)

internal class LumoraLiveSession {
    var auditJob: Job? = null
    var recheckAddon: Addon? = null
    var confirmedLive = false
    var checkedKnownLive = false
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
    var networkRecoveryAttempts = 0
    var prewarmJob: Job? = null
    var diskWarmJob: Job? = null
    var diskWarmAt = 0L
    var diskWarmReadyAt = 0L
    var warmGateLogged = false
    var rescueUsed = false
    var lastProven: LiveReplacement? = null
    val failedWarmUntil = mutableMapOf<String, Long>()
    var activeDiskWarmAt = 0L
    var diskWarmMatch: LiveReplacement? = null
    var lastReserveMs = -1L
    var fallingReserveSamples = 0
    var hadUsableReserve = false
    val prefetched = mutableMapOf<Triple<String, String, String>, Pair<Long, List<Stream>>>()
    var activeMatch: LiveCatalogMatch? = null
    var activeMatchUrl: String? = null
    var reconnectAttempts = 0
    val triedServerLabels = mutableSetOf<String>()
    var lastPosition = -1L
    var stalledSeconds = 0
    var switchCount = 0
    var nextBufferFailoverAt = 0L
    var bandwidthBps = 0L
    var bandwidthAtMs = 0L
    var quality = LiveSourcePolicy.Quality.UNKNOWN
    val triedUrls = mutableSetOf<String>()
    var resolvedIds: List<LiveCatalogMatch>? = null
}

internal data class LiveReplacement(val stream: Stream, val quality: LiveSourcePolicy.Quality,
    val genericHd: Boolean, val match: LiveCatalogMatch)

internal data class LiveCatalogMatch(
    val addon: Addon, val type: String, val id: String,
    val declaredQuality: LiveSourcePolicy.Quality, val genericHd: Boolean = false
)

private fun CatalogDescriptor.liveCatalog() = type == ContentType.TV || type == ContentType.CHANNEL

/** The search is metadata-only; no parallel players or video probes are opened. */
private suspend fun PlayerRuntimeController.findLiveCatalogMatches(
    addons: List<Addon>, identity: LiveSourcePolicy.Identity, actualQuality: LiveSourcePolicy.Quality
): List<LiveCatalogMatch> = coroutineScope {
    val allJobs = addons.flatMap { addon -> addon.catalogs.filter { it.liveCatalog() }.map { addon to it } }
    val stationJobs = allJobs.filter { (_, catalog) -> LiveSourcePolicy.stationCatalog(catalog.name) }
    val jobs = (stationJobs.ifEmpty { allJobs })
        // Channel listings are more likely to contain a stable station than event/highlight lists.
        .sortedBy { (_, catalog) -> when {
            LiveSourcePolicy.stationCatalog(catalog.name) -> 0
            catalog.name.contains("highlights", true) || catalog.name.contains("upcoming", true) -> 2
            else -> 1
        } }.take(64)
    val result = mutableListOf<LiveCatalogMatch>()
    // The active station ID is already authoritative for its provider. It can
    // yield same-provider alternatives even if cross-addon search is slow.
    val activeMatch = lumoraLiveSession.activeMatch
    if (activeMatch != null) {
        if (addons.any { it.baseUrl == activeMatch.addon.baseUrl }) result += activeMatch
    } else (currentVideoId ?: contentId)?.let { id ->
        addons.filter { it.displayName == currentAddonName }.singleOrNull()?.let { addon ->
            result += LiveCatalogMatch(addon, contentType ?: "channel", id, identity.quality)
        }
    }
    contentId?.let { id ->
        val routes = com.nuvio.tv.data.local.LumoraFavouriteRoutes(context, profileId)
        val backup = routes.backup(id, contentType ?: "tv", channelTitle(), addons)
            ?: routes.route(id, contentType ?: "tv", channelTitle(), addons)
        if (backup != null) addons.firstOrNull { it.baseUrl == backup.addonBaseUrl }?.let { addon ->
            result += LiveCatalogMatch(addon, backup.type, backup.id, identity.quality)
        }
    }
    addons.forEach { addon ->
        com.nuvio.tv.core.lumora.LiveStationIndex.matches(addon.baseUrl, identity, actualQuality).forEach { item ->
            result += LiveCatalogMatch(addon, item.type, item.id, item.identity.quality, item.genericHd)
        }
    }
    if (result.any { it.addon.displayName != currentAddonName }) {
        return@coroutineScope result.distinctBy { Triple(it.addon.baseUrl, it.type, it.id) }
    }
    // Metadata only. Preserve completed batches if slow catalogs hit the overall budget.
    withTimeoutOrNull(24_000L) {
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
                        val row = withTimeoutOrNull(6500) {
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
internal fun PlayerRuntimeController.liveDiagnostic(event: String, durationMs: Long? = null, count: Int? = null, reason: String? = null) {
    LumoraLiveDiagnostics.playback(
        context, event, currentAddonName, channelTitle(), _uiState.value.currentStreamName, currentStreamUrl,
        LiveSourcePolicy.heightQuality(currentVideoHeight).takeUnless { it == LiveSourcePolicy.Quality.UNKNOWN }
            ?: lumoraLiveSession.quality, durationMs, count, reason,
        bandwidthBps = lumoraLiveSession.bandwidthBps.takeIf {
            it > 0 && android.os.SystemClock.elapsedRealtime() - lumoraLiveSession.bandwidthAtMs < 15_000L
        },
        videoBitrateBps = _exoPlayer?.videoFormat?.bitrate?.takeIf { it > 0 } ?: currentVideoBitrate?.takeIf { it > 0 },
        bufferedMs = _exoPlayer?.totalBufferedDuration?.takeIf { it in 0L..180_000L }
    )
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun PlayerRuntimeController.liveNetworkConstrained(): Boolean {
    val session = lumoraLiveSession
    val video = _exoPlayer?.videoFormat?.bitrate?.takeIf { it > 0 } ?: currentVideoBitrate ?: return false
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

private fun LiveCatalogMatch.lookupKey() = Triple(addon.baseUrl, type, id)

private suspend fun PlayerRuntimeController.liveStreams(match: LiveCatalogMatch, freshOnly: Boolean = false): List<Stream> {
    val session = lumoraLiveSession
    val key = match.lookupKey()
    val now = android.os.SystemClock.elapsedRealtime()
    if (!freshOnly) session.prefetched[key]?.takeIf { now - it.first < 60_000L }?.let { return it.second }
    val response = withTimeoutOrNull(15_000L) { streamRepository.getStreamsFromAddon(match.addon, match.type, match.id) }
    val found = (response as? NetworkResult.Success)?.data.orEmpty()
    if (found.isNotEmpty()) session.prefetched[key] = android.os.SystemClock.elapsedRealtime() to found
    // A temporary addon lookup timeout must not erase recently resolved URLs.
    return found.ifEmpty { if (freshOnly) emptyList() else session.prefetched[key]
        ?.takeIf { now - it.first < 180_000L }?.second.orEmpty() }
}

/** Resolve metadata only, never start a second video decoder or fetch video segments. */
private fun PlayerRuntimeController.prewarmLiveAlternatives() {
    val session = lumoraLiveSession
    if (session.prewarmJob?.isActive == true) return
    val matches = session.resolvedIds.orEmpty().sortedBy { it.addon.displayName == currentAddonName }.take(4)
    if (matches.isEmpty()) return
    if (matches.all { match -> session.prefetched[match.lookupKey()]?.let {
        android.os.SystemClock.elapsedRealtime() - it.first < 60_000L
    } == true }) return
    session.prewarmJob = scope.launch {
        coroutineScope { matches.map { match -> async { liveStreams(match) } }.awaitAll() }
    }
}

/** Download a small standby reserve only when the active decoder already has a
 * useful buffer and measured throughput has enough headroom. No parallel player. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun PlayerRuntimeController.warmLiveBackupIfSafe(reserveMs: Long, now: Long) {
    val session = lumoraLiveSession
    if (session.diskWarmJob?.isActive == true || sourceFallbackJob?.isActive == true ||
        reserveMs < 12_000L || !hasRenderedFirstFrame || now - session.diskWarmAt < 45_000L) return
    val measured = _exoPlayer?.videoFormat?.bitrate?.takeIf { it > 0 } ?: currentVideoBitrate?.takeIf { it > 0 }
    val video = LiveReservePolicy.bandwidthBudget(measured, _exoPlayer?.videoFormat?.height?.takeIf { it > 0 } ?: currentVideoHeight)
        ?: return
    val bandwidth = session.bandwidthBps
    if (!LiveReservePolicy.canWarmStandby(reserveMs, bandwidth, video, now - session.bandwidthAtMs)) {
        if (!session.warmGateLogged) {
            session.warmGateLogged = true
            liveDiagnostic("live_disk_warm_deferred", count = video, reason = if (measured == null) "estimated_bitrate_budget" else "measured_bitrate_budget")
        }
        return
    }
    if (measured == null && !session.warmGateLogged) liveDiagnostic("live_disk_bitrate_estimated", count = video)
    session.warmGateLogged = true
    val channel = channelTitle()
    val identity = LiveSourcePolicy.identity(channel)
    val required = identity.quality
    val active = currentStreamUrl
    session.failedWarmUntil.entries.removeAll { it.value <= now }
    val choices = session.resolvedIds.orEmpty().flatMap { match ->
        if (!LiveSourcePolicy.sameChannelForPlayback(identity, LiveSourcePolicy.Identity(identity.name, match.declaredQuality), required))
            return@flatMap emptyList()
        val streams = session.prefetched[match.lookupKey()]?.takeIf { now - it.first < 60_000L }?.second.orEmpty()
        streams.mapNotNull { stream ->
            val q = LiveSourcePolicy.primaryStreamQuality(stream.name, stream.quality, stream.title, stream.description)
                .takeUnless { it == LiveSourcePolicy.Quality.UNKNOWN } ?: match.declaredQuality
            val generic = LiveSourcePolicy.genericHd(stream.name, stream.quality)
            if (stream.url == active || stream.url in session.triedUrls || !LumoraLiveHealth.direct(stream) ||
                !stream.behaviorHints?.clearKeys.isNullOrBlank() ||
                !LiveSourcePolicy.replacementQuality(identity, required, q, generic) ||
                (session.failedWarmUntil[stream.url.orEmpty()] ?: 0L) > now ||
                PlayerMediaSourceFactory.inferMimeType(stream.url.orEmpty(), stream.behaviorHints?.filename,
                    stream.behaviorHints?.proxyHeaders?.response, stream.declaredType)?.let {
                        it != androidx.media3.common.MimeTypes.APPLICATION_M3U8
                    } == true)
                null else LiveReplacement(stream, q, generic, match)
        }
    }
    val allowed = lumoraHealth.available(channel, choices.map { it.stream })
    val chosen = choices.filter { it.stream in allowed }
        .minWithOrNull(compareBy<LiveReplacement> { !lumoraHealth.recentlyGood(lumoraHealth.key(channel, it.stream)) }
            .thenBy { lumoraHealth.failures(lumoraHealth.key(channel, it.stream)) }
            .thenBy { lumoraHealth.playbackCost(lumoraHealth.key(channel, it.stream)) }
            .thenBy { it.match.addon.displayName == currentAddonName })
    if (chosen == null) {
        // With only one source, use spare bandwidth for the next active segments
        // beyond the queued decoder samples rather than opening another player.
        val offset = _exoPlayer?.currentLiveOffset ?: return
        val ahead = offset - reserveMs
        if (currentStreamMimeType == androidx.media3.common.MimeTypes.APPLICATION_M3U8 &&
            currentClearKeys == null && ahead in 8_000L..120_000L &&
            now - session.activeDiskWarmAt >= 30_000L && !PlayerMediaSourceFactory.isLoopbackUrl(active)) {
            session.activeDiskWarmAt = now
            session.diskWarmAt = now
            val headers = currentHeaders
            session.diskWarmJob = scope.launch {
                try {
                    val result = withTimeoutOrNull(7_000L) {
                        mediaSourceFactory.warmCurrentLiveHls(active, headers, ahead, video.toLong())
                    }
                    if (result != null && active == currentStreamUrl) liveDiagnostic("live_disk_read_ahead",
                        durationMs = result.durationMs, count = (result.bytes / 1024L).toInt())
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { liveDiagnostic("live_disk_read_ahead_unavailable") }
            }
        }
        return
    }
    session.diskWarmAt = now
    liveDiagnostic("live_disk_backup_attempt")
    session.diskWarmJob = scope.launch {
        try {
            val result = withTimeoutOrNull(7_000L) {
                mediaSourceFactory.warmLiveHls(chosen.stream, (bandwidth / 3L).coerceAtMost(4_000_000L))
            }
            if (result != null && currentStreamUrl == active && !userPausedManually && !isInBackground) {
                session.diskWarmReadyAt = android.os.SystemClock.elapsedRealtime()
                session.diskWarmMatch = chosen
                LumoraLiveDiagnostics.playback(context, "live_disk_backup_ready", chosen.match.addon.displayName,
                    channel, chosen.stream.name, chosen.stream.url, chosen.quality, result.durationMs,
                    count = (result.bytes / 1024).toInt(), reason = "compressed_kib")
            } else if (result == null) {
                session.failedWarmUntil[chosen.stream.url.orEmpty()] = android.os.SystemClock.elapsedRealtime() + 90_000L
                // Try a different matching source sooner, rather than repeatedly warming one dead URL.
                session.diskWarmAt = android.os.SystemClock.elapsedRealtime() - 35_000L
                liveDiagnostic("live_disk_backup_unavailable", reason = "no_complete_clear_segment")
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            session.failedWarmUntil[chosen.stream.url.orEmpty()] = android.os.SystemClock.elapsedRealtime() + 90_000L
            session.diskWarmAt = android.os.SystemClock.elapsedRealtime() - 35_000L
            liveDiagnostic("live_disk_backup_unavailable")
        }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun PlayerRuntimeController.startLumoraHealthMonitor() {
    lumoraHealthMonitorJob = scope.launch {
        while (true) {
            delay(1000)
            val session = lumoraLiveSession
            val now = android.os.SystemClock.elapsedRealtime()
            if (!isLumoraLiveChannel() || isInBackground || userPausedManually || party.state.value.party != null) {
                session.diskWarmJob?.cancel()
                session.samples.reset()
                session.healthySeconds = 0
                session.startupSeconds = 0
                session.bufferStartMs = 0
                session.lastReserveMs = -1L
                session.fallingReserveSamples = 0
                continue
            }
            if (!connectedForFailover()) {
                session.diskWarmJob?.cancel()
                if (!session.networkOffline) liveDiagnostic("network_unvalidated")
                session.networkOffline = true
                session.samples.reset()
                session.healthySeconds = 0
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
                session.lastPosition = -1L
                session.stalledSeconds = 0
                session.lastReserveMs = -1L
                session.fallingReserveSamples = 0
                session.hadUsableReserve = false
                session.diskWarmJob?.cancel()
                session.diskWarmMatch = null
                session.diskWarmReadyAt = 0L
                session.diskWarmAt = 0L
                session.warmGateLogged = false
                session.activeDiskWarmAt = 0L
                liveDiagnostic("source_selected")
            }
            if (sourceFallbackJob?.isActive == true || state.error != null || currentStreamUrl.isBlank()) continue
            // Start discovering alternate channel IDs during startup, even before a first frame.
            if (session.discoveryJob?.isActive != true &&
                (session.resolvedIds == null || now - session.discoveryAt > 300_000L)) {
                session.discoveryAt = now
                session.resolvedIds = emptyList()
                session.discoveryJob = scope.launch {
                    try {
                        val addons = withTimeoutOrNull(2000) { addonRepository.getInstalledAddons().first() }
                            .orEmpty().filter { it.enabled }
                        val ordered = lumoraProviderPreferences.prioritize(addons, profileId)
                            .sortedBy { if (it.displayName == currentAddonName) 1 else 0 }
                        val identity = LiveSourcePolicy.identity(channelTitle())
                        val quality = identity.quality
                        session.resolvedIds = findLiveCatalogMatches(ordered, identity, quality)
                        session.discoveryAt = android.os.SystemClock.elapsedRealtime()
                        liveDiagnostic("catalog_matches_found", count = session.resolvedIds.orEmpty().size)
                        prewarmLiveAlternatives()
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { liveDiagnostic("catalog_discovery_error") }
                }
            }
            val exo = _exoPlayer
            if (exo != null && hasRenderedFirstFrame) {
                val reserve = exo.totalBufferedDuration.takeIf { it in 0L..180_000L }
                if (reserve != null) {
                    if (reserve < 8_000L || !state.isPlaying || state.isBuffering) session.diskWarmJob?.cancel()
                    if (reserve >= 12_000L) session.hadUsableReserve = true
                    session.fallingReserveSamples = if (session.lastReserveMs >= 0L &&
                        reserve + 500L < session.lastReserveMs) session.fallingReserveSamples + 1 else 0
                    session.lastReserveMs = reserve
                    if (state.isPlaying && !state.isBuffering) {
                        if (now - session.diskWarmAt >= 45_000L) prewarmLiveAlternatives()
                        warmLiveBackupIfSafe(reserve, now)
                        // Prepare the handoff before the active video reaches zero, only
                        // when a real standby reserve was recently fetched.
                        if (session.diskWarmMatch != null &&
                            LiveRollingDiskCache.sameEpoch(session.diskWarmReadyAt, now) &&
                            LiveReservePolicy.shouldPreempt(reserve, session.fallingReserveSamples,
                                session.hadUsableReserve, now - session.diskWarmReadyAt, liveNetworkConstrained()) &&
                            now >= session.nextBufferFailoverAt) {
                            liveDiagnostic("live_reserve_depleting", durationMs = reserve)
                            tryLumoraLiveFailover("Live reserve depleted", recoverable = true, impending = true)
                            continue
                        }
                    }
                }
            }
            if (exo != null && exo.playbackState == androidx.media3.common.Player.STATE_ENDED) {
                liveDiagnostic("live_unexpected_end")
                if (!tryLumoraLiveEndRecovery()) tryLumoraLiveFailover("Live source ended unexpectedly")
                continue
            }
            // A READY player with play intent but no timeline progress is a stall, not a manual pause.
            if (exo != null && exo.playWhenReady && exo.playbackSuppressionReason == 0 &&
                hasRenderedFirstFrame && exo.playbackState == androidx.media3.common.Player.STATE_READY) {
                val position = exo.currentPosition
                session.stalledSeconds = if (session.lastPosition >= 0L && position <= session.lastPosition + 50L)
                    session.stalledSeconds + 1 else 0
                session.lastPosition = position
                if (session.stalledSeconds >= 6) {
                    liveDiagnostic("live_clock_stalled", durationMs = session.stalledSeconds * 1000L)
                    tryLumoraLiveFailover("Live playback stopped advancing")
                    continue
                }
            } else { session.lastPosition = -1L; session.stalledSeconds = 0 }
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
                    com.nuvio.tv.data.local.LumoraFavouriteRoutes(context, profileId).markAvailable(channelTitle())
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
                        prewarmLiveAlternatives()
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
                    if (session.healthySeconds == 3) {
                        lumoraHealth.observed(activeLumoraHealthKey())
                        val id = contentId
                        val type = contentType
                        if (id != null && type != null) com.nuvio.tv.data.local.LumoraFavouriteRoutes(context, profileId)
                            .markLive(id, type, channelTitle())
                    }
                    if (session.healthySeconds == 3 && session.expectedQuality == LiveSourcePolicy.Quality.UNKNOWN) {
                        val id = contentId
                        val type = contentType
                        val match = session.activeMatch
                        if (id != null && type != null && match != null && currentAddonName == match.addon.displayName &&
                            session.activeMatchUrl == currentStreamUrl) {
                            com.nuvio.tv.data.local.LumoraFavouriteRoutes(context, profileId).remember(
                                id, type, channelTitle(), match.id, match.type, match.addon, session.quality)
                            liveDiagnostic("favourite_route_verified")
                        }
                    }
                    if (session.healthySeconds >= 15 && session.auditJob?.isActive != true &&
                        session.recheckAddon != null && exo != null && exo.totalBufferedDuration >= 8_000L) {
                        val failed = session.recheckAddon
                        session.recheckAddon = null
                        session.auditJob = scope.launch {
                            try {
                                val installed = withTimeoutOrNull(2000) { addonRepository.getInstalledAddons().first() }.orEmpty()
                                val entries = withTimeoutOrNull(2000) { savedLibraryRepository.libraryItems.first() }.orEmpty()
                                    .filter { it.addonBaseUrl == failed?.baseUrl &&
                                        LiveSourcePolicy.knownStation(it.type, failed?.displayName, it.name, false) }
                                favouriteAudit.refresh(profileId, entries, installed) {
                                    !isInBackground && !isReleasingPlayer && !userPausedManually &&
                                        _uiState.value.isPlaying && !_uiState.value.isBuffering &&
                                        (_exoPlayer?.totalBufferedDuration ?: 0L) >= 8_000L
                                }
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { liveDiagnostic("favourite_audit_error") }
                        }
                    }
                    if (session.healthySeconds > 0 && session.healthySeconds % 60 == 0) {
                        lumoraHealth.healthy(activeLumoraHealthKey())
                        val matching = session.resolvedIds.orEmpty().filter { it.addon.displayName == currentAddonName }
                        for (match in matching) {
                            val stream = session.prefetched[match.lookupKey()]?.second?.firstOrNull {
                                it.url == currentStreamUrl
                            } ?: continue
                            session.lastProven = LiveReplacement(stream, session.quality,
                                LiveSourcePolicy.genericHd(stream.name, stream.quality), match)
                            break
                        }
                        lumoraHealth.measurement(activeLumoraHealthKey(), bufferMs = 0)
                        if (session.healthySeconds == 60 || session.healthySeconds % 300 == 0) {
                            liveDiagnostic("stable_playback", durationMs = session.healthySeconds * 1000L)
                            liveDiagnostic("live_disk_cache_kib", count = LiveRollingDiskCache.cachedKilobytes().toInt())
                            liveDiagnostic("live_disk_read_kib", count = LiveRollingDiskCache.readKilobytes().coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                        }
                        session.switchCount = 0
                        session.networkRecoveryAttempts = 0
                        session.reconnectAttempts = 0
                        session.rescueUsed = false
                        session.triedServerLabels.clear()
                        session.triedUrls.clear()
                        session.nextBufferFailoverAt = 0L
                    }
                } else session.samples.reset()
            } else if (state.isBuffering && ++session.startupSeconds >= 15) {
                tryLumoraLiveFailover("Live stream failed to start")
            }
        }
    }
}

private fun PlayerRuntimeController.activeLumoraHealthKey() =
    lumoraHealth.key(channelTitle(), currentAddonName, _uiState.value.currentStreamName, currentStreamUrl)

internal fun PlayerRuntimeController.tryLumoraLiveEndRecovery(): Boolean {
    if (!isLumoraLiveChannel() || isInBackground || isReleasingPlayer || userPausedManually ||
        party.state.value.party != null || !hasRenderedFirstFrame || !connectedForFailover()) return false
    if (sourceFallbackJob?.isActive == true) return true
    val session = lumoraLiveSession
    if (session.reconnectAttempts >= 1 || currentStreamUrl.isBlank()) return false
    session.reconnectAttempts++
    val url = currentStreamUrl
    liveDiagnostic("live_end_reconnect", count = session.reconnectAttempts)
    sourceFallbackJob = scope.launch {
        showRecoveryOverlay()
        // Give an already-playing station a fresh playlist rather than treating
        // an expired live manifest as a permanent channel failure.
        yield()
        if (currentStreamUrl != url || userPausedManually || isInBackground) return@launch
        clearPendingInitialResumePosition()
        sourceFallbackJob = null
        releasePlayer(flushPlaybackState = false)
        reinitializeCurrentStream()
    }
    return true
}

internal fun PlayerRuntimeController.tryLumoraLiveFailover(message: String, recoverable: Boolean = false, impending: Boolean = false): Boolean {
    if (!isLumoraLiveChannel() || isInBackground || isReleasingPlayer || userPausedManually || party.state.value.party != null) return false
    if (sourceFallbackJob?.isActive == true) return true
    if (currentStreamUrl.isBlank()) return false
    val session = lumoraLiveSession
    val failedUrl = currentStreamUrl
    session.auditJob?.cancel()
    session.diskWarmJob?.cancel()
    if (!connectedForFailover()) {
        if (recoverable) return false
        sourceFallbackJob = scope.launch {
            showRecoveryOverlay()
            liveDiagnostic("live_waiting_for_network")
            val restored = withTimeoutOrNull(90_000L) {
                while (!connectedForFailover()) {
                    if (isInBackground || userPausedManually || currentStreamUrl != failedUrl) return@withTimeoutOrNull false
                    delay(1_000L)
                }
                true
            } == true
            if (currentStreamUrl != failedUrl || isInBackground || userPausedManually) return@launch
            sourceFallbackJob = null
            if (restored && session.networkRecoveryAttempts < 2) {
                session.networkRecoveryAttempts++
                liveDiagnostic("live_network_retry", count = session.networkRecoveryAttempts)
                clearPendingInitialResumePosition()
                releasePlayer(flushPlaybackState = false)
                reinitializeCurrentStream()
            } else if (restored && tryLumoraLiveFailover(message)) return@launch
            else _uiState.update { it.copy(error = "Live stream unavailable. Check your connection and retry.",
                isBuffering = false, showLoadingOverlay = false, showPauseOverlay = false) }
        }
        return true
    }
    val channel = channelTitle()
    val identity = LiveSourcePolicy.identity(channel)
    if (identity.name.isBlank() || session.switchCount >= 8) {
        liveDiagnostic("failover_limit_reached", count = session.switchCount)
        return false
    }
    val failedProvider = currentAddonName
    val requiredQuality = identity.quality
    session.quality = requiredQuality
    val networkConstrained = recoverable && liveNetworkConstrained()
    val key = activeLumoraHealthKey()
    if (!networkConstrained) {
        val id = contentId; val type = contentType
        if (id != null && type != null) com.nuvio.tv.data.local.LumoraFavouriteRoutes(context, profileId).forget(id, type, channel)
    }
    if (!recoverable && !networkConstrained) {
        val cooldown = lumoraHealth.failure(key)
        liveDiagnostic("source_quarantined", durationMs = cooldown)
    }
    session.triedServerLabels += "${failedProvider.orEmpty()}|${_uiState.value.currentStreamName.orEmpty()}"
    if (recoverable && lumoraHealth.recentlyGood(key)) {
        for (match in session.resolvedIds.orEmpty().filter { it.addon.displayName == failedProvider }) {
            val stream = session.prefetched[match.lookupKey()]?.second?.firstOrNull { it.url == failedUrl } ?: continue
            session.lastProven = LiveReplacement(stream, LiveSourcePolicy.heightQuality(currentVideoHeight),
                LiveSourcePolicy.genericHd(stream.name, stream.quality), match)
            break
        }
    }
    session.prefetched.entries.toList().forEach { (lookup, cached) ->
        session.prefetched[lookup] = cached.first to cached.second.filterNot { it.url == failedUrl }
    }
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
        if (!recoverable) {
            showRecoveryOverlay()
            streamCacheKey?.let { streamLinkCacheDataStore.remove(it) }
        }
        // Reuse in-flight discovery; cancelling it discarded slow but valid results.
        if (session.resolvedIds.isNullOrEmpty() && session.diskWarmMatch == null) session.discoveryJob?.let { job ->
            withTimeoutOrNull(24_000L) { job.join() }
        }
        session.prewarmJob?.let { job -> withTimeoutOrNull(1500L) { job.join() } }
        try {
        val addons = withTimeoutOrNull(2000) { addonRepository.getInstalledAddons().first() }
            .orEmpty().filter { it.enabled }
        val orderedAddons = lumoraProviderPreferences.prioritize(addons, profileId)
        val sameProvider = orderedAddons.filter { it.displayName == failedProvider }
        val directId = currentVideoId ?: contentId
        val directMatches = listOfNotNull(session.activeMatch?.takeIf { match ->
            orderedAddons.any { it.baseUrl == match.addon.baseUrl }
        }) + if (directId != null && sameProvider.size == 1 &&
            !session.hasSwitchedProvider && session.activeMatch == null) sameProvider.map { LiveCatalogMatch(it, contentType ?: "channel", directId, identity.quality) } else emptyList()
        suspend fun candidate(matches: List<LiveCatalogMatch>, rescue: Boolean = false): LiveReplacement? {
            val warmed = matches.filter { match ->
                session.prefetched[match.lookupKey()]?.let {
                    android.os.SystemClock.elapsedRealtime() - it.first < 60_000L
                } == true
            }
            for (batch in warmed.chunked(4) + matches.filterNot { it in warmed }.chunked(4)) {
                val streams = coroutineScope { batch.map { match -> async {
                    val found = liveStreams(match)
                    if (found.isEmpty()) LumoraLiveDiagnostics.playback(context, "replacement_candidates",
                        match.addon.displayName, channel, null, null, requiredQuality, count = 0,
                        reason = "empty_or_lookup_failed")
                    found.map { stream ->
                        val labels = arrayOf(stream.quality, stream.name, stream.title, stream.description)
                        val announced = LiveSourcePolicy.primaryStreamQuality(stream.name, stream.quality, stream.title, stream.description)
                        val quality = announced.takeUnless { it == LiveSourcePolicy.Quality.UNKNOWN } ?: match.declaredQuality
                        val generic = if (announced == LiveSourcePolicy.Quality.UNKNOWN) match.genericHd
                            else LiveSourcePolicy.genericHd(*labels) &&
                                (match.declaredQuality != LiveSourcePolicy.Quality.HD || match.genericHd)
                        LiveReplacement(stream, quality, generic, match)
                    }
                } }.awaitAll().flatten() }
                fun eligibleSource(stream: Stream) = LumoraLiveHealth.direct(stream) &&
                    stream.url != failedUrl && (stream.url !in session.triedUrls || rescue)
                fun qualityEligible(quality: LiveSourcePolicy.Quality, generic: Boolean) =
                    LiveSourcePolicy.replacementQuality(identity, requiredQuality, quality, generic) ||
                        LiveSourcePolicy.unlabelledProbe(identity, requiredQuality, quality)
                val viable = streams.filter { (stream, quality, generic) ->
                    eligibleSource(stream) && qualityEligible(quality, generic)
                }.map { it.stream }
                val eligible = if (rescue) viable.filter { lumoraHealth.canRescue(lumoraHealth.key(channel, it)) }
                    else lumoraHealth.available(channel, viable)
                // Explain why matching catalog entries did or did not yield a usable stream.
                streams.groupBy { it.stream.addonName }.forEach { (addonName, candidates) ->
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
                    .map { it.stream.url }.toSet()
                val unlabelled = streams.filter { (_, quality, _) -> quality == LiveSourcePolicy.Quality.UNKNOWN }
                    .map { it.stream.url }.toSet()
                val ranked = LumoraServerPreferences.ordered(context, profileId, eligible)
                    .sortedWith(compareBy<Stream> { if ("${it.addonName.orEmpty()}|${it.name.orEmpty()}" in session.triedServerLabels) 1 else 0 }
                        .thenBy { if (lumoraHealth.recentlyGood(lumoraHealth.key(channel, it))) 0 else 1 }
                        .thenBy { lumoraHealth.failures(lumoraHealth.key(channel, it)) }
                        .thenBy { lumoraHealth.playbackCost(lumoraHealth.key(channel, it)) }
                        .thenBy { when (it.url) { in exactAdvertised -> 0; in unlabelled -> 2; else -> 1 } }
                        .thenBy { it.addonName == failedProvider })
                ranked.firstOrNull()?.let { chosen -> return streams.firstOrNull { it.stream == chosen } }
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
            return matches.filter { match -> orderedAddons.any { it.baseUrl == match.addon.baseUrl } &&
                LiveSourcePolicy.sameChannelForPlayback(identity,
                    LiveSourcePolicy.Identity(identity.name, match.declaredQuality), requiredQuality) }
        }
        val standby = session.diskWarmMatch?.takeIf { match ->
            android.os.SystemClock.elapsedRealtime() - session.diskWarmReadyAt < 25_000L &&
                LiveRollingDiskCache.sameEpoch(session.diskWarmReadyAt, android.os.SystemClock.elapsedRealtime()) &&
                orderedAddons.any { it.baseUrl == match.match.addon.baseUrl } &&
                match.stream.url != failedUrl && match.stream.url !in session.triedUrls &&
                lumoraHealth.available(channel, listOf(match.stream)).contains(match.stream) &&
                LiveSourcePolicy.replacementQuality(identity, requiredQuality, match.quality, match.genericHd)
        }
        fun previousGood(): LiveReplacement? = session.lastProven?.takeIf {
            !session.rescueUsed && it.stream.url != failedUrl &&
                orderedAddons.any { a -> a.baseUrl == it.match.addon.baseUrl } &&
                lumoraHealth.canRescue(lumoraHealth.key(channel, it.stream)) &&
                LiveSourcePolicy.replacementQuality(identity, requiredQuality, it.quality, it.genericHd)
        }
        fun useRescue(replacement: LiveReplacement?): LiveReplacement? = replacement?.also {
            session.rescueUsed = true
            liveDiagnostic("live_recently_good_rescue")
        }
        val next = standby ?: withTimeoutOrNull(28_000L) {
            // Evaluate cached candidates together; a known healthy server should
            // beat an untested cross-addon stream. Preserve addon diversity as a tie-break.
            val matches = (directMatches + matchingCatalogs()).distinctBy { it.lookupKey() }
            candidate(matches)
                ?: if (!session.rescueUsed) useRescue(previousGood() ?: candidate(matches, rescue = true))
                    else null
        } ?: useRescue(previousGood())
        if (currentStreamUrl != failedUrl || isInBackground || userPausedManually) return@launch
        if (!connectedForFailover()) {
            sourceFallbackJob = null
            tryLumoraLiveFailover(message)
            return@launch
        }
        if (recoverable && _uiState.value.isPlaying && !_uiState.value.isBuffering && !session.samples.recurrent &&
            (!impending || (_exoPlayer?.totalBufferedDuration ?: 0L) > 6_000L)) {
            session.samples.reset()
            liveDiagnostic("failover_recovered")
            return@launch
        }
        if (next != null) {
            val replacement = next.stream
            if (standby != null) liveDiagnostic("live_disk_backup_handoff", durationMs = _exoPlayer?.totalBufferedDuration)
            if (recoverable && !networkConstrained) {
                val cooldown = lumoraHealth.failure(key, transient = true)
                liveDiagnostic("source_quarantined", durationMs = cooldown, reason = "rebuffer")
            }
            session.switchCount++
            session.expectedQuality = requiredQuality
            session.triedUrls += failedUrl
            session.triedUrls += replacement.url.orEmpty()
            session.activeMatch = next.match
            session.samples.reset()
            session.startupSeconds = 0
            session.hasSwitchedProvider = session.hasSwitchedProvider || replacement.addonName != failedProvider
            if (replacement.addonName != failedProvider) {
                sameProvider.singleOrNull()?.let { addon ->
                    com.nuvio.tv.data.local.LumoraFavouriteRoutes(context, profileId).requestProviderAudit(addon)
                    session.recheckAddon = addon
                }
            }
            LumoraLiveDiagnostics.playback(context, "replacement_selected", replacement.addonName, channel,
                replacement.name, replacement.url, requiredQuality, count = session.switchCount)
            // Do not swallow an immediate error from the replacement while this job is still active.
            yield()
            if (currentStreamUrl != failedUrl || userPausedManually || isInBackground) return@launch
            sourceFallbackJob = null
            switchToSourceStream(replacement)
            session.activeMatchUrl = currentStreamUrl
            autoSelectedSourceUrl = currentStreamUrl
            com.nuvio.tv.core.diagnostics.LumoraDiagnostics.record(context, "live_failover_switched")
        } else if (recoverable && _exoPlayer?.playerError == null && _uiState.value.error == null) {
            // A temporary drop on the shared connection is not proof the source is dead.
            // Let the active loader recover; periodically reconsider alternatives.
            session.samples.reset()
            session.nextBufferFailoverAt = android.os.SystemClock.elapsedRealtime() + 30_000L
            liveDiagnostic("failover_deferred_no_backup")
        } else if (session.reconnectAttempts < 1 && connectedForFailover()) {
            // A finite/expired live playlist sometimes needs a fresh live edge, even
            // when no other matching addon is available. One bounded reconnect.
            session.reconnectAttempts++
            liveDiagnostic("live_reconnect_no_backup", count = session.reconnectAttempts)
            clearPendingInitialResumePosition()
            sourceFallbackJob = null
            releasePlayer(flushPlaybackState = false)
            reinitializeCurrentStream()
        } else {
            if (recoverable && !networkConstrained) lumoraHealth.failure(key, transient = true)
            liveDiagnostic("failover_exhausted", count = session.switchCount)
            if (!networkConstrained && connectedForFailover()) {
                com.nuvio.tv.data.local.LumoraFavouriteRoutes(context, profileId).markUnavailable(channel)
            }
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
