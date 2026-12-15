package com.nuvio.tv.ui.screens.settings

import com.nuvio.tv.ui.theme.NuvioTheme

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.tv.R
import com.nuvio.tv.ui.screens.addon.QrCodeOverlay

@Composable
fun LayoutSettingsScreen(
    viewModel: LayoutSettingsViewModel = hiltViewModel(),
    onBackPress: () -> Unit
) {
    BackHandler { onBackPress() }

    SettingsStandaloneScaffold(
        title = stringResource(R.string.layout_title),
        subtitle = stringResource(R.string.layout_subtitle)
    ) {
        LayoutSettingsContent(viewModel = viewModel)
    }
}

@Composable
fun LayoutSettingsContent(
    viewModel: LayoutSettingsViewModel = hiltViewModel(),
    initialFocusRequester: FocusRequester? = null,
    essentialMode: Boolean = false
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val streamBadgeUiState by viewModel.streamBadgeUiState.collectAsStateWithLifecycle()
    val customPosterQrState by viewModel.customPosterQrState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val sections = visibleLayoutSections(
        essentialMode = essentialMode,
        focusedPosterHasOptions = uiState.focusedPosterHasOptions()
    )
    var expandedSections by rememberSaveable(essentialMode) {
        mutableStateOf(if (essentialMode) listOf(LayoutSection.HOME_LAYOUT.name) else emptyList())
    }
    val customPosterQrFocusRequester = remember { FocusRequester() }
    val streamBadgeQrFocusRequester = remember { FocusRequester() }

    LaunchedEffect(streamBadgeUiState.serverError) {
        val error = streamBadgeUiState.serverError ?: return@LaunchedEffect
        Toast.makeText(context, error, Toast.LENGTH_SHORT).show()
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        SettingsDetailHeader(
            title = stringResource(R.string.layout_title),
            subtitle = stringResource(
                if (essentialMode) R.string.layout_selection_subtitle else R.string.layout_subtitle
            )
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            SettingsGroupCard(modifier = Modifier.fillMaxSize()) {
                val listState = rememberLazyListState()
                Box(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)
                    ) {
                        item(key = "lumora_interface_mode") { LumoraInterfaceModeSettings() }
                        items(items = sections, key = { it.name }) { section ->
                            val expanded = section.name in expandedSections
                            SettingsCollapsibleSection(
                                title = stringResource(section.title),
                                description = stringResource(section.description),
                                icon = section.icon,
                                expanded = expanded,
                                onToggle = {
                                    expandedSections = if (expanded) {
                                        expandedSections - section.name
                                    } else {
                                        expandedSections + section.name
                                    }
                                },
                                focusRequester = if (section == sections.first()) initialFocusRequester else null,
                                modifier = Modifier.testTag(LayoutSettingsTestTags.section(section))
                            ) {
                                LayoutSectionContent(
                                    section = section,
                                    uiState = uiState,
                                    streamBadgeUiState = streamBadgeUiState,
                                    viewModel = viewModel,
                                    customPosterQrFocusRequester = customPosterQrFocusRequester,
                                    streamBadgeQrFocusRequester = streamBadgeQrFocusRequester
                                )
                            }
                        }
                    }
                    SettingsVerticalScrollIndicators(state = listState)
                }
            }

        if (streamBadgeUiState.isQrModeActive) {
            QrCodeOverlay(
                qrBitmap = streamBadgeUiState.qrCodeBitmap,
                serverUrl = streamBadgeUiState.serverUrl,
                instruction = stringResource(R.string.stream_badge_qr_instruction),
                onClose = {
                    streamBadgeQrFocusRequester.requestFocus()
                    viewModel.stopStreamBadgeQrMode()
                },
                qrSize = 168.dp,
                modifier = Modifier.clip(settingsGroupShape())
            )
        }

        if (customPosterQrState.isActive) {
            QrCodeOverlay(
                qrBitmap = customPosterQrState.qrCodeBitmap,
                serverUrl = customPosterQrState.serverUrl,
                instruction = stringResource(R.string.custom_poster_qr_instruction),
                onClose = {
                    customPosterQrFocusRequester.requestFocus()
                    viewModel.stopCustomPosterQrMode()
                },
                qrSize = 168.dp,
                modifier = Modifier.clip(settingsGroupShape())
            )
        }
        }
    }
}

