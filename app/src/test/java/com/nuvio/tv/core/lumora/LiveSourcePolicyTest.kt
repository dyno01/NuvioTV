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
        repeat(19) { assertFalse(window.sample(true)); assertFalse(window.sample(false)) }
        assertTrue(window.sample(true))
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
}
