package com.nuvio.tv.core.lumora

/** The reserve is bounded by manifest history and compressed sample memory. */
object LiveReservePolicy {
    const val INITIAL_OFFSET_MS = 12_000L
    /** Stay away from both the expired edge and the newest incomplete segment. */
    fun safeOffset(windowMs: Long, requestedMs: Long): Long =
        if (windowMs <= 0L) INITIAL_OFFSET_MS
        else minOf(requestedMs, (windowMs / 2).coerceAtLeast(1L))

    fun canWarmStandby(reserveMs: Long, bandwidthBps: Long, videoBitrateBps: Int, estimateAgeMs: Long): Boolean =
        reserveMs >= 12_000L && videoBitrateBps > 0 && estimateAgeMs in 0..15_000L &&
            bandwidthBps >= maxOf(6_000_000L, videoBitrateBps * 3L)

    fun shouldPreempt(reserveMs: Long, fallingSamples: Int, hadUsefulReserve: Boolean,
                      standbyAgeMs: Long, networkConstrained: Boolean): Boolean =
        hadUsefulReserve && reserveMs in 1_000L..4_000L && fallingSamples >= 5 &&
            standbyAgeMs in 0..24_999L && !networkConstrained

    data class Config(val targetOffsetMs: Long, val minBufferMs: Int, val maxBufferMs: Int, val targetMb: Int)
    fun config(lowRam: Boolean, budgetMb: Int): Config = Config(
        targetOffsetMs = if (lowRam) 60_000L else 90_000L,
        minBufferMs = 60_000,
        maxBufferMs = 120_000,
        targetMb = minOf(budgetMb, if (lowRam) 32 else 64).coerceAtLeast(1)
    )
}
