package com.nuvio.tv.core.lumora

import com.nuvio.tv.core.lumora.LiveSourcePolicy.Quality
import org.junit.Assert.*
import org.junit.Test

class LiveSourcePolicyTest {
    @Test fun `channel matches are exact and preserve editions`() {
        fun matches(a: String, b: String) = LiveSourcePolicy.sameChannel(LiveSourcePolicy.identity(a), LiveSourcePolicy.identity(b))
        assertTrue(matches("Zee Talkies HD", " ZEE TALKIES [HD] "))
        assertTrue(matches("Zee Talkies", "Zee Talkies SD"))
        assertFalse(matches("Zee Talkies", "Zee Talkies HD"))
        assertFalse(matches("Zee Talkies HD", "Zee Talkies FHD"))
        assertFalse(matches("Zee Talkies HD", "Zee Marathi HD"))
        assertFalse(matches("Star Sports 1 Hindi HD", "Star Sports 1 English HD"))
        assertFalse(matches("Channel +", "Channel"))
        assertFalse(matches("Channel 1", "Channel 10"))
    }
    @Test fun `known quality is never silently downgraded`() {
        val channel = LiveSourcePolicy.identity("Zee Talkies HD")
        assertFalse(LiveSourcePolicy.compatibleQuality(channel, Quality.FHD, Quality.HD))
        assertFalse(LiveSourcePolicy.compatibleQuality(channel, Quality.HD, Quality.UNKNOWN))
        assertTrue(LiveSourcePolicy.compatibleQuality(channel, Quality.HD, Quality.HD))
        assertEquals(Quality.FHD, LiveSourcePolicy.streamQuality("HD", "1080p"))
        assertEquals(Quality.SD, LiveSourcePolicy.heightQuality(576))
    }
    @Test fun `only fresh measured throughput can suggest a network bottleneck`() {
        assertTrue(LiveSourcePolicy.networkConstrained(2_000_000, 4_000_000, 1_000))
        assertFalse(LiveSourcePolicy.networkConstrained(8_000_000, 4_000_000, 1_000))
        assertFalse(LiveSourcePolicy.networkConstrained(2_000_000, 4_000_000, 16_000))
        assertFalse(LiveSourcePolicy.networkConstrained(0, 4_000_000, 1_000))
        assertFalse(LiveSourcePolicy.networkConstrained(2_000_000, -1, 1_000))
    }
    @Test fun `paid only detection is not a quality or channel-name filter`() {
        assertTrue(LiveSourcePolicy.paidOnly("Subscription required"))
        assertTrue(LiveSourcePolicy.paidOnly("Paid server"))
        assertFalse(LiveSourcePolicy.paidOnly("Premium HD channel"))
        assertFalse(LiveSourcePolicy.paidOnly("Free HD"))
    }
    @Test fun `sustained and recurrent buffering are detected`() {
        val window = LiveBufferWindow()
        repeat(11) { assertFalse(window.sample(true)) }
        assertTrue(window.sample(true))
        window.reset()
        repeat(7) { assertFalse(window.sample(true)); assertFalse(window.sample(false)) }
        assertTrue(window.sample(true))
        assertTrue(window.recurrent)
        window.reset()
        repeat(60) { assertFalse(window.sample(false)) }
        assertEquals(600_000L, LiveBufferWindow.cooldownMs(1))
        assertEquals(3_600_000L, LiveBufferWindow.cooldownMs(10))
    }
    @Test fun `shelf order persists moves without duplicates`() {
        val initial = FavouriteShelfOrder(emptyList(), emptyList()).reconcile(listOf("A", "B", "C", "D"))
        assertEquals(listOf("A","B"), initial.first)
        val moved = initial.move("B", -1).transfer("B").reconcile(listOf("A", "B", "C", "D", "E"))
        assertEquals(listOf("A"), moved.first)
        assertEquals(listOf("C","D","B","E"), moved.second)
        assertEquals(listOf("C","B","E"), moved.reconcile(listOf("A","B","C","E")).second)
    }
    @Test fun `saved generic TV channels can be explicitly included without misclassifying series`() {
        assertTrue(belongsOnFavouriteShelf("channel", "one", emptySet()))
        assertTrue(belongsOnFavouriteShelf("CHANNEL", "one", emptySet()))
        assertFalse(belongsOnFavouriteShelf("tv", "two", emptySet()))
        assertTrue(belongsOnFavouriteShelf("tv", "two", setOf("two")))
        assertFalse(belongsOnFavouriteShelf("tv", "other", setOf("two")))
        assertFalse(belongsOnFavouriteShelf("series", "three", setOf("two")))
    }
    @Test fun `temporarily hidden saved channels retain their shelf assignment`() {
        val saved = FavouriteShelfOrder(listOf("A", "B"), listOf("C"))
        val visible = saved.reconcile(listOf("A", "C"))
        val updated = visible.transfer("C").preserveUnavailable(saved, setOf("A", "C"))
        assertEquals(listOf("A", "C", "B"), updated.first)
        assertTrue(updated.second.isEmpty())
    }
    @Test fun `known PenguPlay CRIC group decoration is not a channel identity`() {
        val decorated = LiveSourcePolicy.identity("📺 CRIC || STAR SPORTS 2 HINDI")
        assertEquals("star sports 2 hindi", decorated.name)
        assertTrue(LiveSourcePolicy.sameChannel(decorated, LiveSourcePolicy.identity("Star Sports 2 Hindi")))
        assertFalse(LiveSourcePolicy.sameChannel(decorated, LiveSourcePolicy.identity("Star Sports 2 English")))
        assertFalse(LiveSourcePolicy.sameChannel(decorated, LiveSourcePolicy.identity("Star Sports 1 Hindi")))
        assertFalse(LiveSourcePolicy.sameChannel(decorated, LiveSourcePolicy.identity("Star Sports 2 Hindi HD")))
        assertFalse(LiveSourcePolicy.sameChannel(decorated, LiveSourcePolicy.identity("India || Star Sports 2 Hindi")))
        val explicitHd = LiveSourcePolicy.identity("📺 CRIC || STAR SPORTS 2 HINDI HD")
        assertEquals(Quality.HD, explicitHd.quality)
        assertTrue(LiveSourcePolicy.sameChannel(explicitHd, LiveSourcePolicy.identity("Star Sports 2 Hindi HD")))
    }
    @Test fun `quality before language matches the verified HD family without switching languages`() {
        val playing = LiveSourcePolicy.identity("📺 CRIC || STAR SPORTS 2 HINDI")
        val hd = LiveSourcePolicy.identity("Star Sports 2 HD Hindi")
        val explicit720 = LiveSourcePolicy.identity("Star Sports 2 720p Hindi")
        assertEquals("star sports 2 hindi", hd.name)
        assertEquals(Quality.HD, hd.quality)
        assertEquals("star sports 2", LiveSourcePolicy.catalogSearch(playing))
        assertFalse(LiveSourcePolicy.sameChannel(playing, hd))
        assertTrue(LiveSourcePolicy.sameChannelForPlayback(playing, hd, Quality.FHD))
        assertFalse(LiveSourcePolicy.sameChannelForPlayback(playing, hd, Quality.UNKNOWN))
        assertFalse(LiveSourcePolicy.sameChannelForPlayback(playing, hd, Quality.SD))
        assertFalse(LiveSourcePolicy.sameChannelForPlayback(playing, LiveSourcePolicy.identity("Star Sports 2 HD English"), Quality.FHD))
        assertFalse(LiveSourcePolicy.sameChannelForPlayback(playing, LiveSourcePolicy.identity("Star Sports 1 HD Hindi"), Quality.FHD))
        assertTrue(LiveSourcePolicy.replacementQuality(playing, Quality.FHD, hd.quality, LiveSourcePolicy.genericHd("Star Sports 2 HD Hindi")))
        assertFalse(LiveSourcePolicy.replacementQuality(playing, Quality.FHD, explicit720.quality, LiveSourcePolicy.genericHd("Star Sports 2 720p Hindi")))
        assertFalse(LiveSourcePolicy.replacementQuality(playing, Quality.FHD, Quality.SD, false))
    }
    @Test fun `observed Indian catalog prefixes preserve channel language and quality`() {
        val current = LiveSourcePolicy.identity("📺 CRIC || STAR SPORTS 1 HINDI")
        fun candidate(name: String) = LiveSourcePolicy.sameChannelForPlayback(current, LiveSourcePolicy.identity(name), Quality.FHD)
        assertTrue(candidate("ASIA-IN| STAR SPORTS 1 HINDI FHD"))
        assertTrue(candidate("IN| STAR SPORTS 1 HINDI FHD"))
        assertTrue(candidate("📺 IN | Sport: Star Sports 1 Hindi HD"))
        assertTrue(candidate("📺 SPORTS┃ STAR SPORTS 1 HD HINDI"))
        assertFalse(candidate("UK-IN| STAR SPORTS 1 HINDI FHD"))
        assertFalse(candidate("PK| STAR SPORTS 1 HINDI FHD"))
        assertFalse(candidate("IN| STAR SPORTS 1 FHD"))
        assertFalse(candidate("IN| STAR SPORTS 1 ENGLISH FHD"))
        assertFalse(candidate("IN| STAR SPORTS 2 HINDI FHD"))
        assertFalse(candidate("IN| STAR SPORTS 1 HINDI SD"))
        assertEquals(LiveSourcePolicy.identity("Star Sports 1 English HD"), LiveSourcePolicy.identity("📺 IN | Sport: Star Sports 1 Eng HD"))
        assertEquals(Quality.FHD, LiveSourcePolicy.identity("📺 CRIC || STAR SPORTS 1 HINDI ᶠᴴᴰ").quality)
        assertEquals(Quality.FHD, LiveSourcePolicy.streamQuality("ᶠᴴᴰ"))
    }

