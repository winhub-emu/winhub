package com.winhub.hernandez.steamclient

import android.app.Activity
import android.media.AudioManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrightnessMedium
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.winhub.hernandez.ui.consoleFocus
import com.winhub.hernandez.ui.screens.DeckPalette
import com.winhub.hernandez.ui.screens.deckDialogNav

private val SteamMenuScheme get() = darkColorScheme(
    primary = DeckPalette.primary,
    onPrimary = DeckPalette.onPrimary,
    background = DeckPalette.background,
    onBackground = DeckPalette.onBackground,
    surface = DeckPalette.surface,
    onSurface = DeckPalette.onBackground,
    surfaceVariant = DeckPalette.surfaceVariant,
    onSurfaceVariant = DeckPalette.onSurfaceVariant,
    outline = DeckPalette.line,
)

/** The in-game menu for the Steam client screen: device controls and Steam's own menus. */
@Composable
fun SteamClientMenu(
    touchControls: Boolean,
    onTouchControls: (Boolean) -> Unit,
    onSteamMenu: () -> Unit,
    onQuickAccess: () -> Unit,
    onMinimize: () -> Unit,
    onExit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val audio = remember { context.getSystemService(AudioManager::class.java) }
    val maxVolume = remember { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }
    var volume by remember { mutableIntStateOf(audio.getStreamVolume(AudioManager.STREAM_MUSIC)) }
    val window = (context as? Activity)?.window
    var brightness by remember {
        mutableFloatStateOf(window?.attributes?.screenBrightness?.takeIf { it >= 0f } ?: 0.6f)
    }
    MaterialTheme(colorScheme = SteamMenuScheme) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.55f))
                .pointerInput(Unit) { detectTapGestures { onDismiss() } },
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth(0.92f)
                    .widthIn(max = 460.dp)
                    .clip(DeckPalette.groupShape)
                    .background(DeckPalette.surface)
                    .border(1.dp, DeckPalette.line, DeckPalette.groupShape)
                    .pointerInput(Unit) { detectTapGestures {} }
                    .deckDialogNav(onDismiss)
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("In-game menu", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Text("B  Back", color = DeckPalette.onSurfaceVariant, fontSize = 12.sp)
                }
                LevelRow(
                    label = "Volume",
                    icon = Icons.Filled.VolumeUp,
                    level = volume / maxVolume.toFloat(),
                    onMinus = {
                        volume = (volume - 1).coerceAtLeast(0)
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
                    },
                    onPlus = {
                        volume = (volume + 1).coerceAtMost(maxVolume)
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
                    },
                )
                LevelRow(
                    label = "Brightness",
                    icon = Icons.Filled.BrightnessMedium,
                    level = brightness,
                    onMinus = { brightness = (brightness - 0.1f).coerceAtLeast(0.05f); applyWindowBrightness(window, brightness) },
                    onPlus = { brightness = (brightness + 0.1f).coerceAtMost(1f); applyWindowBrightness(window, brightness) },
                )
                ToggleRow("Touch controls", Icons.Filled.SportsEsports, touchControls) { onTouchControls(it) }
                ActionRow("Steam menu", Icons.Filled.Settings) { onDismiss(); onSteamMenu() }
                ActionRow("Quick access", Icons.Filled.Star) { onDismiss(); onQuickAccess() }
                ActionRow("Minimize", Icons.Filled.Menu) { onDismiss(); onMinimize() }
                ActionRow("Close", Icons.Filled.Close, accent = DeckPalette.error, onClick = onDismiss)
                ActionRow("Exit Steam", Icons.Filled.Close, accent = DeckPalette.error) { onDismiss(); onExit() }
            }
        }
    }
}

private fun applyWindowBrightness(window: android.view.Window?, value: Float) {
    window ?: return
    window.attributes = window.attributes.also { it.screenBrightness = value }
}

@Composable
private fun rowModifier(onClick: () -> Unit): Modifier {
    val shape = RoundedCornerShape(12.dp)
    return Modifier
        .fillMaxWidth()
        .heightIn(min = 48.dp)
        .consoleFocus(shape, 1.02f)
        .clip(shape)
        .background(DeckPalette.surfaceVariant)
        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
        .padding(horizontal = 14.dp)
}

@Composable
private fun ActionRow(label: String, icon: ImageVector, accent: Color = Color.Unspecified, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = rowModifier(onClick),
    ) {
        Icon(icon, contentDescription = null, tint = if (accent != Color.Unspecified) accent else DeckPalette.primary, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(12.dp))
        Text(label, color = if (accent != Color.Unspecified) accent else Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun ToggleRow(label: String, icon: ImageVector, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = rowModifier { onChange(!checked) },
    ) {
        Icon(icon, contentDescription = null, tint = DeckPalette.primary, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(12.dp))
        Text(label, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        Text(if (checked) "On" else "Off", color = if (checked) DeckPalette.primary else DeckPalette.onSurfaceVariant, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun LevelRow(label: String, icon: ImageVector, level: Float, onMinus: () -> Unit, onPlus: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(shape)
            .background(DeckPalette.surfaceVariant)
            .padding(horizontal = 14.dp),
    ) {
        Icon(icon, contentDescription = null, tint = DeckPalette.primary, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(12.dp))
        Text(label, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(96.dp))
        StepButton("-", onMinus)
        LinearProgressIndicator(
            progress = level.coerceIn(0f, 1f),
            color = DeckPalette.primary,
            trackColor = DeckPalette.line,
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
        )
        StepButton("+", onPlus)
    }
}

@Composable
private fun StepButton(label: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(44.dp)
            .consoleFocus(shape, 1.06f)
            .clip(shape)
            .border(1.dp, DeckPalette.line, shape)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick),
    ) {
        Text(label, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
    }
}
