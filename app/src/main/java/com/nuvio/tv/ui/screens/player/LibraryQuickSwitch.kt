package com.nuvio.tv.ui.screens.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.slideInHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.tv.material3.*
import coil3.compose.AsyncImage
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.repository.LibraryRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.delay

@HiltViewModel
class LibraryQuickSwitchViewModel @Inject constructor(
    repository: LibraryRepository,
    addons: com.nuvio.tv.domain.repository.AddonRepository,
    profileManager: com.nuvio.tv.core.profile.ProfileManager
) : ViewModel() {
    val items = repository.libraryItems
    val installedAddons = addons.getInstalledAddons()
    val profileId = profileManager.activeProfileId
}

private data class QuickSwitchEntry(val original: LibraryEntry, val effective: LibraryEntry,
    val unavailable: Boolean, val provider: String?, val order: Int)

internal fun quickSwitchCategory(type: String): String = when (type.lowercase()) {
    "channel", "tv" -> "TV"
    "movie" -> "Movies"
    "series", "anime", "show", "tvshow" -> "Series"
    else -> "Other"
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun LibraryQuickSwitch(
    currentId: String?,
    currentType: String?,
    live: Boolean,
    playingAddon: String? = null,
    onClose: () -> Unit,
    onSelect: (LibraryEntry, Boolean) -> Unit,
    viewModel: LibraryQuickSwitchViewModel = hiltViewModel()
) {
    val entries by viewModel.items.collectAsState(initial = null)
    var tab by remember { mutableStateOf(if (live) "TV" else "All") }
    val context = LocalContext.current
    val installed by viewModel.installedAddons.collectAsState(initial = emptyList())
    val profile by viewModel.profileId.collectAsState()
    val routes = remember(context, profile) { com.nuvio.tv.data.local.LumoraFavouriteRoutes(context, profile) }
    val shelves = remember(context, profile) { context.getSharedPreferences("lumora_shelves_$profile", android.content.Context.MODE_PRIVATE) }
    var revision by remember(routes) { mutableIntStateOf(0) }
    DisposableEffect(routes, shelves) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> revision++ }
        routes.prefs.registerOnSharedPreferenceChangeListener(listener)
        shelves.registerOnSharedPreferenceChangeListener(listener)
        onDispose {
            routes.prefs.unregisterOnSharedPreferenceChangeListener(listener)
            shelves.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }
    val visible = remember(entries, tab, installed, revision, currentId, currentType) {
        val order = (com.nuvio.tv.ui.screens.library.readFavouriteShelfKeys(shelves.getString("first", null)) +
            com.nuvio.tv.ui.screens.library.readFavouriteShelfKeys(shelves.getString("second", null))).withIndex()
            .associate { it.value to it.index }
        entries.orEmpty().filter { it.id.isNotBlank() && it.name.isNotBlank() }
            .distinctBy { Triple(it.id, it.type, it.addonBaseUrl) }
            .filter { tab == "All" || quickSwitchCategory(it.type) == tab }
            .map { item ->
                val key = com.nuvio.tv.core.lumora.LiveSourcePolicy.hash("${item.type}|${item.id}|${item.addonBaseUrl.orEmpty()}")
                val isTv = quickSwitchCategory(item.type) == "TV"
                val route = if (isTv) routes.route(item, installed) else null
                val effective = route?.let { item.copy(id = it.id, type = it.type, addonBaseUrl = it.addonBaseUrl) } ?: item
                QuickSwitchEntry(item, effective, isTv && (routes.unavailable(item) || routes.needsReplacement(item, installed)),
                    installed.firstOrNull { it.baseUrl == effective.addonBaseUrl }?.displayName?.substringBefore(" · "),
                    order[key] ?: Int.MAX_VALUE)
            }
            .sortedWith(compareBy<QuickSwitchEntry> { it.unavailable }
                .thenBy { it.order }.thenBy { it.original.name.lowercase() })
    }
    val firstTab = remember { FocusRequester() }
    var enter by remember { mutableStateOf(false) }
    var switching by remember { mutableStateOf(false) }
    fun choose(entry: QuickSwitchEntry, manual: Boolean) {
        if (switching) return
        val item = if (manual) entry.original else entry.effective
        if (!manual && (item.id == currentId || entry.original.id == currentId) &&
            item.type.equals(currentType, true)) {
            onClose()
            return
        }
        switching = true
        onSelect(item, manual)
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) {
            AnimatedVisibility(visible = enter, enter = slideInHorizontally(animationSpec = spring()) { it }) {
                Column(
                    Modifier.fillMaxHeight().fillMaxWidth(0.42f)
                        .background(Color(0xF217191E), RoundedCornerShape(topStart = 22.dp, bottomStart = 22.dp))
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.BookmarkBorder, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Quick Switch", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                        Button(onClick = onClose) { Text("Close") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("All", "TV", "Movies", "Series").forEachIndexed { index, label ->
                            Button(
                                onClick = { tab = label },
                                modifier = if (index == 0) Modifier.focusRequester(firstTab) else Modifier,
                                colors = ButtonDefaults.colors(containerColor =
                                    if (tab == label) Color(0xFF41526A) else Color(0xFF292D35))
                            ) { Text(label) }
                        }
                    }
                    Text("Select to play · Sources to choose manually", style = MaterialTheme.typography.bodySmall)
                    when {
                        entries == null -> Text("Loading saved library…")
                        visible.isEmpty() -> Text("No saved titles in this category.")
                        else -> LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(visible, key = { "${it.original.type}:${it.original.id}:${it.original.addonBaseUrl.orEmpty()}" }) { entry ->
                                val item = entry.original
                                val playing = (item.id == currentId || entry.effective.id == currentId) && item.type.equals(currentType, true)
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { choose(entry, false) }, enabled = !switching,
                                        modifier = Modifier.weight(1f), colors = ButtonDefaults.colors(
                                            containerColor = if (playing) Color(0xFF334D43) else Color(0xFF292D35))) {
                                        AsyncImage(model = item.logo ?: item.poster, contentDescription = null,
                                            modifier = Modifier.size(40.dp), contentScale = ContentScale.Fit)
                                        Spacer(Modifier.width(8.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            val status = when {
                                                playing -> listOfNotNull("Now playing", playingAddon?.substringBefore(" · ")).joinToString(" · ")
                                                entry.unavailable -> "Unavailable · retry"
                                                else -> entry.provider
                                            }
                                            if (status != null) Text(status, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    Button(onClick = { choose(entry, true) }, enabled = !switching) { Text("Sources") }
                                }
                            }
                        }
                    }
                }
            }
        }
        LaunchedEffect(Unit) {
            enter = true
            delay(240)
            runCatching { firstTab.requestFocus() }
        }
    }
}