    @Test fun `missing resolution in a catalog does not bypass stream quality validation`() {
        val current = LiveSourcePolicy.identity("ASIA-IN| STAR SPORTS 2 FHD")
        val unlabelled = LiveSourcePolicy.identity("📺 WC┃ STAR SPORTS 2")
        assertTrue(LiveSourcePolicy.sameChannelForPlayback(current, unlabelled, Quality.FHD))
        assertFalse(LiveSourcePolicy.replacementQuality(current, Quality.FHD, Quality.UNKNOWN, false))
        assertFalse(LiveSourcePolicy.replacementQuality(current, Quality.FHD, Quality.SD, false))
        assertTrue(LiveSourcePolicy.replacementQuality(current, Quality.FHD, Quality.FHD, false))
        assertFalse(LiveSourcePolicy.sameChannelForPlayback(current,
            LiveSourcePolicy.identity("Star Sports 2 Hindi"), Quality.FHD))
    }

    @Test fun `Marathi station aliases preserve explicit resolution and reject other editions`() {
        fun identity(name: String) = LiveSourcePolicy.identity(name)
        assertEquals(identity("ABP Majha HD"), identity("IN| ABP Maza Marathi HD"))
        assertEquals(identity("Saam TV HD"), identity("Saam Marathi HD"))
        assertEquals(identity("Zee Talkies HD"), identity("Zee Talkies Marathi HD"))
        assertEquals("abp ma", LiveSourcePolicy.catalogSearch(identity("ABP Maza")))
        assertEquals("saam", LiveSourcePolicy.catalogSearch(identity("Saam TV")))
        assertFalse(LiveSourcePolicy.sameChannel(identity("Zee Talkies HD"), identity("Zee Talkies SD")))
        assertFalse(LiveSourcePolicy.sameChannel(identity("ABP Majha"), identity("ABP News")))
        assertFalse(LiveSourcePolicy.sameChannel(identity("Saam TV"), identity("Saam TV English")))
    }

