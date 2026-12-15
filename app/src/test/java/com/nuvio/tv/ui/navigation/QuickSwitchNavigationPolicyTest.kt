package com.nuvio.tv.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class QuickSwitchNavigationPolicyTest {
    @Test fun autoplayReplacesPreviousDetailAndPlayer() {
        assertEquals(Screen.Detail.route, quickSwitchPopUpRoute(listOf("home", "library", Screen.Detail.route, Screen.Player.route)))
    }

    @Test fun manualPlaybackReplacesDetailStreamAndPlayer() {
        assertEquals(Screen.Detail.route, quickSwitchPopUpRoute(listOf("home", Screen.Detail.route, Screen.Stream.route, Screen.Player.route)))
    }

    @Test fun directStreamPreservesLibraryHistory() {
        assertEquals(Screen.Stream.route, quickSwitchPopUpRoute(listOf("home", "library", Screen.Stream.route, Screen.Player.route)))
        assertEquals(Screen.Player.route, quickSwitchPopUpRoute(listOf("home", Screen.Player.route)))
    }

    @Test fun selectedChannelHasDistinctRoute() {
        val first = Screen.Detail.createRoute("channel:1", "tv", playOnLoad = true)
        val second = Screen.Detail.createRoute("channel:2", "tv", playOnLoad = true)
        assertNotEquals(first, second)
    }
}
