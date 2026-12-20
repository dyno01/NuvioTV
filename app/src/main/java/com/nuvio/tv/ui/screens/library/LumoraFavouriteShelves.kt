package com.nuvio.tv.ui.screens.library
import android.content.Context

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import com.nuvio.tv.ui.components.NuvioDialog
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.*
import coil3.compose.AsyncImage
import com.nuvio.tv.core.lumora.FavouriteShelfOrder
import com.nuvio.tv.core.lumora.LiveSourcePolicy
import com.nuvio.tv.domain.model.LibraryEntry
import org.json.JSONArray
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
    unavailableKeys: Set<String>,
    providerLabels: Map<String, String>,
    initialFocusRequester: FocusRequester,
    candidateItems: List<LibraryEntry>,
    includedKeys: Set<String>,
    onToggleMembership: (LibraryEntry) -> Unit,
    profileId: Int,
    onPlay: (LibraryEntry) -> Unit,
    onOptions: (LibraryEntry) -> Unit,
    onClassicView: () -> Unit
) {
    val context = LocalContext.current
    val prefs = remember(context, profileId) { context.getSharedPreferences("lumora_shelves_$profileId", Context.MODE_PRIVATE) }
    var stored by remember(prefs) { mutableStateOf(FavouriteShelfOrder(readFavouriteShelfKeys(prefs.getString("first", null)), readFavouriteShelfKeys(prefs.getString("second", null)))) }
    val byKey = remember(channels) { channels.associateBy { it.shelfKey() } }
    val order = remember(stored, byKey) { stored.reconcile(byKey.keys.toList()) }
    var firstName by remember(prefs) { mutableStateOf(prefs.getString("first_name", "Favourites") ?: "Favourites") }
    var secondName by remember(prefs) { mutableStateOf(prefs.getString("second_name", "More favourites") ?: "More favourites") }
    var listMode by remember(prefs) { mutableStateOf(prefs.getBoolean("shelf_list_mode", false)) }
    var editing by rememberSaveable(profileId) { mutableStateOf(false) }
    var adding by rememberSaveable(profileId) { mutableStateOf(false) }
    var picked by rememberSaveable(profileId) { mutableStateOf<String?>(null) }
    var renameIndex by remember { mutableStateOf<Int?>(null) }
    val reorderRequester = remember { FocusRequester() }
    val rowRequesters = remember { List(2) { FocusRequester() } }
    var restoreEditFocus by remember { mutableStateOf(false) }
    LaunchedEffect(restoreEditFocus) {
        if (restoreEditFocus) {
            withFrameNanos { }
            runCatching { reorderRequester.requestFocus() }
            restoreEditFocus = false
        }
    }
    val leaveEdit = {
        editing = false
        adding = false
        picked = null
        renameIndex = null
    }
    BackHandler(enabled = editing && !adding && picked == null && renameIndex == null) {
        leaveEdit()
        restoreEditFocus = true
    }
    fun persist(newOrder: FavouriteShelfOrder) {
        // Retain temporarily unavailable entries, e.g. while a tracking library reloads.
        val preserved = newOrder.preserveUnavailable(stored, byKey.keys)
        stored = preserved
        prefs.edit().putString("first", JSONArray(preserved.first).toString())
            .putString("second", JSONArray(preserved.second).toString()).apply()
    }
    LaunchedEffect(order, prefs) { if (channels.isNotEmpty() && order != stored) persist(order) }
    val visibleOrder = if (editing) order else FavouriteShelfOrder(
        order.first.filterNot { it in unavailableKeys }, order.second.filterNot { it in unavailableKeys })
    val firstPlayableKey = visibleOrder.first.firstOrNull() ?: visibleOrder.second.firstOrNull()
    val accent = Color(0xFFB9A3FF)
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Favourite channels", style = MaterialTheme.typography.headlineSmall)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!editing) {
                Button(onClick = {
                    listMode = !listMode
                    prefs.edit().putBoolean("shelf_list_mode", listMode).apply()
                }) { Text(if (listMode) "Grid view" else "List view") }
                Button(onClick = { adding = true }) { Text("Add channels") }
                Button(onClick = onClassicView) { Text("Classic view") }
            }
            Button(modifier = Modifier.focusRequester(reorderRequester), onClick = {
                if (editing) leaveEdit() else {
                    editing = true
                    picked = null
                }
            }) { Text(if (editing) "Done" else "Reorder") }
        }
        if (channels.isEmpty()) Text("Choose Add channels to select saved channels.",
            style = MaterialTheme.typography.bodySmall, color = Color(0xFFAAA5B6))
        if (editing) Text("Select a channel to move it. Press Back or Done when finished.",
            style = MaterialTheme.typography.bodySmall)
        if (listMode && !editing && channels.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.Top) {
                for ((index, keys) in listOf(visibleOrder.first, visibleOrder.second).withIndex()) {
                    val name = if (index == 0) firstName else secondName
                    var limit by remember(profileId, index) { mutableIntStateOf(24) }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(name.ifBlank { if (index == 0) "Favourites" else "More favourites" },
                            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (keys.isEmpty()) Text("No channels", style = MaterialTheme.typography.bodySmall)
                        keys.take(limit).forEach { channelKey ->
                            key(channelKey) {
                                byKey[channelKey]?.let { channel ->
                                    FavouriteChannelListItem(channel, false, providerLabels[channelKey]?.takeIf { it.isNotBlank() },
                                        { onPlay(channel) }, { onOptions(channel) },
                                        modifier = if (channelKey == firstPlayableKey) Modifier.focusRequester(initialFocusRequester) else Modifier)
                                }
                            }
                        }
                        if (keys.size > limit) Button(onClick = { limit += 24 }) { Text("Show more (${keys.size - limit})") }
                    }
                }
            }
        }
        if ((!listMode || editing) && (channels.isNotEmpty() || editing)) for ((index, keys) in listOf(visibleOrder.first, visibleOrder.second).withIndex()) {
            val name = if (index == 0) firstName else secondName
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                // A row title is never a text-input focus target. Rename opens a
                // separate dialog so the D-pad always leaves the row normally.
                Text(name.ifBlank { if (index == 0) "Favourites" else "More favourites" },
                    style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (editing) Button(onClick = { renameIndex = index }) { Text("Rename") }
                Text("${keys.size}", color = Color(0xFFAAA5B6), style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(start = 12.dp))
            }
            if (keys.isEmpty()) {
                Text("Move saved channels here", color = Color(0xFFAAA5B6), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 12.dp))
            } else {
                val renderTile: @Composable (String, Modifier) -> Unit = { channelKey, tileModifier ->
                    byKey[channelKey]?.let { channel ->
                        FavouriteChannelTile(
                            channel = channel,
                            modifier = tileModifier,
                            selected = editing && picked == channelKey,
                            accent = accent,
                            onClick = { if (editing) picked = channelKey else onPlay(channel) },
                            onLongClick = { if (editing) picked = channelKey else onOptions(channel) },
                            onFocused = {},
                            statusLabel = providerLabels[channelKey]?.takeIf { it.isNotBlank() }
                        )
                    }
                }
                run {
                    val rowState = rememberLazyListState()
                    LazyRow(state = rowState, horizontalArrangement = Arrangement.spacedBy(12.dp),
                        contentPadding = PaddingValues(vertical = 6.dp, horizontal = 3.dp)) {
                        items(keys, key = { it }) { channelKey ->
                            val firstVisible = keys.getOrNull(rowState.firstVisibleItemIndex)
                            val rowAnchor = if (channelKey == firstVisible) Modifier.focusRequester(rowRequesters[index]) else Modifier
                            val vertical = if (editing) Modifier else Modifier.focusProperties {
                                // A row-to-row key press must not be swallowed by the nested horizontal list.
                                if (index == 0 && visibleOrder.second.isNotEmpty()) down = rowRequesters[1]
                                if (index == 1 && visibleOrder.first.isNotEmpty()) up = rowRequesters[0]
                            }
                            val initial = if (channelKey == firstPlayableKey) Modifier.focusRequester(initialFocusRequester) else Modifier
                            renderTile(channelKey, initial.then(rowAnchor).then(vertical))
                        }
                    }
                }
            }
        }
    }

    if (adding) {
        NuvioDialog(onDismiss = { adding = false }, title = "Add or remove favourite channels",
            subtitle = "Select a saved item to add or remove it. Your original library stays intact.",
            width = 620.dp) {
            val doneFocus = remember { FocusRequester() }
            Button(modifier = Modifier.focusRequester(doneFocus), onClick = { adding = false }) { Text("Done") }
            if (candidateItems.isEmpty()) Text("No saved channels yet. Save a channel from an addon first.")
            else LazyColumn(Modifier.fillMaxWidth().heightIn(max =
                (LocalConfiguration.current.screenHeightDp - 190).coerceIn(100, 280).dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(candidateItems, key = { it.shelfKey() }) { item ->
                    val included = item.shelfKey() in includedKeys
                    FavouriteChannelListItem(item, included, if (included) "Added ✓" else "+ Add",
                        { onToggleMembership(item) }, { onToggleMembership(item) })
                }
            }
            LaunchedEffect(Unit) { doneFocus.requestFocus() }
        }
    }
    val moveKey = picked
    if (editing && moveKey != null && byKey.containsKey(moveKey)) {
        val row = if (moveKey in order.first) order.first else order.second
        val position = row.indexOf(moveKey)
        val doneFocus = remember { FocusRequester() }
        NuvioDialog(
            onDismiss = { picked = null },
            title = "Move channel",
            subtitle = byKey[moveKey]?.name
        ) {
            Text("Position ${position + 1} of ${row.size} · ${if (moveKey in order.first) firstName else secondName}",
                style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(enabled = position > 0, onClick = { persist(order.move(moveKey, -1)) }) { Text("Move left") }
                Button(enabled = position >= 0 && position < row.lastIndex, onClick = { persist(order.move(moveKey, 1)) }) { Text("Move right") }
            }
            Button(onClick = {
                persist(order.transfer(moveKey))
                // Close after transfer: the previous row may no longer contain the tile.
                picked = null
                restoreEditFocus = true
            }) { Text("Move to other row") }
            Button(modifier = Modifier.focusRequester(doneFocus), onClick = { picked = null }) { Text("Done") }
            LaunchedEffect(Unit) { doneFocus.requestFocus() }
        }
    }
    renameIndex?.let { index ->
        ShelfRenameDialog(
            initial = if (index == 0) firstName else secondName,
            onDismiss = { renameIndex = null },
            onSave = { value ->
                if (index == 0) firstName = value else secondName = value
                prefs.edit().putString(if (index == 0) "first_name" else "second_name", value).apply()
                renameIndex = null
            }
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun LumoraUnavailableChannels(
    channels: List<LibraryEntry>, providerLabels: Map<String, String>,
    onPlay: (LibraryEntry) -> Unit, onOptions: (LibraryEntry) -> Unit
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Temporarily unavailable", style = MaterialTheme.typography.titleLarge)
        Text("Saved channels return to their previous positions when a source recovers. Select to retry.",
            style = MaterialTheme.typography.bodySmall, color = Color(0xFFAAA5B6))
        channels.groupBy { providerLabels[it.shelfKey()].orEmpty().ifBlank { "Other addon" } }.forEach { (provider, items) ->
            Text(provider, style = MaterialTheme.typography.titleMedium)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(vertical = 6.dp)) {
                items(items, key = { it.shelfKey() }) { channel ->
                    FavouriteChannelTile(channel, false, Color(0xFFFFB6A1), { onPlay(channel) },
                        { onOptions(channel) }, {}, statusLabel = "Retry · unavailable")
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ShelfRenameDialog(initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var name by remember(initial) { mutableStateOf(initial) }
    val saveFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    NuvioDialog(onDismiss = onDismiss, title = "Rename row") {
        BasicTextField(
            value = name,
            onValueChange = { if (it.length <= 36) name = it },
            singleLine = true,
            textStyle = TextStyle(color = Color.White, fontSize = MaterialTheme.typography.titleMedium.fontSize),
            cursorBrush = SolidColor(NuvioTheme.colors.FocusRing),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { keyboard?.hide(); saveFocus.requestFocus() }),
            modifier = Modifier.fillMaxWidth()
                .background(Color(0xFF302A40), RoundedCornerShape(8.dp)).padding(12.dp)
                .onPreviewKeyEvent { event ->
                    val native = event.nativeKeyEvent
                    if (native.action == KeyEvent.ACTION_DOWN &&
                        (native.keyCode == KeyEvent.KEYCODE_DPAD_DOWN || native.keyCode == KeyEvent.KEYCODE_DPAD_UP)) {
                        keyboard?.hide()
                        saveFocus.requestFocus()
                        true
                    } else false
                }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(modifier = Modifier.focusRequester(saveFocus), onClick = { keyboard?.hide(); onSave(name.trim()) }) { Text("Save") }
            Button(onClick = { keyboard?.hide(); onDismiss() }) { Text("Cancel") }
        }
        LaunchedEffect(Unit) { saveFocus.requestFocus() }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun FavouriteChannelListItem(
    channel: LibraryEntry, selected: Boolean, action: String?, onClick: () -> Unit, onLongClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(onClick = onClick, onLongClick = onLongClick,
        modifier = modifier.fillMaxWidth(),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(12.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) Color(0xFF463668) else Color(0xFF211E2B),
            focusedContainerColor = Color(0xFF302A3C), contentColor = Color.White, focusedContentColor = Color.White),
        border = ClickableSurfaceDefaults.border(focusedBorder = Border(NuvioTheme.focusRing.premiumBorder(2.5.dp),
            shape = RoundedCornerShape(12.dp))),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.015f)) {
        Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(66.dp, 42.dp).clip(RoundedCornerShape(7.dp)).background(Color(0xFF34313E)),
                contentAlignment = Alignment.Center) { ChannelArtwork(channel, Modifier.fillMaxSize().padding(4.dp)) }
            Text(channel.name, modifier = Modifier.weight(1f), maxLines = 1,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
            val quality = LiveSourcePolicy.identity(channel.name).quality
            if (action != null || quality != LiveSourcePolicy.Quality.UNKNOWN) {
                Text(action ?: quality.name, color = Color(0xFFB9A3FF), style = MaterialTheme.typography.labelMedium)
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
    statusLabel: String? = null,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = modifier.width(146.dp).onFocusChanged { if (it.isFocused) onFocused() },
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
            Text(listOfNotNull(statusLabel, quality.takeUnless { it == LiveSourcePolicy.Quality.UNKNOWN }?.name)
                .joinToString(" · ").ifBlank { "LIVE" },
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