    @Test fun `unlabelled automatic streams need runtime verification and no explicit edition`() {
        assertTrue(LiveSourcePolicy.unlabelledProbe(LiveSourcePolicy.identity("ABP Majha"), Quality.SD, Quality.UNKNOWN))
        assertFalse(LiveSourcePolicy.unlabelledProbe(LiveSourcePolicy.identity("Zee Talkies HD"), Quality.FHD, Quality.UNKNOWN))
        assertFalse(LiveSourcePolicy.unlabelledProbe(LiveSourcePolicy.identity("Saam TV"), Quality.FHD, Quality.SD))
        assertFalse(LiveSourcePolicy.unlabelledProbe(LiveSourcePolicy.identity("Saam TV"), Quality.UNKNOWN, Quality.UNKNOWN))
    }

    @Test fun `actual server label takes precedence over general description`() {
        assertEquals(Quality.HD, LiveSourcePolicy.primaryStreamQuality("PenguPlay 720p", "FHD", "1080p", "HD FHD"))
        assertEquals(Quality.FHD, LiveSourcePolicy.primaryStreamQuality("Auto", "1080p", null, null))
        assertEquals(Quality.UNKNOWN, LiveSourcePolicy.primaryStreamQuality("Auto", null, null, null))
    }

    @Test fun `dead TV station is known before playback starts`() {
        assertTrue(LiveSourcePolicy.knownStation("tv", "CNCVerse Bridge · Indian content", "Zee Talkies", false))
        assertTrue(LiveSourcePolicy.knownStation("tv", "PenguPlay", "📺 IN: ZEE TALKIES", false))
        assertFalse(LiveSourcePolicy.knownStation("tv", "CNCVerse Bridge · Indian content", "✅ Argentina vs Spain", false))
        assertFalse(LiveSourcePolicy.knownStation("tv", "PenguPlay", "Episode 1", true))
        assertFalse(LiveSourcePolicy.knownStation("tv", "Other addon", "TV series", false))
    }

