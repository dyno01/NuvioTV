package com.nuvio.tv.data.local

import android.content.Context
import com.nuvio.tv.core.lumora.LiveSourcePolicy
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.LibraryEntry
import org.json.JSONObject

/** Saved favourites keep their original identity and order. Only a verified metadata route is remembered.
 * No stream URLs, headers or credentials are stored here. */
class LumoraFavouriteRoutes(context: Context, profileId: Int) {
    val prefs = context.getSharedPreferences("lumora_favourite_routes_$profileId", Context.MODE_PRIVATE)
    data class Route(val id: String, val type: String, val addonBaseUrl: String, val quality: LiveSourcePolicy.Quality)
    private fun key(id: String, type: String, name: String) =
        LiveSourcePolicy.hash("$type|$id|${LiveSourcePolicy.identity(name)}")
    private fun addonRef(addon: Addon) = LiveSourcePolicy.hash(addon.baseUrl)
    fun confirmed(entry: LibraryEntry): Boolean = confirmed(entry.id, entry.type, entry.name)
    fun confirmed(id: String, type: String, name: String): Boolean = prefs.getBoolean("live_" + key(id, type, name), false)
    fun markLive(id: String, type: String, name: String) {
        val k = "live_" + key(id, type, name)
        if (!prefs.getBoolean(k, false)) prefs.edit().putBoolean(k, true).apply()
    }
    fun remember(id: String, type: String, name: String, candidateId: String, candidateType: String,
                 addon: Addon, quality: LiveSourcePolicy.Quality) {
        if (quality == LiveSourcePolicy.Quality.UNKNOWN) return
        val k = "route_" + key(id, type, name)
        val value = JSONObject().put("id", candidateId).put("type", candidateType)
            .put("addon", addonRef(addon)).put("quality", quality.name)
            .put("at", System.currentTimeMillis()).toString()
        prefs.edit().putString(k, value).apply()
    }
    fun route(entry: LibraryEntry, addons: List<Addon>): Route? = route(entry.id, entry.type, entry.name, addons)
    fun route(id: String, type: String, name: String, addons: List<Addon>): Route? = runCatching {
        val raw = prefs.getString("route_" + key(id, type, name), null) ?: return@runCatching null
        val value = JSONObject(raw)
        if (System.currentTimeMillis() - value.getLong("at") !in 0L..(7L * 24 * 60 * 60 * 1000)) return@runCatching null
        val addon = addons.firstOrNull { it.enabled && addonRef(it) == value.getString("addon") } ?: return@runCatching null
        Route(value.getString("id"), value.getString("type"), addon.baseUrl,
            LiveSourcePolicy.Quality.valueOf(value.getString("quality")))
    }.getOrNull()
    fun forget(id: String, type: String, name: String) {
        val editor = prefs.edit().remove("route_" + key(id, type, name))
        // When a favourite previously opened the replacement's detail screen,
        // invalidate aliases pointing to that now-failed metadata route too.
        prefs.all.filterKeys { it.startsWith("route_") }.forEach { (key, raw) ->
            val value = runCatching { JSONObject(raw as String) }.getOrNull()
            if (value != null && value.optString("id") == id && value.optString("type") == type) editor.remove(key)
        }
        editor.apply()
    }
}
