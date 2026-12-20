package com.nuvio.tv.core.diagnostics

import android.content.Context
import com.nuvio.tv.core.lumora.LiveSourcePolicy
import com.nuvio.tv.data.local.LumoraLiveHealth
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.Stream
import org.json.JSONArray
import org.json.JSONObject

/**
 * Passive inventory and playback evidence, opt-in and local. No requests are made here.
 * Keep bounded, separate records so recording one catalog never rewrites the whole inventory.
 */
internal object LumoraLiveDiagnostics {
    private const val CATALOG_LIMIT = 96
    private const val STREAM_LIMIT = 96
    private const val EVENT_LIMIT = 200
    private const val ITEM_LIMIT = 200
    private var lastManifestList: List<Addon>? = null
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("lumora_live_diagnostics", Context.MODE_PRIVATE)
    private fun label(value: String?) = LumoraDiagnosticPolicy.label(value)
    private fun ref(value: String) = LumoraDiagnosticPolicy.ref(value)
    private fun live(type: String?) = LumoraDiagnosticPolicy.liveType(type)
    private fun now() = System.currentTimeMillis()
    private fun instance(base: String) = ref(base)
    private fun channelRef(addon: String, type: String, id: String) = ref("$addon|$type|$id")
    private fun json(value: String?) = runCatching { JSONObject(value ?: "{}") }.getOrDefault(JSONObject())

    // Diagnostic failures must never fail a catalog or playback request (including mocked contexts).
    private inline fun collect(context: Context, action: () -> Unit) {
        runCatching { if (LumoraDiagnostics.enabled(context)) action() }
    }

    @Synchronized fun manifests(context: Context, addons: List<Addon>) = collect(context) {
        if (lastManifestList === addons) return@collect
        val inventory = JSONArray()
        addons.take(64).forEach { addon ->
            val addonRef = instance(addon.baseUrl)
            val catalogs = JSONArray()
            addon.catalogs.take(128).forEach { catalog ->
                catalogs.put(JSONObject().put("ref", ref("$addonRef|${catalog.apiType}|${catalog.id}"))
                    .put("name", label(catalog.name)).put("type", label(catalog.apiType))
                    .put("search", catalog.extra.any { it.name.equals("search", true) } ||
                        catalog.extraSupported.any { it.equals("search", true) } || catalog.extraRequired.any { it.equals("search", true) })
                    .put("pagination", catalog.extra.any { it.name.equals("skip", true) } ||
                        catalog.extraSupported.any { it.equals("skip", true) })
                    .put("required_extra_count", maxOf(catalog.extra.count { it.isRequired }, catalog.extraRequired.size)))
            }
            inventory.put(JSONObject().put("ref", addonRef).put("name", label(addon.displayName))
                .put("version", label(addon.version)).put("enabled", addon.enabled)
                .put("catalog_count", addon.catalogs.size).put("catalogs", catalogs)
                .put("has_stream_resource", addon.resources.any { it.name.equals("stream", true) }))
        }
        val p = prefs(context)
        val encoded = inventory.toString()
        if (p.getString("manifests", null) != encoded) {
            p.edit().putString("manifests", encoded).putLong("manifests_at", now()).apply()
        }
        lastManifestList = addons
    }

    private fun save(context: Context, prefix: String, key: String, limit: Int, value: JSONObject) {
        val p = prefs(context)
        val fullKey = "$prefix$key"
        val editor = p.edit()
        if (!p.contains(fullKey)) {
            val existing = p.all.filterKeys { it.startsWith(prefix) }
            if (existing.size >= limit) existing.entries.sortedBy { json(it.value as? String).optLong("time_ms") }
                .take(existing.size - limit + 1).forEach { editor.remove(it.key) }
        }
        val time = now()
        if (value.optString("status") == "success") {
            value.put("last_success_ms", time)
        } else {
            // Keep the last known inventory even when its latest request fails.
            val previous = json(p.getString(fullKey, null))
            val lastSuccess = previous.optLong("last_success_ms")
            if (lastSuccess > 0) {
                value.put("last_success_ms", lastSuccess)
                for (field in listOf("channels", "channel_count", "has_more", "servers", "stream_count", "truncated")) {
                    if (previous.has(field)) value.put(field, previous.opt(field))
                }
            }
        }
        editor.putString(fullKey, value.put("time_ms", time).toString()).apply()
    }

