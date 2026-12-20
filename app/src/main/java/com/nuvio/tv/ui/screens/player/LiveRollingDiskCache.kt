package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import com.nuvio.tv.core.lumora.LiveReservePolicy
import com.nuvio.tv.core.lumora.LiveSourcePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Disk-only circular byte reserve for adaptive media. No playlists, licence requests, or
 * encryption keys are cached. Namespaces include the exact source and request headers,
 * expire in short epochs and are never shared with VOD or another player session.
 */
@OptIn(UnstableApi::class)
internal object LiveRollingDiskCache {
    private const val MB = 1024L * 1024L
    private const val MAX_CACHE_BYTES = 128L * MB
    private const val MIN_FREE_BYTES = 256L * MB
    private const val MAX_WARM_BYTES = 6L * MB
    private const val MAX_PLAYLIST_BYTES = 512 * 1024
    private const val KEY_EPOCH_MS = 180_000L
    private val lock = Any()
    @Volatile private var cache: SimpleCache? = null
    private val readBytes = AtomicLong()
    fun newSession(): String = UUID.randomUUID().toString()
    fun sameEpoch(firstMs: Long, nowMs: Long): Boolean =
        firstMs / KEY_EPOCH_MS == nowMs / KEY_EPOCH_MS
    fun readKilobytes(): Long = readBytes.get() / 1024L
    fun cachedKilobytes(): Long = runCatching { cache?.cacheSpace?.div(1024L) ?: 0L }.getOrDefault(0)

    private fun obtain(context: Context): SimpleCache? = synchronized(lock) {
        if (context.cacheDir.usableSpace < MIN_FREE_BYTES) return@synchronized null
        cache?.let { return@synchronized it }
        var created: SimpleCache? = null
        try {
            created = SimpleCache(File(context.cacheDir, "lumora_live_segments"),
                LeastRecentlyUsedCacheEvictor(MAX_CACHE_BYTES), StandaloneDatabaseProvider(context.applicationContext))
            created.checkInitialization()
            cache = created
            created
        } catch (_: Exception) {
            runCatching { created?.release() }
            null
        }
    }

    fun factory(context: Context, session: String, root: String, headers: Map<String, String>,
                upstream: DataSource.Factory): DataSource.Factory {
        // Initialise only on the loading thread, not while building the player's MediaSource.
        val namespace = LiveSourcePolicy.hash(session + "|" + root + "|" +
            headers.entries.sortedBy { it.key.lowercase() }.joinToString("|") { "${it.key.lowercase()}:${it.value}" })
        return DataSource.Factory {
            val store = obtain(context)
            if (store == null) upstream.createDataSource()
            else {
                val cached = CacheDataSource.Factory().setCache(store)
                    .setUpstreamDataSourceFactory(upstream)
                    .setCacheKeyFactory { spec ->
                        LiveSourcePolicy.hash(namespace + "|" +
                            (android.os.SystemClock.elapsedRealtime() / KEY_EPOCH_MS) + "|" +
                            spec.uri.toString() + "|" +
                            spec.httpRequestHeaders.entries.sortedBy { it.key }.joinToString("|"))
                    }
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                    .setEventListener(object : CacheDataSource.EventListener {
                        override fun onCachedBytesRead(cacheSizeBytes: Long, cachedBytesRead: Long) {
                            readBytes.addAndGet(cachedBytesRead)
                        }
                        override fun onCacheIgnored(reason: Int) = Unit
                    })
                MediaOnlySource(upstream, cached)
            }
        }
    }

