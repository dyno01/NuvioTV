package com.nuvio.tv.core.diagnostics

/** Keep low-memory TV artwork work bounded without changing playback buffering. */
internal data class LumoraMemoryPolicy(
    val constrained: Boolean,
    val requests: Int,
    val requestsPerHost: Int,
    val decoders: Int,
    private val cacheRatio: Double,
    private val cacheCapMb: Long
) {
    fun cacheBytes(heapBytes: Long): Long =
        (heapBytes * cacheRatio).toLong().coerceAtMost(cacheCapMb * 1024L * 1024L).coerceAtLeast(1L)

    companion object {
        fun forDevice(totalRamMb: Long, lowRam: Boolean): LumoraMemoryPolicy = when {
            lowRam || totalRamMb <= 2048L -> LumoraMemoryPolicy(true, 8, 4, 2, 0.08, 24)
            totalRamMb <= 3072L -> LumoraMemoryPolicy(false, 16, 8, 3, 0.15, 48)
            else -> LumoraMemoryPolicy(false, 32, 16, 4, 0.25, 128)
        }
    }
}
