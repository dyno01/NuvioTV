package com.nuvio.tv.core.voice

import com.nuvio.tv.core.network.NetworkResult
import com.lumora.core.ProviderRouting
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.ContentType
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

    data class Match(val item: MetaPreview, val addon: Addon)
    data class Query(val title: String, val providerKey: String? = null, val ambiguousProvider: Boolean = false)

    fun parse(raw: String, addons: List<Addon>): Query {
        val parsed = ProviderRouting.parse(raw, addons.map(::provider))
        return Query(parsed.title, parsed.providerKey, parsed.ambiguousProvider)
    }

    /** Bounded provider-priority search, exact names only. Do not guess at ambiguous results. */
    suspend fun find(
        query: Query,
        addons: List<Addon>,
        preferred: List<String>,
        catalogRepository: CatalogRepository
    ): Match? = withTimeoutOrNull(12_000L) {
        val target = ProviderRouting.normalize(query.title)
        if (target.isBlank() || query.ambiguousProvider) return@withTimeoutOrNull null
        val providers = ordered(addons, preferred).filter { query.providerKey == null || key(it) == query.providerKey }
        var remainingRequests = 12
        for (addon in providers.take(6)) {
            val searchable = addon.catalogs.filter { catalog ->
                catalog.supportsExtra("search") && catalog.extra.none { it.isRequired && !it.name.equals("search", true) } && catalog.extraRequired.none { !it.equals("search", true) }
            }
            val browse = addon.catalogs.filter { catalog ->
                catalog.type == ContentType.CHANNEL && !catalog.supportsExtra("search") && catalog.extra.none { it.isRequired } && catalog.extraRequired.isEmpty()
            }
            val catalogs = (searchable.sortedBy { if (it.type == ContentType.CHANNEL) 0 else 1 } + browse).take(4)
            val matches = linkedMapOf<String, MetaPreview>()
            // Parallel catalogs within ONE provider, sequential providers. A slow catalog
            // cannot consume the entire budget before trying the next provider.
            val batch = catalogs.take(remainingRequests)
            remainingRequests -= batch.size
            val results = coroutineScope {
                batch.map { catalog ->
                    async {
                        try {
                            withTimeoutOrNull(2_500L) {
                                catalogRepository.getCatalog(
                                    addonBaseUrl = addon.baseUrl,
                                    addonId = addon.id,
                                    addonName = addon.displayName,
                                    catalogId = catalog.id,
                                    catalogName = catalog.name,
                                    type = catalog.apiType,
                                    extraArgs = if (catalog.supportsExtra("search")) mapOf("search" to query.title) else emptyMap(),
                                    posterScreen = com.nuvio.tv.core.poster.CustomPosterScreen.SEARCH
                                ).first { it !is NetworkResult.Loading }
                            }
                        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                    }
                }.awaitAll()
            }
            for (result in results) {
                if (result is NetworkResult.Success) {
                    result.data.items.asSequence()
                        .filter { it.id.isNotBlank() && ProviderRouting.normalize(it.name) == target }
                        .forEach { matches[it.apiType + "\u0000" + it.id] = it }
                }
            }
            // Ambiguity inside the highest ranked matching provider requires user selection.
            if (matches.size > 1) return@withTimeoutOrNull null
            matches.values.singleOrNull()?.let { return@withTimeoutOrNull Match(it, addon) }
            if (remainingRequests <= 0) break
        }
        null
    }
}