    // HLS may also contain data: initialization segments synthesized by the existing
    // SPS/PPS repair path. Only cache ordinary HTTP media byte requests.
    private class MediaOnlySource(private val direct: DataSource.Factory,
                                  private val cached: DataSource.Factory) : DataSource {
        private val listeners = mutableListOf<TransferListener>()
        private var current: DataSource? = null
        override fun addTransferListener(listener: TransferListener) {
            if (listener !in listeners) listeners += listener
            current?.addTransferListener(listener)
        }
        override fun open(spec: DataSpec): Long {
            val useCache = spec.uri.scheme in setOf("https", "http") && spec.httpMethod == DataSpec.HTTP_METHOD_GET
            val next = (if (useCache) cached else direct).createDataSource()
            current = next
            listeners.forEach(next::addTransferListener)
            return next.open(spec)
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            checkNotNull(current).read(buffer, offset, length)
        override fun getUri(): Uri? = current?.uri
        override fun getResponseHeaders(): Map<String, List<String>> = current?.responseHeaders.orEmpty()
        override fun close() { try { current?.close() } finally { current = null } }
    }

    data class WarmResult(val bytes: Long, val segments: Int, val durationMs: Long)

    /** Read at most two clear HLS segments near the likely starting point into the same
     * cache playback will use. Never download an entire stream or open a second decoder. */
    suspend fun warmHls(context: Context, session: String, root: String, headers: Map<String, String>,
                        requestedOffsetMs: Long, maximumBitrate: Long): WarmResult? = runInterruptible(Dispatchers.IO) {
        if (obtain(context) == null) return@runInterruptible null
        val warmStart = android.os.SystemClock.elapsedRealtime()
        val upstream = PlayerPlaybackNetworking.createDataSourceFactory(context, headers)
        fun playlist(uri: Uri): Pair<Uri, HlsPlaylist>? {
            if (uri.scheme !in setOf("https", "http")) return null
            val ds = upstream.createDataSource()
            return try {
                ds.open(DataSpec.Builder().setUri(uri).build())
                val resolved = ds.uri ?: uri
                val out = ByteArrayOutputStream()
                val block = ByteArray(8192)
                var headerChecked = false
                while (out.size() <= MAX_PLAYLIST_BYTES) {
                    val n = ds.read(block, 0, block.size)
                    if (n == C.RESULT_END_OF_INPUT) break
                    out.write(block, 0, n)
                    // An extensionless URL may be a proxy. Stop immediately if
                    // its response is not an HLS playlist instead of reading video.
                    if (!headerChecked && out.size() >= 16 && !out.toString("UTF-8").trimStart('﻿', ' ', '\r', '\n', '\t').startsWith("#EXTM3U")) return null
                    if (out.size() >= 16) headerChecked = true
                }
                if (out.size() > MAX_PLAYLIST_BYTES) null else
                    resolved to HlsPlaylistParser().parse(resolved, ByteArrayInputStream(out.toByteArray()))
            } finally { runCatching { ds.close() } }
        }
        fun resolve(base: Uri, relative: String): Uri =
            Uri.parse(java.net.URI(base.toString()).resolve(relative).toString())

        var (base, parsed) = playlist(Uri.parse(root)) ?: return@runInterruptible null
        if (parsed is HlsMultivariantPlaylist) {
            val variant = parsed.variants.filter { it.format.bitrate.toLong() in 1L..maximumBitrate }
                .maxByOrNull { it.format.bitrate }
                ?: return@runInterruptible null
            val media = playlist(variant.url) ?: return@runInterruptible null
            base = media.first
            parsed = media.second
        }
        val media = parsed as? HlsMediaPlaylist ?: return@runInterruptible null
        if (media.hasEndTag || media.segments.isEmpty()) return@runInterruptible null
        val offset = LiveReservePolicy.safeOffset(media.durationUs / 1000L, requestedOffsetMs)
        val startUs = (media.durationUs - offset * 1000).coerceAtLeast(0)
        val index = media.segments.indexOfLast { it.relativeStartTimeUs <= startUs }.coerceAtLeast(0)
        val candidates = media.segments.drop(index).take(2)
        val cachedFactory = factory(context, session, root, headers, upstream)
        var bytes = 0L
        var complete = 0
        var duration = 0L
        fun download(segment: HlsMediaPlaylist.Segment): Boolean {
            if (segment.fullSegmentEncryptionKeyUri != null || segment.drmInitData != null ||
                segment.hasGapTag || segment.byteRangeLength > MAX_WARM_BYTES - bytes) return false
            val uri = resolve(base, segment.url)
            if (uri.scheme !in setOf("http", "https")) return false
            val ds = cachedFactory.createDataSource()
            val spec = DataSpec.Builder().setUri(uri).setPosition(segment.byteRangeOffset)
                .setLength(segment.byteRangeLength).build()
            return try {
                val length = ds.open(spec)
                if (length > MAX_WARM_BYTES - bytes) return false
                val block = ByteArray(32 * 1024)
                var remaining = MAX_WARM_BYTES - bytes
                while (remaining > 0) {
                    val n = ds.read(block, 0, minOf(block.size.toLong(), remaining).toInt())
                    if (n == C.RESULT_END_OF_INPUT) return true
                    bytes += n
                    remaining -= n
                }
                false
            } finally { runCatching { ds.close() } }
        }
        for (seg in candidates) {
            // Encrypted/DRM backup streams are not pre-downloaded. They continue
            // through their ordinary authorized playback path on actual failover.
            if (seg.drmInitData != null || seg.fullSegmentEncryptionKeyUri != null) break
            val init = seg.initializationSegment
            if (init != null && !download(init)) break
            if (!download(seg)) break
            complete++
            duration += seg.durationUs / 1000
        }
        if (complete > 0 && sameEpoch(warmStart, android.os.SystemClock.elapsedRealtime()))
            WarmResult(bytes, complete, duration) else null
    }
}
