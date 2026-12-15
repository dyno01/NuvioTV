package com.nuvio.tv.core.sync.androidtv

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import androidx.tvprovider.media.tv.Channel
import androidx.tvprovider.media.tv.PreviewProgram
import androidx.tvprovider.media.tv.TvContractCompat
import com.nuvio.tv.MainActivity
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.LibraryEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest

/** Explicit opt-in snapshots independent of Continue Watching. */
object SavedLauncherRows {
    const val EXTRA_KEY = "lumoraSavedKey"
    const val EXTRA_PROFILE = "lumoraSavedProfile"
    const val VOICE_ACTION = "android.media.action.MEDIA_PLAY_FROM_SEARCH"
    private const val MAX_ITEMS = 80
    private val lock = Mutex()
    private fun rowKey(context: Context, channels: Boolean) =
        "lumora.saved." + context.packageName + if (channels) ".channels.v1" else ".library.v1"

    fun isSupported(context: Context): Boolean = Build.VERSION.SDK_INT >= 26 &&
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

    // The raw type "tv" is also used for series in Nuvio.
    fun isChannel(item: LibraryEntry) = item.type.equals("channel", ignoreCase = true)
    fun itemKey(profileId: Int, item: LibraryEntry): String {
        val bytes = listOf(profileId.toString(), item.type, item.id, item.addonBaseUrl.orEmpty())
            .joinToString("\u0000").toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun findRow(context: Context, channels: Boolean): Long? {
        val columns = arrayOf(TvContractCompat.Channels._ID, TvContractCompat.Channels.COLUMN_INTERNAL_PROVIDER_ID)
        return context.contentResolver.query(TvContractCompat.Channels.CONTENT_URI, columns, null, null, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(1) == rowKey(context, channels)) return@use c.getLong(0)
            null
        }
    }

