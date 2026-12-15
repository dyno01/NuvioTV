package com.nuvio.tv.core.voice

import com.nuvio.tv.core.network.NetworkResult
import com.lumora.core.ProviderRouting
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.CatalogDescriptor
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.supportsExtra
import com.nuvio.tv.domain.repository.CatalogRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest

object VoiceProviderSearch {
    fun key(addon: Addon): String = MessageDigest.getInstance("SHA-256")
        .digest((addon.id + "\u0000" + addon.baseUrl.trimEnd('/')).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private fun provider(addon: Addon) = ProviderRouting.Provider(
        key(addon), listOf(addon.displayName, addon.name), addon.enabled
    )

    fun ordered(addons: List<Addon>, preferred: List<String>): List<Addon> {
        val byKey = addons.filter { it.enabled }.distinctBy(::key).associateBy(::key)
        return ProviderRouting.ordered(addons.map(::provider), preferred).mapNotNull { byKey[it.key] }
    }

    fun catalogKey(addon: Addon, catalog: CatalogDescriptor): String =
        MessageDigest.getInstance("SHA-256")
            .digest((key(addon) + ":" + catalog.apiType + ":" + catalog.id).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun isLive(type: ContentType) = type == ContentType.TV || type == ContentType.CHANNEL

    fun catalogName(catalog: CatalogDescriptor): String =
        catalog.name.replace(Regex("""\s*\((tv|channel)\)\s*$""", RegexOption.IGNORE_CASE), "").trim()

    fun titleKey(value: String): String = ProviderRouting.normalize(
        value.replace(Regex("""^\s*[\p{L}\p{N}]{1,4}\s*[|｜]\s*"""), "")
    )

    fun savedMatches(title: String, items: List<LibraryEntry>): List<LibraryEntry> {
        val target = titleKey(title)
        if (target.isBlank()) return emptyList()
        return items.filter { it.id.isNotBlank() && titleKey(it.name) == target }
            .distinctBy { Triple(it.addonBaseUrl, it.type, it.id) }
    }

    fun orderedCatalogs(addons: List<Addon>, preferred: List<String>): List<Pair<Addon, CatalogDescriptor>> {
        val ranks = preferred.withIndex().associate { it.value to it.index }
        return ordered(addons, preferred).flatMap { addon ->
            addon.catalogs.filter { catalog ->
                val search = catalog.supportsExtra("search")
                (search || isLive(catalog.type)) &&
                    catalog.extra.none { it.isRequired && !(search && it.name.equals("search", true)) } &&
                    catalog.extraRequired.none { !(search && it.equals("search", true)) }
            }.map { addon to it }
        }.sortedWith(compareBy<Pair<Addon, CatalogDescriptor>>(
            { if (isLive(it.second.type)) 0 else 1 },
            { ranks[catalogKey(it.first, it.second)] ?: Int.MAX_VALUE }
        ))
    }

    data class Match(val item: MetaPreview, val addon: Addon)
    data class Query(val title: String, val providerKey: String? = null, val ambiguousProvider: Boolean = false)

    fun parse(raw: String, addons: List<Addon>): Query {
        val catalogProviders = addons.flatMap { addon ->
            addon.catalogs.filter { isLive(it.type) }.map { catalog ->
                ProviderRouting.Provider(catalogKey(addon, catalog), listOf(catalogName(catalog), catalog.name), addon.enabled)
            }
        }
        val parsed = ProviderRouting.parse(raw, addons.map(::provider) + catalogProviders)
        return Query(parsed.title, parsed.providerKey, parsed.ambiguousProvider)
    }

    suspend fun find(
        query: Query,
        addons: List<Addon>,
        preferred: List<String>,
        catalogRepository: CatalogRepository
    ): Match? = withTimeoutOrNull(30_000L) {
        val target = titleKey(query.title)
        if (target.isBlank() || query.ambiguousProvider) return@withTimeoutOrNull null
        val catalogs = orderedCatalogs(addons, preferred).filter { (addon, catalog) ->
            query.providerKey == null || query.providerKey == key(addon) || query.providerKey == catalogKey(addon, catalog)
        }
        for (batch in catalogs.take(48).chunked(4)) {
            val results = coroutineScope {
                batch.map { (addon, catalog) ->
                    async {
                        try {
                            val result = withTimeoutOrNull(3_500L) {
                                catalogRepository.getCatalog(
                                    addonBaseUrl = addon.baseUrl, addonId = addon.id,
                                    addonName = addon.displayName, catalogId = catalog.id,
                                    catalogName = catalog.name, type = catalog.apiType,
                                    extraArgs = if (catalog.supportsExtra("search")) mapOf("search" to query.title) else emptyMap(),
                                    posterScreen = com.nuvio.tv.core.poster.CustomPosterScreen.SEARCH
                                ).first { it !is NetworkResult.Loading }
                            }
                            if (result is NetworkResult.Success) result.data.items.filter {
                                it.id.isNotBlank() && titleKey(it.name) == target
                            }.distinctBy { it.apiType + ":" + it.id }.map { Match(it, addon) } else emptyList()
                        } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
                    }
                }.awaitAll()
            }
            for (matches in results) {
                if (matches.size > 1) return@withTimeoutOrNull null
                matches.singleOrNull()?.let { return@withTimeoutOrNull it }
            }
        }
        null
    }
}