@Composable
private fun LayoutSectionContent(
    section: LayoutSection,
    uiState: LayoutSettingsUiState,
    streamBadgeUiState: StreamBadgeSettingsUiState,
    viewModel: LayoutSettingsViewModel,
    customPosterQrFocusRequester: FocusRequester,
    streamBadgeQrFocusRequester: FocusRequester
) {
    val onEvent: (LayoutSettingsEvent) -> Unit = viewModel::onEvent
    when (section) {
        LayoutSection.HOME_LAYOUT -> LayoutHomeLayoutSection(uiState, onEvent)
        LayoutSection.HOME_CONTENT -> LayoutHomeContentSection(uiState, onEvent)
        LayoutSection.SIDEBAR -> {
            LayoutSidebarSection(uiState, onEvent)
            NavigationTabSettings(viewModel, uiState)
            LumoraVoiceSettings()
        }
        LayoutSection.CONTINUE_WATCHING -> LayoutContinueWatchingSection(uiState, onEvent)
        LayoutSection.FOCUSED_POSTER -> LayoutFocusedPosterSection(uiState, onEvent)
        LayoutSection.POSTER_CARD -> LayoutPosterCardSection(uiState, onEvent)
        LayoutSection.CARD_DEPTH -> LayoutCardDepthSection(uiState, onEvent)
        LayoutSection.CUSTOM_POSTERS -> LayoutCustomPosterSection(
            uiState = uiState,
            onEvent = onEvent,
            onConfigureViaPhone = viewModel::startCustomPosterQrMode,
            focusRequester = customPosterQrFocusRequester
        )
        LayoutSection.DETAIL_PAGE -> LayoutDetailPageSection(uiState, onEvent)
        LayoutSection.STREAMS -> LayoutStreamsSection(
            streamBadgeUiState = streamBadgeUiState,
            onShowFileSizeBadgesChange = viewModel::setShowFileSizeBadges,
            onShowAddonLogoChange = viewModel::setShowAddonLogo,
            onBadgePlacementSelected = viewModel::setStreamBadgePlacement,
            onConfigureBadges = viewModel::startStreamBadgeQrMode,
            onShowInPlayerChange = viewModel::setShowBadgesInPlayer,
            onPlayerBadgeSourceSelected = viewModel::setPlayerBadgeSource,
            configureBadgesFocusRequester = streamBadgeQrFocusRequester
        )
    }
}


// Native TV Material controls, inheriting Nuvio's theme.
@OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)
@Composable
private fun NavigationTabSettings(viewModel: LayoutSettingsViewModel, uiState: LayoutSettingsUiState) {
    val prefs by viewModel.navigationTabs.collectAsStateWithLifecycle(initialValue = null)
    val current = prefs ?: return
    val routes = current.visibleRoutes(
        uiState.discoverLocation == com.nuvio.tv.domain.model.DiscoverLocation.IN_SIDEBAR,
        !uiState.hideCalendar
    )
    val labels = mapOf(
        "home" to stringResource(R.string.nav_home),
        "discover" to stringResource(R.string.nav_discover),
        "search" to stringResource(R.string.nav_search),
        "library" to stringResource(R.string.nav_library),
        "calendar" to stringResource(R.string.nav_calendar),
        "settings" to stringResource(R.string.nav_settings)
    )
    val selected = current.resolvedLaunchRoute(routes)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        androidx.tv.material3.Text("Navigation tabs", style = androidx.tv.material3.MaterialTheme.typography.titleMedium)
        androidx.tv.material3.Text(
            "Reorder visible tabs. Choose Start here to open a tab on the next launch.",
            style = androidx.tv.material3.MaterialTheme.typography.bodySmall,
            color = NuvioTheme.colors.TextSecondary
        )
        routes.forEachIndexed { index, route ->
            androidx.compose.runtime.key(route) {
                androidx.compose.foundation.layout.Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    androidx.tv.material3.Text(labels[route].orEmpty(), modifier = Modifier.weight(1f))
                    androidx.tv.material3.Button(onClick = { viewModel.moveNavigationTab(route, -1) }, enabled = index > 0) {
                        androidx.tv.material3.Text("↑")
                    }
                    androidx.tv.material3.Button(onClick = { viewModel.moveNavigationTab(route, 1) }, enabled = index < routes.lastIndex) {
                        androidx.tv.material3.Text("↓")
                    }
                    androidx.tv.material3.Button(onClick = { viewModel.setNavigationLaunchRoute(route) }) {
                        androidx.tv.material3.Text(if (selected == route) "Startup ✓" else "Start here")
                    }
                }
            }
        }
        androidx.tv.material3.Button(onClick = viewModel::resetNavigationTabs) {
            androidx.tv.material3.Text("Reset navigation")
        }
    }
}
