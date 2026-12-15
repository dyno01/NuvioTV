package com.nuvio.tv.updater

import com.nuvio.tv.BuildConfig
import com.nuvio.tv.data.remote.dto.GitHubReleaseDto

internal object LumoraUpdatePolicy {
    val isLumora: Boolean get() = BuildConfig.APPLICATION_ID == "com.nuviodebug.com"
    val backgroundChecksAllowed: Boolean get() = !BuildConfig.IS_DEBUG_BUILD ||
        (isLumora && BuildConfig.VERSION_CODE >= 200000)

    fun eligible(releases: List<GitHubReleaseDto>): List<GitHubReleaseDto> =
        releases.filter { release ->
            !release.draft && !release.prerelease &&
                release.tagName.orEmpty().matches(Regex("v2[.]0[.][0-9]+"))
        }.map { release ->
            release.copy(assets = release.assets.filter {
                it.name == "lumora-universal.apk" && it.browserDownloadUrl ==
                    "https://github.com/dyno01/NuvioTV/releases/download/${release.tagName}/lumora-universal.apk"
            })
        }.let { ReleaseSelector.eligibleReleases(it, UpdateChannel.STABLE) }
}