    private fun ensureRow(context: Context, channels: Boolean): Long {
        findRow(context, channels)?.let { return it }
        val launch = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val row = Channel.Builder().setType(TvContractCompat.Channels.TYPE_PREVIEW)
            .setDisplayName(if (channels) "Favourite Channels" else "Saved Library")
            .setInternalProviderId(rowKey(context, channels))
            .setAppLinkIntentUri(Uri.parse(launch.toUri(Intent.URI_INTENT_SCHEME))).build()
        val uri = checkNotNull(context.contentResolver.insert(TvContractCompat.Channels.CONTENT_URI, row.toContentValues()))
        val id = ContentUris.parseId(uri)
        runCatching {
            val bitmap = BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher)
            if (bitmap != null) {
                try {
                    context.contentResolver.openOutputStream(TvContractCompat.buildChannelLogoUri(id))?.use {
                        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                    }
                } finally { bitmap.recycle() }
            }
        }
        return id
    }

    private fun existingPrograms(context: Context, channelId: Long): Map<String, List<Long>> {
        val columns = arrayOf(TvContractCompat.PreviewPrograms._ID, TvContractCompat.PreviewPrograms.COLUMN_CHANNEL_ID,
            TvContractCompat.PreviewPrograms.COLUMN_INTERNAL_PROVIDER_ID)
        val rows = mutableMapOf<String, MutableList<Long>>()
        context.contentResolver.query(TvContractCompat.PreviewPrograms.CONTENT_URI, columns, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                if (c.getLong(1) != channelId) continue
                val key = c.getString(2) ?: continue
                rows.getOrPut(key) { mutableListOf() }.add(c.getLong(0))
            }
        }
        return rows
    }

    // Do not expose addon URLs, authentication headers, or stream addresses to the launcher.
    private fun publicArt(url: String?): Uri? = url?.let { runCatching { Uri.parse(it) }.getOrNull() }
        ?.takeIf { it.scheme == "https" && it.host in setOf("image.tmdb.org", "images.metahub.space", "m.media-amazon.com") && it.encodedQuery == null && it.encodedUserInfo == null && it.fragment == null }

    suspend fun publish(context: Context, profileId: Int, items: List<LibraryEntry>, channels: Boolean, requestBrowsable: Boolean = true): Int = withContext(Dispatchers.IO) {
        check(isSupported(context)) { "Android TV launcher rows require Android 8 or later." }
        lock.withLock {
            val desired = items.asSequence().filter { if (channels) isChannel(it) else !isChannel(it) }
                .filter { it.name.isNotBlank() && it.id.isNotBlank() }
                .distinctBy { itemKey(profileId, it) }.take(MAX_ITEMS).toList()
            if (desired.isEmpty() && findRow(context, channels) == null) return@withLock 0
            val channelId = ensureRow(context, channels)
            val existing = existingPrograms(context, channelId)
            val keys = desired.map { itemKey(profileId, it) }.toSet()
            existing.filterKeys { it !in keys }.values.flatten().forEach {
                context.contentResolver.delete(TvContractCompat.buildPreviewProgramUri(it), null, null)
            }
            var localArt = 0
            desired.forEachIndexed { index, item ->
                val key = itemKey(profileId, item)
                val intent = Intent(context, MainActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    putExtra(EXTRA_KEY, key)
                    putExtra(EXTRA_PROFILE, profileId)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val program = PreviewProgram.Builder().setChannelId(channelId)
                    .setType(when {
                        isChannel(item) -> TvContractCompat.PreviewPrograms.TYPE_CHANNEL
                        item.type.equals("movie", true) -> TvContractCompat.PreviewPrograms.TYPE_MOVIE
                        else -> TvContractCompat.PreviewPrograms.TYPE_TV_SERIES
                    }).setTitle(item.name).setInternalProviderId(key)
                    .setWeight(MAX_ITEMS - index).setIntentUri(Uri.parse(intent.toUri(Intent.URI_INTENT_SCHEME)))
                val cachedArt = SavedLauncherArtwork.artwork(context, key, item, channels)
                if (cachedArt.scheme == "content") localArt++
                val art = if (cachedArt.scheme == "content") cachedArt else publicArt(item.logo ?: item.poster) ?: cachedArt
                program.setPosterArtUri(art).setPosterArtAspectRatio(
                    if (channels || item.type.equals("tv", true)) TvContractCompat.PreviewPrograms.ASPECT_RATIO_1_1
                    else TvContractCompat.PreviewPrograms.ASPECT_RATIO_2_3
                )
                val values = program.build().toContentValues()
                val ids = existing[key].orEmpty()
                if (ids.isEmpty()) {
                    checkNotNull(context.contentResolver.insert(TvContractCompat.PreviewPrograms.CONTENT_URI, values))
                } else {
                    context.contentResolver.update(TvContractCompat.buildPreviewProgramUri(ids.first()), values, null, null)
                    ids.drop(1).forEach { context.contentResolver.delete(TvContractCompat.buildPreviewProgramUri(it), null, null) }
                }
            }
            if (desired.isNotEmpty() && requestBrowsable) TvContractCompat.requestChannelBrowsable(context, channelId)
            SavedLauncherArtwork.prune(context)
            com.nuvio.tv.core.diagnostics.LumoraDiagnostics.record(context, "launcher_art_cached", localArt)
            com.nuvio.tv.core.diagnostics.LumoraDiagnostics.record(context, "launcher_publish_ok", desired.size)
            desired.size
        }
    }

    suspend fun remove(context: Context) = withContext(Dispatchers.IO) {
        if (!isSupported(context)) return@withContext
        lock.withLock {
            SavedLauncherArtwork.clear(context)
            for (channels in listOf(false, true)) {
                findRow(context, channels)?.let { id ->
                    context.contentResolver.delete(TvContractCompat.buildChannelUri(id), null, null)
                }
            }
        }
    }

    fun normalizeVoice(value: String): String = value.trim().lowercase(java.util.Locale.ROOT)
        .replace(Regex("^play\\s+"), "")
        .replace(Regex("\\s+on\\s+(nuvio|lumora)\\s*$"), "")
        .replace(Regex("[^\\p{L}\\p{M}\\p{N}]+"), "")
}
