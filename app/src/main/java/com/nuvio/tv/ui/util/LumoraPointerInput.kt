package com.nuvio.tv.ui.util

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Add pointer gestures to key-driven TV components without adding another focus target.
 * The detector respects consumed child gestures and cancellation by scrolling.
 * Existing D-pad key handlers and accessibility semantics remain in place.
 */
@Composable
fun Modifier.lumoraPointerClick(
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit
): Modifier {
    val latestClick by rememberUpdatedState(onClick)
    val latestLongClick by rememberUpdatedState(onLongClick)
    return if (enabled) pointerInput(onLongClick != null) {
        detectTapGestures(
            onTap = { latestClick() },
            onLongPress = if (onLongClick != null) { _ -> latestLongClick?.invoke() } else null
        )
    } else this
}
