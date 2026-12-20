package com.nuvio.tv.core.lumora

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/** Exact names, including language/region/edition, are intentional. Never fuzzy-match channels. */
object LiveSourcePolicy {
    enum class Quality { SD, HD, FHD, UHD, UNKNOWN }
    data class Identity(val name: String, val quality: Quality)
    private val suffix = Regex("""(?:[\s(\[|_-]+)(ultra\s*hd|full\s*hd|fhd|uhd|4k|2160p|1080p|720p|576p|540p|480p|360p|hd|sd)[\s)\]]*$""", RegexOption.IGNORE_CASE)
    // Observed provider decorations in the catalog report: strip only the known
    // Indian feed/category markers. UK-IN, PK, BAB, LA etc. remain distinct.
    private val sourceGroup = Regex("""^(?:cric\s*\|\||sports\s*[┃|:]|wc\s*┃|(?:asia-in|in)\s*[:|](?:\s*sport\s*:)?)\s*""", RegexOption.IGNORE_CASE)
    private val tvIcon = Regex("""^📺\s*""")
    private const val languages = "hindi|english|eng|marathi|tamil|telugu|kannada|malayalam|bengali|gujarati|punjabi|odia|urdu|assamese"
    private val qualityBeforeLanguage = Regex("""(?:[\s(\[|_-]+)(ultra\s*hd|full\s*hd|fhd|uhd|4k|2160p|1080p|720p|576p|540p|480p|360p|hd|sd)[\s)\]]+($languages)$""", RegexOption.IGNORE_CASE)
    private val numberedLanguage = Regex("""(\b\d+)\s+(?:$languages)$""", RegexOption.IGNORE_CASE)
    private val qualityPattern = Regex("""\b(ultra\s*hd|full\s*hd|fhd|uhd|4k|2160p|1080p|720p|576p|540p|480p|360p|hd|sd)\b""", RegexOption.IGNORE_CASE)
    private val paid = Regex("""\b(paid\s+(?:only|server|subscription)|premium\s+only|requires?\s+(?:a\s+)?(?:paid\s+)?subscription|subscription\s+required|premium\s+subscription|subscribe\s+to\s+(?:watch|play)|purchase\s+required)\b""", RegexOption.IGNORE_CASE)

    private fun normalized(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).trim()
    private fun quality(value: String): Quality = when (value.replace(" ", "").lowercase(Locale.ROOT)) {
        "4k", "uhd", "ultrahd", "2160p" -> Quality.UHD
        "fullhd", "fhd", "1080p" -> Quality.FHD
        "hd", "720p" -> Quality.HD
        "sd", "576p", "540p", "480p", "360p" -> Quality.SD
        else -> Quality.UNKNOWN
    }
    /** These addons expose station streams as "tv", not "channel". A dead
     * playlist cannot announce isLive, so classify before opening the decoder.
     * Exclude episode routes and the provider's replay/upcoming markers. */
    fun knownStation(type: String?, addon: String?, title: String, episodic: Boolean): Boolean {
        if (type.equals("channel", true)) return true
        if (!type.equals("tv", true) || episodic) return false
        val provider = addon.orEmpty()
        if (!provider.startsWith("CNCVerse Bridge", true) && !provider.equals("PenguPlay", true)) return false
        val label = title.trim()
        return label.isNotBlank() && listOf("✅", "🎬", "🔜", "⏱", "🔴").none { label.startsWith(it) }
    }

    fun stationCatalog(name: String): Boolean {
        val label = name.lowercase(Locale.ROOT)
        return listOf("channels", "iptv", "jio tv").any { it in label } &&
            listOf("highlight", "upcoming", "event").none { it in label }
    }

    fun identity(title: String): Identity {
        var base = normalized(title).replaceFirst(tvIcon, "").replaceFirst(sourceGroup, "").trim()
        // The report confirms that PenguPlay prefixes these intrinsically Marathi
        // stations with MARATHI: or MARATHI ┃. Strip only for these exact stations.
        val marathiPrefix = Regex("""^marathi\s*[:┃|]\s*""")
        val withoutMarathi = base.replaceFirst(marathiPrefix, "")
        if (withoutMarathi != base && Regex("""^(abp\s+ma(?:jha|za|ajha|jhaa)|saam(?:\s+tv|\s+marathi)?|zee\s+talkies)(?:\s|$)""").containsMatchIn(withoutMarathi)) {
            base = withoutMarathi
        }
        var variant = Quality.UNKNOWN
        while (true) {
            val match = suffix.find(base) ?: break
            val next = quality(match.groupValues[1])
            if (variant == Quality.UNKNOWN || next.ordinal < variant.ordinal) variant = next
            base = base.substring(0, match.range.first).trim()
        }
        // Some Indian feeds put the quality tag before the language: "Star Sports 2 HD Hindi".
        qualityBeforeLanguage.find(base)?.let { marker ->
            val next = quality(marker.groupValues[1])
            if (variant == Quality.UNKNOWN || next.ordinal < variant.ordinal) variant = next
            base = base.substring(0, marker.range.first).trim() + " " + marker.groupValues[2]
        }
        // ENG is a catalog abbreviation, not a distinct edition.
        base = base.replace(Regex("""\beng$"""), "english")
        base = base.replace(Regex("\\s+"), " ").trim()
        // Narrow, station-specific aliases. These are not general fuzzy spelling
        // or language removal rules: other channels keep all edition tokens.
        base = when (base) {
            "saam", "saam marathi", "saam tv marathi" -> "saam tv"
            "zee talkies marathi" -> "zee talkies"
            "abp maza", "abp maajha", "abp majhaa", "abp maza marathi",
            "abp maajha marathi", "abp majhaa marathi", "abp majha marathi" -> "abp majha"
            else -> base
        }
        return Identity(base, variant)
    }
    fun streamQuality(vararg labels: String?): Quality =
        labels.asSequence().filterNotNull().flatMap { qualityPattern.findAll(normalized(it)) }
            .map { quality(it.groupValues[1]) }.maxByOrNull { it.ordinal } ?: Quality.UNKNOWN
    /** A concrete server label takes precedence over a description listing several resolutions. */
    fun primaryStreamQuality(name: String?, quality: String?, title: String?, description: String?): Quality =
        streamQuality(name).takeUnless { it == Quality.UNKNOWN }
            ?: streamQuality(quality).takeUnless { it == Quality.UNKNOWN }
            ?: streamQuality(title, description)
    fun heightQuality(height: Int?): Quality = when {
        height == null || height <= 0 -> Quality.UNKNOWN
        height >= 1800 -> Quality.UHD
        height >= 900 -> Quality.FHD
        height >= 650 -> Quality.HD
        else -> Quality.SD
    }
    fun sameChannel(first: Identity, other: Identity): Boolean =
        first.name.isNotBlank() && first.name == other.name &&
            (first.quality == other.quality || setOf(first.quality, other.quality) == setOf(Quality.UNKNOWN, Quality.SD))
    /** A broader lookup string finds intervening quality tags; matching still checks the full language/name. */
    fun catalogSearch(identity: Identity): String = when (identity.name) {
        "abp majha" -> "abp ma" // both Majha and Maza spellings; exact identity checked later
        "saam tv" -> "saam"
        else -> numberedLanguage.replace(identity.name) { it.groupValues[1] }
    }

