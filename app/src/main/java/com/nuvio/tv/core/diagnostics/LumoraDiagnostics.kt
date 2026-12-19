package com.nuvio.tv.core.diagnostics

import android.content.Context
import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import com.nuvio.tv.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Opt-in, bounded technical events, deliberately not raw logcat. */
object LumoraDiagnostics {
    private const val LIMIT = 200
    private val allowed = setOf("launcher_search_request", "launcher_saved_result", "launcher_art_cached", "launcher_publish_ok", "launcher_sync_failed", "playback_failure",
        "fallback_started", "voice_request", "diagnostics_enabled", "live_failover_switched")
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("lumora_diagnostics", Context.MODE_PRIVATE)
    fun enabled(context: Context) = prefs(context).getBoolean("enabled", false)
    @Synchronized fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("enabled", enabled).apply()
        if (enabled) record(context, "diagnostics_enabled") else clear(context)
    }
    @Synchronized fun clear(context: Context) {
        prefs(context).edit().remove("events").apply()
        LumoraLiveDiagnostics.clear(context)
    }
    @Synchronized fun record(context: Context, event: String, count: Int? = null) {
        if (event !in allowed || !enabled(context)) return
        val p = prefs(context)
        val old = runCatching { JSONArray(p.getString("events", "[]")) }.getOrDefault(JSONArray())
        val next = JSONArray()
        for (i in maxOf(0, old.length() - LIMIT + 1) until old.length()) next.put(old.opt(i))
        next.put(JSONObject().put("time_ms", System.currentTimeMillis()).put("event", event)
            .apply { if (count != null) put("count", count) })
        p.edit().putString("events", next.toString()).apply()
    }
    fun report(context: Context): String = JSONObject()
        .put("schema", 2).put("package", context.packageName)
        .put("version", BuildConfig.VERSION_NAME).put("version_code", BuildConfig.VERSION_CODE)
        .put("process_pss_kb", android.os.Debug.getPss())
        .put("java_heap_used_bytes", Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory())
        .put("native_heap_allocated_bytes", android.os.Debug.getNativeHeapAllocatedSize())
        .put("android_sdk", Build.VERSION.SDK_INT).put("supported_abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
        .put("events", runCatching { JSONArray(prefs(context).getString("events", "[]")) }.getOrDefault(JSONArray()))
        .put("live", LumoraLiveDiagnostics.report(context))
        .toString(2)

    suspend fun export(context: Context): String = withContext(Dispatchers.IO) {
        check(Build.VERSION.SDK_INT >= 29) { "Export requires Android 10+" }
        val name = "lumora-diagnostics-${System.currentTimeMillis()}.json"
        val resolver = context.contentResolver
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(report(context).toByteArray(Charsets.UTF_8)) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        name
    }
    suspend fun send(context: Context, endpoint: String): Int = withContext(Dispatchers.IO) {
        check(enabled(context))
        val url = URL(endpoint.trim())
        require(url.protocol == "https" && url.host.isNotBlank() && url.userInfo == null &&
            url.ref == null && url.query == null) { "Use a trusted HTTPS relay URL" }
        val connection = url.openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10000
            connection.readTimeout = 10000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            val payload = report(context).toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }
            connection.responseCode
        } finally { connection.disconnect() }
    }
}
