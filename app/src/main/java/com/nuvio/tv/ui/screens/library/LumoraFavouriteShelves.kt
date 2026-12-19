package com.nuvio.tv.ui.screens.library

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.*
import coil3.compose.AsyncImage
import com.nuvio.tv.core.lumora.FavouriteShelfOrder
import com.nuvio.tv.core.lumora.LiveSourcePolicy
import com.nuvio.tv.domain.model.LibraryEntry
import org.json.JSONArray
import kotlinx.coroutines.delay
import com.nuvio.tv.data.local.LumoraLiveHealth
import com.nuvio.tv.ui.theme.NuvioTheme

internal fun LibraryEntry.shelfKey() = LiveSourcePolicy.hash("$type|$id|${addonBaseUrl.orEmpty()}")
internal fun readFavouriteShelfKeys(raw: String?): List<String> = runCatching {
    val array = JSONArray(raw ?: "[]")
    List(array.length()) { array.getString(it) }
}.getOrDefault(emptyList())

@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun LumoraFavouriteShelves(
    channels: List<LibraryEntry>,
    candidateItems: List<LibraryEntry>,
    manuallyAdded: Set<String>,
    onToggleMembership: (LibraryEntry) -> Unit,
    profileId: Int,
    onPlay: (LibraryEntry) -> Unit,
    onOptions: (LibraryEntry) -> Unit
) {
    val context = LocalContext.current
    val prefs = remember(context, profileId) { context.getSharedPreferences("lumora_shelves_$profileId", Context.MODE_PRIVATE) }
    var stored by remember(prefs) { mutableStateOf(FavouriteShelfOrder(readFavouriteShelfKeys(prefs.getString("first", null)), readFavouriteShelfKeys(prefs.getString("second", null)))) }
    val byKey = remember(channels) { channels.associateBy { it.shelfKey() } }
    val order = remember(stored, byKey) { stored.reconcile(byKey.keys.toList()) }
    var firstName by remember(prefs) { mutableStateOf(prefs.getString("first_name", "Favourites") ?: "Favourites") }
    var secondName by remember(prefs) { mutableStateOf(prefs.getString("second_name", "More favourites") ?: "More favourites") }
    var gridMode by remember(prefs) { mutableStateOf(prefs.getBoolean("grid_mode", false)) }
    var editing by rememberSaveable(profileId) { mutableStateOf(false) }
    var adding by rememberSaveable(profileId) { mutableStateOf(false) }
    var picked by rememberSaveable(profileId) { mutableStateOf<String?>(null) }
    var focused by remember(profileId) { mutableStateOf<String?>(null) }
    fun persist(newOrder: FavouriteShelfOrder) {
        // Retain temporarily unavailable entries, e.g. while a tracking library reloads.
        val preserved = newOrder.preserveUnavailable(stored, byKey.keys)
        stored = preserved
        prefs.edit().putString("first", JSONArray(preserved.first).toString())
            .putString("second", JSONArray(preserved.second).toString()).apply()
    }
    LaunchedEffect(order, prefs) { if (channels.isNotEmpty() && order != stored) persist(order) }
    val featured = focused?.let { byKey[it] } ?: order.first.firstOrNull()?.let { byKey[it] } ?: channels.firstOrNull()
    val accent = Color(0xFFB9A3FF)
    val health = remember(context, profileId) { LumoraLiveHealth(context, profileId) }
    var healthSummary by remember(health) { mutableStateOf(health.summary()) }
    LaunchedEffect(health, channels.isNotEmpty()) {
        if (channels.isNotEmpty()) while (true) { healthSummary = health.summary(); delay(15_000) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Favourite channels", style = MaterialTheme.typography.headlineSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!editing && channels.isNotEmpty()) Button(onClick = {
                    gridMode = !gridMode
                    prefs.edit().putBoolean("grid_mode", gridMode).apply()
                }) { Text(if (gridMode) "Shelves" else "Grid view") }
                Button(onClick = {
                    editing = !editing
                    adding = editing && channels.isEmpty()
                    picked = null
                }) { Text(if (editing) "Done" else "Reorder") }
            }
        }
        if (!editing && channels.isEmpty()) {
            Text("No channels in your shelves yet. Choose Reorder to add saved TV channels.",
                style = MaterialTheme.typography.bodySmall, color = Color(0xFFAAA5B6))
        }
        if (!editing && healthSummary.first > 0) {
            Text("${healthSummary.first} live sources monitored · ${healthSummary.second} cooling down",
                style = MaterialTheme.typography.labelMedium, color = Color(0xFFAAA5B6))
        }
        if (featured != null && !editing) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
                    .background(Brush.horizontalGradient(listOf(Color(0xFF30224C), Color(0xFF171520))))
                    .padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                Box(Modifier.size(width = 124.dp, height = 70.dp).clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF242130)), contentAlignment = Alignment.Center) {
                    ChannelArtwork(featured, Modifier.fillMaxSize().padding(8.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("LIVE TV", style = MaterialTheme.typography.labelSmall, color = accent)
                    Text(featured.name, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Color.White)
                    Text("${channels.size} saved channels", style = MaterialTheme.typography.bodySmall, color = Color(0xFFC0B9CE))
                }
                Button(onClick = { onPlay(featured) }) { Text("Play") }
            }
        }
        if (editing) {
            Text("Select a channel, then move it left, right, or to the other row.", style = MaterialTheme.typography.bodySmall)
            Button(onClick = { adding = !adding }) { Text(if (adding) "Hide saved items" else "Add or remove saved channels") }
            if (adding) {
                Text("Select saved items that are live channels. This does not remove anything from your library.",
                    style = MaterialTheme.typography.bodySmall, color = Color(0xFFAAA5B6))
                if (candidateItems.isEmpty()) {
                    Text("Save a channel from an addon in your library first.", style = MaterialTheme.typography.bodySmall)
                } else {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp),
                        contentPadding = PaddingValues(vertical = 6.dp, horizontal = 3.dp)) {
                        items(candidateItems.distinctBy { it.shelfKey() }, key = { it.shelfKey() }) { item ->
                            val included = item.shelfKey() in manuallyAdded
                            FavouriteChannelTile(
                                channel = item, selected = included, accent = accent,
                                onClick = {
                                    onToggleMembership(item)
                                    picked = if (included) null else item.shelfKey()
                                },
                                onLongClick = {},
                                onFocused = {},
                                statusLabel = if (included) "Added · select to remove" else "Add to shelves"
                            )
                        }
                    }
                }
            }
            val selected = picked?.takeIf { it in byKey }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(selected?.let { byKey[it]?.name } ?: "No channel selected", modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Button(enabled = selected != null, onClick = { selected?.let { persist(order.move(it, -1)) } }) { Text("←") }
                Button(enabled = selected != null, onClick = { selected?.let { persist(order.move(it, 1)) } }) { Text("→") }
                Button(enabled = selected != null, onClick = { selected?.let { persist(order.transfer(it)) } }) { Text("Move to other row") }
            }
        }
        if (channels.isNotEmpty() || editing) for ((index, keys) in listOf(order.first, order.second).withIndex()) {
            val name = if (index == 0) firstName else secondName
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                if (editing) {
                    BasicTextField(
                        value = name,
                        onValueChange = { value ->
                            if (value.length <= 36) {
                                if (index == 0) firstName = value else secondName = value
                                prefs.edit().putString(if (index == 0) "first_name" else "second_name", value).apply()
                            }
                        },
                        singleLine = true, textStyle = TextStyle(color = Color.White, fontSize = MaterialTheme.typography.titleMedium.fontSize),
                        cursorBrush = SolidColor(accent),
                        modifier = Modifier.weight(1f).background(Color(0xFF302A40), RoundedCornerShape(8.dp)).padding(10.dp)
                    )
                } else Text(name.ifBlank { if (index == 0) "Favourites" else "More favourites" }, style = MaterialTheme.typography.titleMedium)
                Text("${keys.size}", color = Color(0xFFAAA5B6), style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(start = 12.dp))
            }
            if (keys.isEmpty()) {
                Text("Move saved channels here", color = Color(0xFFAAA5B6), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 12.dp))
            } else {
                val renderTile: @Composable (String) -> Unit = { channelKey ->
                    byKey[channelKey]?.let { channel ->
                        FavouriteChannelTile(
                            channel = channel,
                            selected = editing && picked == channelKey,
                            accent = accent,
                            onClick = { if (editing) picked = channelKey else onPlay(channel) },
                            onLongClick = { if (editing) picked = channelKey else onOptions(channel) },
                            onFocused = { focused = channelKey }
                        )
                    }
                }
                if (gridMode && !editing) {
                    // Limit composed cards on low-memory TVs. Each group has its
                    // own expandable grid and shares its saved shelf ordering.
                    var limit by remember(profileId, index) { mutableStateOf(24) }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp, horizontal = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        keys.take(limit).forEach { channelKey ->
                            key(channelKey) { renderTile(channelKey) }
                        }
                    }
                    if (keys.size > limit) {
                        Button(onClick = { limit += 24 }) { Text("Show more (${keys.size - limit})") }
                    }
                } else {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp),
                        contentPadding = PaddingValues(vertical = 6.dp, horizontal = 3.dp)) {
                        items(keys, key = { it }) { channelKey -> renderTile(channelKey) }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun FavouriteChannelTile(
    channel: LibraryEntry,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onFocused: () -> Unit,
    statusLabel: String? = null
) {
    Surface(
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = Modifier.width(146.dp).onFocusChanged { if (it.isFocused) onFocused() },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(14.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) Color(0xFF463668) else Color(0xFF211E2B),
            focusedContainerColor = Color(0xFF302A3C),
            contentColor = Color.White, focusedContentColor = Color.White
        ),
        border = ClickableSurfaceDefaults.border(
            border = Border(BorderStroke(if (selected) 2.dp else 1.dp, if (selected) accent else Color(0xFF34303E)), shape = RoundedCornerShape(14.dp)),
            focusedBorder = Border(NuvioTheme.focusRing.premiumBorder(2.5.dp), shape = RoundedCornerShape(14.dp))
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.035f)
    ) {
        Column(Modifier.padding(9.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Box(Modifier.fillMaxWidth().height(67.dp).clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF34313E)), contentAlignment = Alignment.Center) {
                ChannelArtwork(channel, Modifier.fillMaxSize().padding(5.dp))
            }
            Text(channel.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
            val quality = LiveSourcePolicy.identity(channel.name).quality
            Text(statusLabel ?: if (quality == LiveSourcePolicy.Quality.UNKNOWN) "LIVE" else quality.name,
                color = accent, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun ChannelArtwork(channel: LibraryEntry, modifier: Modifier) {
    val image = channel.logo ?: channel.landscapePoster ?: channel.poster
    var loaded by remember(image) { mutableStateOf(false) }
    Box(modifier, contentAlignment = Alignment.Center) {
        if (!loaded) Text(channel.name.take(2).uppercase(), color = Color(0xFFB6A6DB), style = MaterialTheme.typography.titleLarge)
        if (!image.isNullOrBlank()) AsyncImage(model = image, contentDescription = channel.name,
            modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
            onSuccess = { loaded = true }, onError = { loaded = false })
    }
}
