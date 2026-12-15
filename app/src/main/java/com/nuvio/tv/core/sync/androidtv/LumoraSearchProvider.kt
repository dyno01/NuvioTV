package com.nuvio.tv.core.sync.androidtv

import android.app.SearchManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.BaseColumns
import com.nuvio.tv.domain.model.LibraryEntry

/** Only titles explicitly shared with the TV launcher are searchable. No addon URLs or tokens. */
object LumoraSearchIndex {
    data class Entry(val profile: Int, val key: String, val title: String, val channel: Boolean)
    @Volatile private var entries: List<Entry> = emptyList()
    fun clear() { entries = emptyList() }
    fun update(profile: Int, items: List<LibraryEntry>) {
        entries = items.filter { it.name.isNotBlank() && it.id.isNotBlank() }
            .distinctBy { SavedLauncherRows.itemKey(profile, it) }
            .map { Entry(profile, SavedLauncherRows.itemKey(profile, it), it.name, SavedLauncherRows.isChannel(it)) }
    }
    fun find(query: String): List<Entry> = entries.filter { entry ->
        val term = com.nuvio.tv.core.voice.VoiceProviderSearch.titleKey(query)
        term.isNotBlank() && com.nuvio.tv.core.voice.VoiceProviderSearch.titleKey(entry.title).contains(term)
    }.sortedBy { if (com.nuvio.tv.core.voice.VoiceProviderSearch.titleKey(it.title) ==
        com.nuvio.tv.core.voice.VoiceProviderSearch.titleKey(query)) 0 else 1 }.take(30)
}

class LumoraSearchProvider : ContentProvider() {
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val columns = arrayOf(BaseColumns._ID, SearchManager.SUGGEST_COLUMN_TEXT_1,
            SearchManager.SUGGEST_COLUMN_TEXT_2, SearchManager.SUGGEST_COLUMN_INTENT_ACTION,
            SearchManager.SUGGEST_COLUMN_INTENT_DATA)
        val cursor = MatrixCursor(columns)
        if (uri.pathSegments.firstOrNull() != SearchManager.SUGGEST_URI_PATH_QUERY) return cursor
        val term = (selectionArgs?.firstOrNull() ?: uri.pathSegments.getOrNull(1)).orEmpty().trim()
        if (term.isEmpty()) return cursor
        val authority = context?.packageName + ".lumora.search"
        LumoraSearchIndex.find(term).forEachIndexed { index, entry ->
            val data = Uri.Builder().scheme("content").authority(authority).appendPath("saved")
                .appendPath(entry.profile.toString()).appendPath(entry.key).build()
            cursor.addRow(arrayOf<Any?>(index, entry.title, if (entry.channel) "TV channel" else "Saved library",
                Intent.ACTION_VIEW, data.toString()))
        }
        return cursor
    }
    override fun getType(uri: Uri) = SearchManager.SUGGEST_MIME_TYPE
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
