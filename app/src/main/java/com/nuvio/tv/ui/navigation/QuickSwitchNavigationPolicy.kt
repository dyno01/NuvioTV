package com.nuvio.tv.ui.navigation

/** Drop only the old playback chain, not the user's Library/Home/Search history. */
internal fun quickSwitchPopUpRoute(routes: List<String>): String {
    val playerIndex = routes.indexOfLast { it == Screen.Player.route }
    if (playerIndex < 0) return Screen.Player.route
    var index = playerIndex - 1
    if (routes.getOrNull(index) == Screen.Stream.route) index--
    if (routes.getOrNull(index) == Screen.Detail.route) return Screen.Detail.route
    return if (routes.getOrNull(playerIndex - 1) == Screen.Stream.route) Screen.Stream.route
        else Screen.Player.route
}