    @Synchronized fun catalog(
        context: Context, addonBase: String, addonName: String, catalogId: String, catalogName: String,
        type: String, skip: Int, variant: String, elapsedMs: Long, items: List<MetaPreview>?, code: Int? = null,
        hasMore: Boolean = false, searched: Boolean = false
    ) {
        if (!live(type)) return
        collect(context) {
            val addon = instance(addonBase)
            val catalog = ref("$addon|$type|$catalogId")
            val list = JSONArray()
            items.orEmpty().take(ITEM_LIMIT).forEach { item ->
                list.put(JSONObject().put("ref", channelRef(addon, item.apiType, item.id))
                    .put("name", label(item.name)).put("quality", LiveSourcePolicy.identity(item.name).quality.name))
            }
            val key = ref("$catalog|$skip|$variant")
            save(context, "catalog_", key, CATALOG_LIMIT, JSONObject()
                .put("addon_ref", addon).put("addon", label(addonName)).put("catalog_ref", catalog)
                .put("catalog", label(catalogName)).put("type", label(type)).put("skip", skip)
                .put("request_mode", if (searched) "search" else "browse")
                .put("status", if (items != null) "success" else "error").put("http_code", code ?: JSONObject.NULL)
                .put("elapsed_ms", elapsedMs.coerceAtLeast(0)).put("channel_count", items?.size ?: 0)
                .put("has_more", hasMore).put("truncated", (items?.size ?: 0) > ITEM_LIMIT).put("channels", list))
        }
    }

    @Synchronized fun streams(
        context: Context, addon: Addon, type: String, videoId: String,
        elapsedMs: Long, streams: List<Stream>?, code: Int? = null, route: String = "stream"
    ) {
        if (!live(type)) return
        collect(context) {
            val addonRef = instance(addon.baseUrl)
            val channel = channelRef(addonRef, type, videoId)
            val results = JSONArray()
            streams.orEmpty().take(64).forEach { stream ->
                results.put(JSONObject().put("source_ref", LumoraDiagnosticPolicy.sourceRef(stream.url))
                    .put("server", label(stream.name)).put("quality", LiveSourcePolicy.primaryStreamQuality(stream.name, stream.quality, stream.title, stream.description).name)
                    .put("paid", LumoraLiveHealth.paid(stream)).put("direct", LumoraLiveHealth.direct(stream)))
            }
            save(context, "stream_", ref("$channel|$route"), STREAM_LIMIT, JSONObject()
                .put("addon_ref", addonRef).put("addon", label(addon.displayName)).put("channel_ref", channel)
                .put("route", route).put("status", if (streams != null) "success" else "error")
                .put("http_code", code ?: JSONObject.NULL).put("elapsed_ms", elapsedMs.coerceAtLeast(0))
                .put("stream_count", streams?.size ?: 0).put("truncated", (streams?.size ?: 0) > 64).put("servers", results))
        }
    }

    @Synchronized fun playback(
        context: Context, event: String, addon: String?, channel: String, server: String?, url: String?,
        quality: LiveSourcePolicy.Quality, durationMs: Long? = null, count: Int? = null, reason: String? = null,
        bandwidthBps: Long? = null, videoBitrateBps: Int? = null, bufferedMs: Long? = null
    ) = collect(context) {
        val p = prefs(context)
        val old = runCatching { JSONArray(p.getString("playback", "[]")) }.getOrDefault(JSONArray())
        val next = JSONArray()
        for (i in maxOf(0, old.length() - EVENT_LIMIT + 1) until old.length()) next.put(old.opt(i))
        next.put(JSONObject().put("time_ms", now()).put("event", event)
            .put("addon", label(addon)).put("channel", label(channel)).put("server", label(server))
            .put("source_ref", LumoraDiagnosticPolicy.sourceRef(url)).put("quality", quality.name)
            .apply { if (durationMs != null) put("duration_ms", durationMs.coerceAtLeast(0))
                if (count != null) put("count", count)
                if (reason != null) put("reason", reason)
                if (bandwidthBps != null) put("bandwidth_bps", bandwidthBps)
                if (videoBitrateBps != null) put("video_bitrate_bps", videoBitrateBps)
                if (bufferedMs != null) put("buffered_ms", bufferedMs) })
        p.edit().putString("playback", next.toString()).apply()
    }

    @Synchronized fun clear(context: Context) {
        lastManifestList = null
        prefs(context).edit().clear().apply()
    }

    @Synchronized fun report(context: Context): JSONObject {
        val p = prefs(context)
        val all = p.all
        fun records(prefix: String) = JSONArray(all.filterKeys { it.startsWith(prefix) }.values
            .map { json(it as? String) }.sortedByDescending { it.optLong("time_ms") })
        return JSONObject().put("manifest_snapshot_at_ms", p.getLong("manifests_at", 0))
            .put("addons", runCatching { JSONArray(p.getString("manifests", "[]")) }.getOrDefault(JSONArray()))
            .put("catalog_pages", records("catalog_")).put("stream_lookups", records("stream_"))
            .put("playback_events", runCatching { JSONArray(p.getString("playback", "[]")) }.getOrDefault(JSONArray()))
    }
}
