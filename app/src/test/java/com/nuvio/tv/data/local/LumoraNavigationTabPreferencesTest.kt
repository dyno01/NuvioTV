package com.nuvio.tv.data.local

import org.junit.Assert.assertEquals
import org.junit.Test

class LumoraNavigationTabPreferencesTest {
    @Test fun normalizesUnknownAndDuplicateRoutes() {
        assertEquals(listOf("library", "home", "discover", "search", "calendar", "settings"),
            NavigationTabPreferences.normalize(listOf("library", "invalid", "library", "home")))
    }
    @Test fun keepsConfiguredOrderWithHiddenRoutesRemoved() {
        val prefs = NavigationTabPreferences(listOf("settings", "calendar", "home", "discover", "search", "library"))
        assertEquals(listOf("settings", "home", "search", "library"), prefs.visibleRoutes(false, false))
    }
    @Test fun fallsBackToHomeWhenLaunchTabIsHidden() {
        val prefs = NavigationTabPreferences(launchRoute = "calendar")
        assertEquals("home", prefs.resolvedLaunchRoute(prefs.visibleRoutes(true, false)))
        assertEquals("calendar", prefs.resolvedLaunchRoute(prefs.visibleRoutes(true, true)))
    }
    @Test fun invalidLaunchRouteFallsBackToHome() {
        val prefs = NavigationTabPreferences(launchRoute = "invalid")
        assertEquals("home", prefs.resolvedLaunchRoute(prefs.visibleRoutes(true, true)))
    }
}
