package com.lumora.core

/** Platform-neutral policy; adapters provide stable, opaque provider keys. */
object ProviderRouting {
    data class Provider(val key: String, val names: List<String>, val enabled: Boolean)
    data class Query(val title: String, val providerKey: String? = null, val ambiguousProvider: Boolean = false)

    fun normalize(value: String): String = value.trim().lowercase()
        .replace(Regex("^play\\s+"), "")
        .replace(Regex("\\s+on\\s+(nuvio|lumora)\\s*$"), "")
        .replace(Regex("[^\\p{L}\\p{M}\\p{N}]+"), "")

    fun ordered(providers: List<Provider>, preferred: List<String>): List<Provider> {
        val ranks = preferred.withIndex().associate { it.value to it.index }
        return providers.filter { it.enabled }.distinctBy { it.key }
            .sortedBy { ranks[it.key] ?: Int.MAX_VALUE }
    }

    fun parse(raw: String, providers: List<Provider>): Query {
        val text = raw.trim().take(300)
            .replace(Regex("^play\\s+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+on\\s+(nuvio|lumora)$", RegexOption.IGNORE_CASE), "").trim()
        for (separator in Regex("\\s+(from|on)\\s+", RegexOption.IGNORE_CASE).findAll(text).toList().asReversed()) {
            val title = text.substring(0, separator.range.first).trim()
            val name = normalize(text.substring(separator.range.last + 1))
            if (name.isBlank() || title.isBlank()) continue
            val matches = providers.filter { provider -> provider.names.any { normalize(it) == name } }
                .distinctBy { it.key }
            if (matches.size > 1) return Query(title, ambiguousProvider = true)
            matches.singleOrNull()?.let { return Query(title, it.key) }
        }
        return Query(text)
    }
}
