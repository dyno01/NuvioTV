package com.nuvio.tv.core.lumora

/** The reserve is bounded by manifest history and compressed sample memory. */
object LiveReservePolicy {
    data class Config(val targetOffsetMs: Long, val minBufferMs: Int, val maxBufferMs: Int, val targetMb: Int)
    fun config(lowRam: Boolean, budgetMb: Int): Config = Config(
        targetOffsetMs = if (lowRam) 60_000L else 90_000L,
        minBufferMs = 60_000,
        maxBufferMs = 120_000,
        targetMb = minOf(budgetMb, if (lowRam) 32 else 64).coerceAtLeast(1)
    )
}
