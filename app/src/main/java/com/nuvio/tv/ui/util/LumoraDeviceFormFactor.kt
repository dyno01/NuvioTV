package com.nuvio.tv.ui.util

import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext

/** System form factor, never inferred from width, orientation, or font scale. */
fun isTelevisionDevice(uiMode: Int, leanback: Boolean, television: Boolean): Boolean =
    (uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION ||
        leanback || television

@Composable
fun isLumoraTelevision(): Boolean {
    val context = LocalContext.current
    val mode = LocalConfiguration.current.uiMode
    val features = remember(context) {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) to
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
    }
    return isTelevisionDevice(mode, features.first, features.second)
}
