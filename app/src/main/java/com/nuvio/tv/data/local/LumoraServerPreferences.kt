package com.nuvio.tv.data.local

import android.content.Context
import com.nuvio.tv.domain.model.Stream
import java.security.MessageDigest

/** Local, profile-scoped source preference. Only provider and display-label hashes are stored. */
object LumoraServerPreferences {
    private fun hash(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    private fun store(context: Context, profile: Int) =
        context.getSharedPreferences("lumora_preferred_servers_" + profile, Context.MODE_PRIVATE)
    private fun label(stream: Stream) = stream.name?.trim()?.takeIf { it.isNotEmpty() }
    fun canPrefer(stream: Stream): Boolean = label(stream) != null && !stream.isExternal()
    fun isPreferred(context: Context, profile: Int, stream: Stream): Boolean {
        val label = label(stream) ?: return false
        return store(context, profile).getString(hash(stream.addonName), null) == hash(label)
    }
    fun toggle(context: Context, profile: Int, stream: Stream) {
        if (!canPrefer(stream)) return
        val label = label(stream) ?: return
        val editor = store(context, profile).edit()
        val key = hash(stream.addonName)
        if (isPreferred(context, profile, stream)) editor.remove(key) else editor.putString(key, hash(label))
        editor.apply()
    }
    fun ordered(context: Context, profile: Int, streams: List<Stream>): List<Stream> =
        streams.sortedBy { if (isPreferred(context, profile, it)) 0 else 1 }
}
