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
    private fun stationKey(name: String) = LiveSourcePolicy.hash(LiveSourcePolicy.identity(name).toString())
    private fun addonRef(addon: Addon) = LiveSourcePolicy.hash(addon.baseUrl)
    fun confirmed(entry: LibraryEntry): Boolean = confirmed(entry.id, entry.type, entry.name)
    fun confirmed(id: String, type: String, name: String): Boolean = prefs.getBoolean("live_" + key(id, type, name), false)
    fun markLive(id: String, type: String, name: String) {
        val k = "live_" + key(id, type, name)
        if (!prefs.getBoolean(k, false)) prefs.edit().putBoolean(k, true).apply()
    }
    fun remember(id: String, type: String, name: String, candidateId: String, candidateType: String,
                 addon: Addon, quality: LiveSourcePolicy.Quality) {
        val k = "route_" + key(id, type, name)
        val value = JSONObject().put("id", candidateId).put("type", candidateType)
            .put("addon", addonRef(addon)).put("quality", quality.name)
            .put("at", System.currentTimeMillis()).toString()
        prefs.edit().putString(k, value).putString("station_" + stationKey(name), value)
            .putString("mapping_" + key(id, type, name), value).putString("mapping_station_" + stationKey(name), value)
            .remove("unavailable_" + stationKey(name)).remove("suggested_" + key(id, type, name)).apply()
    }
    fun route(entry: LibraryEntry, addons: List<Addon>): Route? = route(entry.id, entry.type, entry.name, addons)
    fun route(id: String, type: String, name: String, addons: List<Addon>): Route? = runCatching {
        val keys = listOf("suggested_" + key(id, type, name), "route_" + key(id, type, name),
            "station_" + stationKey(name), "mapping_" + key(id, type, name), "mapping_station_" + stationKey(name))
        keys.sortedByDescending { stored -> runCatching { JSONObject(prefs.getString(stored, "{}") ?: "{}").optLong("at") }.getOrDefault(0L) }
            .firstNotNullOfOrNull { stored -> decode(stored, addons, if (stored.startsWith("suggested_")) 15 * 60_000L else 7 * 24 * 60 * 60_000L) }
    }.getOrNull()
    private fun decode(stored: String, addons: List<Addon>, ttl: Long): Route? = runCatching {
        val value = JSONObject(prefs.getString(stored, null) ?: return@runCatching null)
        if (System.currentTimeMillis() - value.getLong("at") !in 0L..ttl) return@runCatching null
        val addon = addons.firstOrNull { it.enabled && addonRef(it) == value.getString("addon") } ?: return@runCatching null
        Route(value.getString("id"), value.getString("type"), addon.baseUrl,
            LiveSourcePolicy.Quality.valueOf(value.getString("quality")))
    }.getOrNull()

    /** Metadata/stream inventory evidence, not a successful playback assertion. */
    fun rememberBackup(entry: LibraryEntry, candidateId: String, candidateType: String,
                       addon: Addon, quality: LiveSourcePolicy.Quality, useNow: Boolean) {
        val suffix = key(entry.id, entry.type, entry.name)
        val value = JSONObject().put("id", candidateId).put("type", candidateType)
            .put("addon", addonRef(addon)).put("quality", quality.name)
            .put("at", System.currentTimeMillis()).toString()
        val edit = prefs.edit().putString("backup_" + suffix, value)
        if (useNow) edit.putString("suggested_" + suffix, value)
            .putString("mapping_" + suffix, value).putString("mapping_station_" + stationKey(entry.name), value)
        edit.apply()
    }

    fun backup(id: String, type: String, name: String, addons: List<Addon>): Route? =
        decode("backup_" + key(id, type, name), addons, 15 * 60_000L)

    // Catalogue identity outlives the failure of any individual stream URL.
    fun rememberMapping(entry: LibraryEntry, id: String, type: String, addon: Addon, quality: LiveSourcePolicy.Quality) {
        val value = JSONObject().put("id", id).put("type", type)
            .put("addon", addonRef(addon)).put("quality", quality.name)
            .put("at", System.currentTimeMillis()).toString()
        prefs.edit().putString("mapping_" + key(entry.id, entry.type, entry.name), value)
            .putString("mapping_station_" + stationKey(entry.name), value).apply()
    }

    fun needsReplacement(entry: LibraryEntry, addons: List<Addon>): Boolean =
        entry.addonBaseUrl != null && addons.isNotEmpty() &&
            addons.none { it.enabled && it.baseUrl == entry.addonBaseUrl } && route(entry, addons) == null

    fun unavailable(entry: LibraryEntry): Boolean =
        prefs.getLong("unavailable_" + stationKey(entry.name), 0L) > System.currentTimeMillis()

    fun markUnavailable(name: String) {
        prefs.edit().putLong("unavailable_" + stationKey(name), System.currentTimeMillis() + 15 * 60_000L).apply()
    }

    fun markAvailable(name: String) {
        val k = "unavailable_" + stationKey(name)
        if (prefs.contains(k)) prefs.edit().remove(k).apply()
    }

    fun needsAudit(entry: LibraryEntry, addons: List<Addon>): Boolean {
        val stamp = "audit_" + key(entry.id, entry.type, entry.name) + "_" +
            LiveSourcePolicy.hash(addons.filter { it.enabled }.map { it.baseUrl }.sorted().joinToString("|"))
        val checked = prefs.getLong(stamp, 0L)
        val requested = prefs.getLong("provider_recheck_" + LiveSourcePolicy.hash(entry.addonBaseUrl.orEmpty()), 0L)
        return checked < requested || System.currentTimeMillis() - checked > 15 * 60_000L
    }

    fun requestProviderAudit(addon: Addon) {
        val k = "provider_recheck_" + LiveSourcePolicy.hash(addon.baseUrl)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(k, 0L) > 10 * 60_000L) prefs.edit().putLong(k, now).apply()
    }

    fun audited(entry: LibraryEntry, addons: List<Addon>) {
        val stamp = "audit_" + key(entry.id, entry.type, entry.name) + "_" +
            LiveSourcePolicy.hash(addons.filter { it.enabled }.map { it.baseUrl }.sorted().joinToString("|"))
        prefs.edit().putLong(stamp, System.currentTimeMillis()).apply()
    }

    fun forget(id: String, type: String, name: String) {
        val suffix = key(id, type, name)
        val editor = prefs.edit().remove("route_" + suffix).remove("suggested_" + suffix)
            .remove("station_" + stationKey(name))
        // Upgrade routes written by older APKs before invalidating their stream recommendation.
        for ((old, stable) in listOf("route_" + suffix to "mapping_" + suffix,
            "station_" + stationKey(name) to "mapping_station_" + stationKey(name))) {
            if (!prefs.contains(stable)) prefs.getString(old, null)?.let { editor.putString(stable, it) }
        }
        // When a favourite previously opened the replacement's detail screen,
        // invalidate aliases pointing to that now-failed metadata route too.
        prefs.all.filterKeys { it.startsWith("route_") || it.startsWith("station_") ||
            it.startsWith("suggested_") || it.startsWith("backup_") }.forEach { (key, raw) ->
            val value = runCatching { JSONObject(raw as String) }.getOrNull()
            if (value != null && value.optString("id") == id && value.optString("type") == type) editor.remove(key)
        }
        editor.apply()
    }
}
