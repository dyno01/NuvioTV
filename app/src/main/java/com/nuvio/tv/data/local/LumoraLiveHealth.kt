package com.nuvio.tv.data.local

import android.content.Context
import com.nuvio.tv.core.lumora.LiveBufferWindow
import com.nuvio.tv.core.lumora.LiveSourcePolicy
import com.nuvio.tv.domain.model.Stream
import org.json.JSONObject

/** Small per-profile registry. Only hashed identities are persisted, never URLs or credentials. */
class LumoraLiveHealth(context: Context, profile: Int) {
    private val prefs = context.getSharedPreferences("lumora_live_health_$profile", Context.MODE_PRIVATE)
    fun key(channel: String, provider: String?, name: String?, url: String?): String =
        LiveSourcePolicy.hash("${LiveSourcePolicy.identity(channel)}|${provider.orEmpty()}|${name?.takeIf { it.isNotBlank() } ?: provider.orEmpty()}|${url.orEmpty().substringBefore('?').substringBefore('#')}")
    fun key(channel: String, stream: Stream) = key(channel, stream.addonName, stream.name, stream.url)
    private fun entry(key: String) = runCatching { JSONObject(prefs.getString(key, "{}") ?: "{}") }.getOrDefault(JSONObject())
    fun hidden(key: String, now: Long = System.currentTimeMillis()) = entry(key).optLong("until") > now
    fun failures(key: String): Int = entry(key).optInt("failures")
    fun recentlyGood(key: String, now: Long = System.currentTimeMillis()): Boolean =
        now - entry(key).optLong("last_good", 0L) in 0L..(30 * 60_000L)
    fun canRescue(key: String): Boolean = recentlyGood(key) && (!hidden(key) || entry(key).optBoolean("soft"))
    @Synchronized fun failure(key: String, transient: Boolean = false): Long {
        val count = (failures(key) + 1).coerceAtMost(8)
        val now = System.currentTimeMillis()
        val duration = if (transient && recentlyGood(key)) 45_000L else LiveBufferWindow.cooldownMs(count)
        val editor = prefs.edit().putString(key, entry(key).put("failures", count)
            .put("soft", transient && recentlyGood(key)).put("recorded", now).put("until", now + duration).toString())
        if (prefs.all.size >= 256) prefs.all.keys.sortedBy { entry(it).optLong("recorded") }
            .take((prefs.all.size - 254).coerceAtLeast(1)).filterNot { it == key }.forEach { editor.remove(it) }
        editor.apply()
        return duration
    }
    @Synchronized fun observed(key: String) {
        if (prefs.contains(key)) return
        val editor = prefs.edit().putString(key, JSONObject().put("failures", 0)
            .put("recorded", System.currentTimeMillis()).put("until", 0).toString())
        if (prefs.all.size >= 256) prefs.all.keys.sortedBy { entry(it).optLong("recorded") }
            .take((prefs.all.size - 254).coerceAtLeast(1)).forEach { editor.remove(it) }
        editor.apply()
    }
    @Synchronized fun healthy(key: String) {
        val now = System.currentTimeMillis()
        prefs.edit().putString(key, entry(key).put("failures", 0)
            .put("last_good", now).put("soft", false).put("recorded", now).put("until", 0).toString()).apply()
    }
    /** Startup and rebuffer observations are cheap, no active probes or extra connections. */
    @Synchronized fun measurement(key: String, startupMs: Long? = null, bufferMs: Long? = null) {
        observed(key)
        val data = entry(key)
        startupMs?.let {
            val sample = it.coerceIn(0, 60_000)
            val previous = data.optLong("startup_ms", sample)
            data.put("startup_ms", (previous * 3 + sample) / 4)
        }
        bufferMs?.let {
            val sample = it.coerceIn(0, 60_000)
            val previous = data.optLong("buffer_ms", 0)
            data.put("buffer_ms", (previous * 3 + sample) / 4)
        }
        prefs.edit().putString(key, data.put("recorded", System.currentTimeMillis()).toString()).apply()
    }
    fun playbackCost(key: String): Long = entry(key).let {
        it.optLong("startup_ms", 6_000L) + it.optLong("buffer_ms", 0L) * 3
    }
    fun summary(): Pair<Int, Int> = prefs.all.keys.let { keys -> keys.size to keys.count { hidden(it) } }
    fun available(channel: String, streams: List<Stream>): List<Stream> =
        streams.filterNot { paid(it) || hidden(key(channel, it)) }
    companion object {
        fun paid(stream: Stream): Boolean = stream.isDirectDebrid() || stream.debridResolved ||
            LiveSourcePolicy.paidOnly(stream.name, stream.title, stream.description, *stream.badges.map { it.name }.toTypedArray())
        fun direct(stream: Stream): Boolean = !paid(stream) && !stream.isExternal() &&
            !stream.isTorrent() && !stream.isUsenet() && stream.clientResolve == null &&
            stream.url?.let { it.startsWith("https://", true) || it.startsWith("http://", true) } == true
    }
}
