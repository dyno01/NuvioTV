package com.nuvio.tv.core.lumora

/** Bounded in-process station catalogue index, independent of diagnostic opt-in.
 * IDs are refreshed by normal catalogue browsing and never written to logs. */
internal object LiveStationIndex {
    data class Entry(val type: String, val id: String, val identity: LiveSourcePolicy.Identity,
                     val genericHd: Boolean)
    private val pages = LinkedHashMap<String, Pair<Long, List<Entry>>>(64, 0.75f, true)
    @Synchronized fun record(addonBase: String, page: String, entries: List<Entry>) {
        pages["$addonBase|$page"] = System.currentTimeMillis() to entries.take(500)
        while (pages.size > 64) pages.remove(pages.keys.first())
    }
    @Synchronized fun matches(addonBase: String, identity: LiveSourcePolicy.Identity,
                              quality: LiveSourcePolicy.Quality): List<Entry> {
        val now = System.currentTimeMillis()
        return pages.entries.filter { (key, value) ->
            key.startsWith("$addonBase|") && now - value.first in 0L..600_000L
        }.flatMap { it.value.second }.filter {
            LiveSourcePolicy.sameChannelForPlayback(identity, it.identity, quality)
        }.distinctBy { it.type to it.id }
    }
}
