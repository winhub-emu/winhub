package com.winhub.hernandez.ui.screens

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.winhub.hernandez.steamclient.SteamClientSettings

/** CronosDeck / Steam client options reachable from Deck Home. */
@Composable
internal fun DeckSteamSettingsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var resolution by remember { mutableStateOf(SteamClientSettings.resolution(context)) }
    var offline by remember { mutableStateOf(SteamClientSettings.offline(context)) }
    DeckConfigDialog(
        title = "Steam settings",
        subtitle = "Used the next time CronosDeck opens Steam",
        onDismiss = onDismiss,
        compact = true,
    ) {
        DeckChoiceRow(
            label = "Resolution",
            hint = "Size Steam boots at",
            options = SteamClientSettings.RESOLUTIONS,
            selected = resolution,
            onPick = {
                resolution = it
                SteamClientSettings.setResolution(context, it)
            },
        )
        DeckRow(label = "Offline mode", hint = "Start Steam without connecting to Steam servers") {
            DeckToggle(offline) {
                offline = it
                SteamClientSettings.setOffline(context, it)
            }
        }
        Spacer(Modifier.height(10.dp))
        DeckButtonRow(onDismiss = onDismiss, confirmLabel = "Done", onConfirm = onDismiss)
    }
}
