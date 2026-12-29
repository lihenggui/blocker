// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.feature.wake.impl

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.animateFloatingActionButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.merxury.blocker.core.designsystem.icon.BlockerActionIcon
import com.merxury.blocker.core.designsystem.icon.BlockerIcons
import com.merxury.blocker.feature.wake.api.R.string
import timber.log.Timber

@Composable
internal fun WakeAppRoute(
    viewModel: WakeAppViewModel,
    active: Boolean,
    onBack: () -> Unit,
    onPeerClick: (String) -> Unit,
    onComponents: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = LocalActivity.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, viewModel, active) {
        var resumedOnce = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (resumedOnce && active) viewModel.refreshRestrictions()
                resumedOnce = true
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    DisposableEffect(viewModel, active) {
        onDispose {
            // Recreating the activity for a configuration change does not leave the screen.
            if (active && activity?.isChangingConfigurations != true) viewModel.leaveScreen()
        }
    }
    WakeAppScreen(
        state = if (active) state else state.copy(notice = null),
        onBack = onBack,
        onPeerClick = onPeerClick,
        onComponents = onComponents,
        onToggle = viewModel::toggle,
        onBackground = viewModel::setBackgroundAllowed,
        onDeepRestriction = viewModel::setDeepRestricted,
        onBlock = viewModel::blockAll,
        onToggleTrust = { viewModel.setTrusted(!state.trusted) },
        onRestore = viewModel::restoreAll,
        onUndo = viewModel::undo,
        onDismissNotice = viewModel::dismissNotice,
        onOpenSettings = {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", state.app.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
                .onFailure { Timber.w(it, "Could not open Android app settings for %s", state.app.packageName) }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun WakeAppScreen(
    state: WakeAppUiState,
    onBack: () -> Unit,
    onPeerClick: (String) -> Unit,
    onComponents: () -> Unit = {},
    onToggle: (String, Boolean) -> Unit = { _, _ -> },
    onBackground: (Boolean) -> Unit = {},
    onDeepRestriction: (Boolean) -> Unit = {},
    onBlock: (Set<String>) -> Unit = {},
    onToggleTrust: () -> Unit = {},
    onRestore: () -> Unit = {},
    onUndo: (Long) -> Unit = {},
    onDismissNotice: (Long) -> Unit = {},
    onOpenSettings: () -> Unit = {},
    initiallyExpanded: String? = null,
    initiallyShowingSheet: Boolean = false,
) {
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    var normalExpanded by rememberSaveable { mutableStateOf(false) }
    var potentialExpanded by rememberSaveable { mutableStateOf(false) }
    var sheetOpen by rememberSaveable { mutableStateOf(initiallyShowingSheet) }
    var fabHeight by remember { mutableIntStateOf(0) }
    LaunchedEffect(state.loaded, state.potentialLoaded, state.trusted, state.canBlockAll) {
        if (state.loaded && (state.trusted || (state.potentialLoaded && !state.canBlockAll))) sheetOpen = false
    }
    val fabVisible = state.canBlockAll && !sheetOpen
    val snackbar = remember { SnackbarHostState() }
    ShowWakeNotice(snackbar, state.notice, onUndo, onDismissNotice)
    Scaffold(
        topBar = { WakeAppBar(state.busy || !state.loaded, state.trusted, state.canChangeTrust, onBack, onComponents, onToggleTrust, onRestore) },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                text = { Text(stringResource(string.feature_wake_api_block_all)) },
                icon = { BlockerActionIcon(BlockerIcons.LinkOff, null, tint = LocalContentColor.current) },
                onClick = {
                    if (fabVisible && !state.busy) {
                        expanded = null
                        sheetOpen = true
                    }
                },
                modifier = Modifier.animateFloatingActionButton(fabVisible, Alignment.BottomEnd)
                    .onSizeChanged { fabHeight = it.height },
            )
        },
    ) { padding ->
        WakeLoadingContent(loading = !state.loaded, modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            WakeAppDetailList(
                state = state,
                expanded = expanded,
                normalExpanded = normalExpanded,
                potentialExpanded = potentialExpanded,
                fabVisible = fabVisible,
                fabHeight = fabHeight,
                onExpandRow = { expanded = it.takeUnless { key -> expanded == key } },
                onTogglePotential = { potentialExpanded = !potentialExpanded },
                onToggleNormal = { normalExpanded = !normalExpanded },
                onPeerClick = onPeerClick,
                onComponents = onComponents,
                onToggle = onToggle,
                onBackground = onBackground,
                onDeepRestriction = onDeepRestriction,
                onOpenSettings = onOpenSettings,
            )
        }
    }
    if (sheetOpen && state.loaded && state.canBlockAll) {
        WakeBlockSheet(
            appLabel = state.app.label,
            choices = state.choices,
            onDismiss = { sheetOpen = false },
            onConfirm = onBlock,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun WakeAppDetailList(
    state: WakeAppUiState,
    expanded: String?,
    normalExpanded: Boolean,
    potentialExpanded: Boolean,
    fabVisible: Boolean,
    fabHeight: Int,
    onExpandRow: (String) -> Unit,
    onTogglePotential: () -> Unit,
    onToggleNormal: () -> Unit,
    onPeerClick: (String) -> Unit,
    onComponents: () -> Unit,
    onToggle: (String, Boolean) -> Unit,
    onBackground: (Boolean) -> Unit,
    onDeepRestriction: (Boolean) -> Unit,
    onOpenSettings: () -> Unit,
) {
    // Give the last list item room to scroll clear of the standard FAB.
    val fabClearance = with(LocalDensity.current) { fabHeight.toDp() }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = WakeContentSpacing,
            end = WakeContentSpacing,
            bottom = if (fabVisible) fabClearance + WakeContentSpacing else WakeContentSpacing,
        ),
    ) {
        item(key = "hero") { WakeAppHero(state, onPeerClick) }
        wakeDetailGroup(string.feature_wake_api_section_relations, state.relations, expanded, state.background, state.turnedSwitches, onExpandRow, onToggle, onPeerClick)
        wakeDetailGroup(string.feature_wake_api_section_methods, state.methods, expanded, state.background, state.turnedSwitches, onExpandRow, onToggle, onPeerClick)
        if (state.potential.isNotEmpty()) {
            item(key = "potential") {
                PotentialWakeEntries(
                    rows = state.potential,
                    expanded = potentialExpanded,
                    expandedRow = expanded,
                    turnedSwitches = state.turnedSwitches,
                    onExpand = onTogglePotential,
                    onExpandRow = onExpandRow,
                    onToggle = onToggle,
                    modifier = Modifier.padding(bottom = WakeContentSpacing),
                )
            }
        }
        if (state.normal.parts().isNotEmpty()) {
            item(key = "normal") {
                NormalWakeStarts(
                    normal = state.normal,
                    expanded = normalExpanded,
                    onExpand = onToggleNormal,
                    onComponents = onComponents,
                    modifier = Modifier.padding(bottom = WakeContentSpacing),
                )
            }
        }
        state.background?.let { usage ->
            item(key = "background") {
                WakeBackgroundCard(state.turnedSwitches[BACKGROUND_CHOICE] ?: usage.allowed, usage.changeable, onBackground)
            }
        }
        state.deepRestriction?.let { restriction ->
            item(key = "deep-restriction") {
                WakeDeepRestrictionCard(
                    state.turnedSwitches[DEEP_RESTRICTION_CHOICE] ?: restriction.anyActive,
                    restriction.changeable,
                    onDeepRestriction,
                    Modifier.padding(top = if (state.background != null) ListItemDefaults.SegmentedGap else 0.dp),
                )
            }
        }
        val environment = state.environment
        if (environment.userIdleAllowlisted || environment.systemIdleAllowlisted || environment.specialAccess.isNotEmpty()) {
            item(key = "environment") {
                val spacing = if (state.background != null || state.deepRestriction != null) WakeContentSpacing else 0.dp
                WakeEnvironmentCard(environment, Modifier.padding(top = spacing), onOpenSettings)
            }
        }
    }
}

@Composable
private fun ShowWakeNotice(
    host: SnackbarHostState,
    notice: WakeNotice?,
    onUndo: (Long) -> Unit,
    onDismiss: (Long) -> Unit,
) {
    val message = notice?.text?.resolve()
    val undoLabel = if (notice?.undo != null) stringResource(string.feature_wake_api_undo) else null
    LaunchedEffect(host, notice?.id) {
        if (notice == null || message == null) return@LaunchedEffect
        when (host.showSnackbar(message, actionLabel = undoLabel, duration = if (undoLabel == null) SnackbarDuration.Short else SnackbarDuration.Long)) {
            SnackbarResult.ActionPerformed -> onUndo(notice.id)
            SnackbarResult.Dismissed -> onDismiss(notice.id)
        }
    }
}