    @Test fun `unknown startup resolution can choose a stream for an unlabelled station`() {
        val original = LiveSourcePolicy.identity("Zee Talkies")
        assertTrue(LiveSourcePolicy.compatibleQuality(original, Quality.UNKNOWN, Quality.FHD))
        assertFalse(LiveSourcePolicy.sameChannelForPlayback(original, LiveSourcePolicy.identity("Zee Talkies HD"), Quality.UNKNOWN))
        assertFalse(LiveSourcePolicy.compatibleQuality(LiveSourcePolicy.identity("Zee Talkies HD"), Quality.UNKNOWN, Quality.SD))
    }
    @Test fun `live reserve has a bounded memory budget on low RAM televisions`() {
        val low = LiveReservePolicy.config(true, 24)
        assertEquals(24, low.targetMb)
        assertEquals(60_000L, low.targetOffsetMs)
        assertEquals(120_000, low.maxBufferMs)
        assertEquals(32, LiveReservePolicy.config(true, 200).targetMb)
        assertEquals(64, LiveReservePolicy.config(false, 200).targetMb)
    }

    @Test fun `live offset adapts to rolling manifest history`() {
        assertEquals(12_000L, LiveReservePolicy.safeOffset(0, 60_000))
        assertEquals(9_000L, LiveReservePolicy.safeOffset(18_000, 60_000))
        assertEquals(40_000L, LiveReservePolicy.safeOffset(60_000, 90_000))
        assertEquals(60_000L, LiveReservePolicy.safeOffset(120_000, 60_000))
    }

    @Test fun `unreported video bitrate has a conservative fallback`() {
        assertEquals(5_000_000, LiveReservePolicy.bandwidthBudget(null, 1080))
        assertEquals(3_000_000, LiveReservePolicy.bandwidthBudget(-1, 720))
        assertEquals(2_000_000, LiveReservePolicy.bandwidthBudget(2_000_000, 1080))
        assertEquals(null, LiveReservePolicy.bandwidthBudget(null, null))
        assertTrue(LiveReservePolicy.canWarmStandby(20_000, 16_000_000,
            LiveReservePolicy.bandwidthBudget(null, 1080)!!, 1000))
    }

    @Test fun `standby prefetch never competes with a weak or empty active buffer`() {
        assertTrue(LiveReservePolicy.canWarmStandby(20_000, 12_000_000, 3_000_000, 1000))
        assertFalse(LiveReservePolicy.canWarmStandby(8_000, 12_000_000, 3_000_000, 1000))
        assertFalse(LiveReservePolicy.canWarmStandby(20_000, 4_000_000, 3_000_000, 1000))
        assertFalse(LiveReservePolicy.canWarmStandby(20_000, 12_000_000, 3_000_000, 20_000))
        assertTrue(LiveReservePolicy.shouldPreempt(3000, 5, true, 10_000, false))
        assertFalse(LiveReservePolicy.shouldPreempt(3000, 2, true, 10_000, false))
        assertFalse(LiveReservePolicy.shouldPreempt(3000, 5, true, 30_000, false))
        assertFalse(LiveReservePolicy.shouldPreempt(3000, 5, true, 10_000, true))
    }

    @Test fun `PenguPlay Marathi prefix matches only the correct Marathi stations and variants`() {
        assertEquals(LiveSourcePolicy.identity("ABP Majha"), LiveSourcePolicy.identity("📺 MARATHI: ABP MAJHA"))
        assertEquals(LiveSourcePolicy.identity("Zee Talkies HD"), LiveSourcePolicy.identity("📺 MARATHI ┃ ZEE TALKIES HD"))
        assertEquals(LiveSourcePolicy.identity("Saam TV HD"), LiveSourcePolicy.identity("📺 MARATHI ┃ SAAM MARATHI HD"))
        assertFalse(LiveSourcePolicy.sameChannel(LiveSourcePolicy.identity("ABP Majha"), LiveSourcePolicy.identity("📺 HINDI┃ ABP NEWS")))
        assertFalse(LiveSourcePolicy.sameChannel(LiveSourcePolicy.identity("Zee Talkies"), LiveSourcePolicy.identity("📺 MARATHI ┃ ZEE TALKIES HD")))
    }

}
