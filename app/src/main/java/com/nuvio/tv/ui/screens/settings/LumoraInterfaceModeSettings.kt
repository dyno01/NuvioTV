package com.nuvio.tv.ui.screens.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import androidx.tv.material3.MaterialTheme
import com.nuvio.tv.ui.util.LumoraInterfaceMode
import com.nuvio.tv.ui.util.isLumoraTelevision

@Composable
internal fun LumoraInterfaceModeSettings() {
    val context = LocalContext.current
    val mode = remember(context) { LumoraInterfaceMode.read(context) }
    val television = isLumoraTelevision()
    SettingsGroupCard(title = "Interface mode") {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Detected device: " + if (television) "TV" else "Phone / tablet",
                style = MaterialTheme.typography.bodySmall)
            Text("Choose navigation style. Touch and remote input are independent of this choice.",
                style = MaterialTheme.typography.bodySmall)
            for (option in LumoraInterfaceMode.entries) {
                SettingsActionRow(
                    title = option.label,
                    subtitle = when (option) {
                        LumoraInterfaceMode.AUTO -> "Follow Android device detection"
                        LumoraInterfaceMode.MOBILE -> "Touch-first bottom navigation"
                        LumoraInterfaceMode.TV -> "TV sidebar and focus-based navigation"
                    },
                    value = if (option == mode) "Selected" else null,
                    onClick = {
                        if (!LumoraInterfaceMode.select(context, option)) {
                            Toast.makeText(context, "Saved. Reopen the app to apply.", Toast.LENGTH_SHORT).show()
                        }
                    }
                )
            }
        }
    }
}
