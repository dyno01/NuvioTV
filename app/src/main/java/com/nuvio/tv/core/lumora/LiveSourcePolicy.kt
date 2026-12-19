package com.nuvio.tv.core.lumora

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/** Exact names, including language/region/edition, are intentional. Never fuzzy-match channels. */
object LiveSourcePolicy {
    enum class Quality { SD, HD, FHD, UHD, UNKNOWN }
    data class Identity(val name: String, val quality: Quality)
    private val suffix = Regex("""(?:[\s(\[|_-]+)(ultra\s*hd|full\s*hd|fhd|uhd|4k|2160p|1080p|720p|576p|540p|480p|360p|hd|sd)[\s)\]]*$""", RegexOption.IGNORE_CASE)
    // Observed in PenguPlay: CRIC is a source-group label, not part of the channel name.
    // Do not strip arbitrary prefixes: language/region/edition can identify different channels.
    private val cricGroup = Regex("""^(?:📺\s*)?cric\s*\|\|\s*""", RegexOption.IGNORE_CASE)
    private val tvIcon = Regex("""^📺\s*""")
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
    fun identity(title: String): Identity {
        var base = normalized(title).replaceFirst(cricGroup, "").replaceFirst(tvIcon, "").trim()
        var variant = Quality.UNKNOWN
        while (true) {
            val match = suffix.find(base) ?: break
            val next = quality(match.groupValues[1])
            if (variant == Quality.UNKNOWN || next.ordinal < variant.ordinal) variant = next
            base = base.substring(0, match.range.first).trim()
        }
        return Identity(base.replace(Regex("\\s+"), " ").trim(), variant)
    }
    fun streamQuality(vararg labels: String?): Quality =
        labels.asSequence().filterNotNull().flatMap { qualityPattern.findAll(it) }
            .map { quality(it.groupValues[1]) }.maxByOrNull { it.ordinal } ?: Quality.UNKNOWN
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
    fun compatibleQuality(channel: Identity, current: Quality, candidate: Quality): Boolean {
        if (current == Quality.UNKNOWN) return candidate == Quality.UNKNOWN || (candidate == Quality.SD && channel.quality == Quality.UNKNOWN) || channel.quality == candidate ||
            (channel.quality == Quality.HD && candidate == Quality.FHD)
        if (candidate == Quality.UNKNOWN) return false
        return candidate == current
    }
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
        return consecutive >= 12 || samples.count { it } >= 20
    }
    fun reset() { consecutive = 0; samples.clear() }
    companion object {
        fun cooldownMs(failures: Int): Long = (10L * (1L shl (failures - 1).coerceIn(0, 3))).coerceAtMost(60L) * 60_000L
    }
}