    /** Missing/nominal HD labels can refer to the same known HD-family feed; never accept an
     * explicitly SD/HD mismatch or an unknown current resolution based on names alone. */
    fun sameChannelForPlayback(first: Identity, other: Identity, current: Quality): Boolean {
        if (first.name.isBlank() || first.name != other.name) return false
        val hdFamily = setOf(Quality.HD, Quality.FHD)
        if (current in hdFamily && other.quality == Quality.SD && first.quality != Quality.SD) return false
        if (sameChannel(first, other)) return true
        // An unlabelled *catalog* entry can be inspected, but the stream must
        // still advertise the required quality before it is selected.
        return current in hdFamily && first.quality in (hdFamily + Quality.UNKNOWN) &&
            other.quality in (hdFamily + Quality.UNKNOWN)
    }

    fun genericHd(vararg labels: String?): Boolean =
        streamQuality(*labels) == Quality.HD &&
            labels.filterNotNull().none { Regex("""\b720p\b""", RegexOption.IGNORE_CASE).containsMatchIn(normalized(it)) }

    /** A generic HD label can mean 1080p. Its actual first frame must still be FHD. */
    fun replacementQuality(channel: Identity, current: Quality, advertised: Quality, genericHd: Boolean): Boolean =
        compatibleQuality(channel, current, advertised) ||
            (current == Quality.FHD && advertised == Quality.HD && genericHd && channel.quality != Quality.SD)

    /** A station with no explicit quality edition may have an unlabelled Auto stream.
     * Only an exact-name match gets a provisional attempt; the player must verify the
     * original quality from its actual tracks. Explicit SD/HD channel editions never qualify. */
    fun unlabelledProbe(channel: Identity, current: Quality, advertised: Quality): Boolean =
        channel.quality == Quality.UNKNOWN && current != Quality.UNKNOWN && advertised == Quality.UNKNOWN

    fun compatibleQuality(channel: Identity, current: Quality, candidate: Quality): Boolean {
        if (current == Quality.UNKNOWN) return channel.quality == Quality.UNKNOWN || channel.quality == candidate ||
            (channel.quality == Quality.HD && candidate == Quality.FHD)
        if (candidate == Quality.UNKNOWN) return false
        return candidate == current
    }
    /** Fresh throughput below the video bitrate suggests a shared connection bottleneck;
     * it is evidence, not proof that the ISP (rather than the host) is responsible. */
    fun networkConstrained(bandwidthBps: Long, videoBitrateBps: Int, ageMs: Long): Boolean =
        ageMs in 0..15_000 && bandwidthBps > 0 && videoBitrateBps > 0 &&
            bandwidthBps < videoBitrateBps.toLong() * 12 / 10

    fun paidOnly(vararg labels: String?): Boolean = labels.filterNotNull().any { paid.containsMatchIn(it) ||
        normalized(it) in setOf("paid", "paid only", "premium only", "subscription required") }
    fun hash(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

/** Sampled with monotonic time; pauses and disconnected networking reset the window. */
class LiveBufferWindow {
    private var consecutive = 0
    private val samples = ArrayDeque<Boolean>()
    fun sample(buffering: Boolean): Boolean {
        consecutive = if (buffering) consecutive + 1 else 0
        samples.addLast(buffering)
        if (samples.size > 60) samples.removeFirst()
        return consecutive >= 12 || samples.count { it } >= 20 || recurrent
    }
    // Multiple short interruptions are also a degraded stream, even if each recovers.
    val recurrent: Boolean get() {
        val recent = samples.takeLast(45)
        val episodes = recent.indices.count { recent[it] && (it == 0 || !recent[it - 1]) }
        return episodes >= 3 && recent.count { it } >= 8
    }
    fun reset() { consecutive = 0; samples.clear() }
    companion object {
        fun cooldownMs(failures: Int): Long = (10L * (1L shl (failures - 1).coerceIn(0, 3))).coerceAtMost(60L) * 60_000L
    }
}
