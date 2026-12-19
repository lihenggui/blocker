/*
 * Copyright 2026 Blocker
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.merxury.blocker.feature.appdetail.impl

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.merxury.blocker.core.designsystem.component.BlockerButton
import com.merxury.blocker.core.designsystem.component.BlockerCollapsingHeaderLayout
import com.merxury.blocker.core.designsystem.component.BlockerScrollableTabRow
import com.merxury.blocker.core.designsystem.component.BlockerTab
import com.merxury.blocker.core.designsystem.component.rememberCollapsingHeaderState
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.ui.ProcessingProgress
import com.merxury.blocker.core.ui.ProcessingProgressSnackbar
import com.merxury.blocker.core.ui.TabState
import com.merxury.blocker.core.ui.component.ComponentRowActions
import com.merxury.blocker.core.ui.data.UiMessage
import com.merxury.blocker.core.ui.screen.ErrorScreen
import com.merxury.blocker.core.ui.screen.LoadingScreen
import com.merxury.blocker.feature.appdetail.api.R.string
import com.merxury.blocker.feature.appdetail.api.navigation.AppDetailTabs
import com.merxury.blocker.feature.appdetail.impl.sdk.SdkContent
import com.merxury.blocker.feature.appdetail.impl.summary.SummaryContent
import com.merxury.blocker.feature.appdetail.impl.ui.AppDetailHeaderHero
import com.merxury.blocker.feature.appdetail.impl.ui.AppDetailPinnedTopBar
import com.merxury.blocker.feature.appdetail.impl.ui.ComponentTabContent
import com.merxury.blocker.feature.appdetail.impl.ui.TopBarActions
import com.merxury.blocker.feature.appdetail.impl.ui.text
import com.merxury.blocker.core.ui.R.string as uiString

/** What the app info tab and the matched rules can ask for, apart from the rows. */
class AppDetailActions(
    val onSelectTab: (AppDetailTabs) -> Unit = {},
    val onRefresh: () -> Unit = {},
    val onGrantAccess: () -> Unit = {},
    val onShowInLibChecker: () -> Unit = {},
    val onShowBackgroundActivity: () -> Unit = {},
    val onExportRules: () -> Unit = {},
    val onImportRules: () -> Unit = {},
    val onExportIfw: () -> Unit = {},
    val onImportIfw: () -> Unit = {},
    val onResetIfw: () -> Unit = {},
    val navigateToRuleDetail: (String) -> Unit = {},
    val onBlockAllInRule: (MatchedRule) -> Unit = {},
    val onEnableAllInRule: (MatchedRule) -> Unit = {},
    val onToggleSdkInit: (sdkId: String, allow: Boolean) -> Unit = { _, _ -> },
    val onRecheckHookExtension: () -> Unit = {},
)

/**
 * The detail screen of one app for one user, drawn from the three view models' states: the
 * header, the component lists, and the changes in flight.
 */
@Composable
internal fun AppDetailContent(
    header: AppHeaderUiState,
    list: ComponentListUiState,
    control: ControlUiState,
    modifier: Modifier = Modifier,
    showBackButton: Boolean = true,
    searchQuery: String? = null,
    topBarActions: TopBarActions = TopBarActions(),
    rowActions: ComponentRowActions = ComponentRowActions(),
    actions: AppDetailActions = AppDetailActions(),
) {
    val tabState = list.tabs
    val isSearchActive = searchQuery != null && tabState.selectedItem.listsComponents
    val headerState = rememberCollapsingHeaderState(
        initialCollapsedFraction = if (isSearchActive) 1f else 0f,
    )
    LaunchedEffect(isSearchActive) {
        if (isSearchActive) headerState.animateToCollapsed()
    }

    val app = header.app
    val hasHeroContent = app != null || header.profile != null

    Surface(color = MaterialTheme.colorScheme.background, modifier = modifier.fillMaxSize()) {
        Box(modifier = Modifier.fillMaxSize()) {
            if (app == null) {
                BlockerCollapsingHeaderLayout(
                    state = headerState,
                    collapseEnabled = hasHeroContent && !list.isSelectionMode,
                    pinnedTopBar = {
                        AppDetailPinnedTopBar(
                            header = header,
                            list = list,
                            searchQuery = searchQuery,
                            headerState = headerState,
                            actions = topBarActions,
                            showBackButton = showBackButton,
                            batchRunning = !control.batchActionsEnabled,
                        )
                    },
                    collapsibleHero = if (hasHeroContent) {
                        {
                            AppDetailHeaderHero(
                                header = header,
                                headerState = headerState,
                                onLaunchApp = topBarActions.onLaunchApp,
                            )
                        }
                    } else {
                        null
                    },
                ) {
                    // Not cached for the user: the header or the first refresh is still loading, or
                    // nothing could be read, perhaps because the app is not installed for the user.
                    AppNotShown(list = list, onGrantAccess = actions.onGrantAccess, modifier = Modifier.fillMaxSize())
                }
            } else {
                val pagerState = rememberPagerState(initialPage = tabState.currentIndex) { tabState.items.size }
                // Track which tab list the pager is currently synchronized with. Starts null so
                // process-restored numeric indices snap to the authoritative selected tab before
                // pager settled-page callbacks can emit selection changes.
                var syncedItems by remember { mutableStateOf<List<AppDetailTabs>?>(null) }
                LaunchedEffect(tabState.items, tabState.selectedItem) {
                    val targetIndex = tabState.currentIndex
                    val needsMove = pagerState.currentPage != targetIndex || pagerState.currentPageOffsetFraction != 0f
                    if (syncedItems != tabState.items) {
                        if (needsMove) {
                            pagerState.scrollToPage(targetIndex)
                        }
                        syncedItems = tabState.items
                    } else if (needsMove) {
                        pagerState.animateScrollToPage(targetIndex)
                    }
                }
                LaunchedEffect(pagerState.settledPage) {
                    if (syncedItems != tabState.items) return@LaunchedEffect
                    val target = tabState.items.getOrNull(pagerState.settledPage)
                    if (target != null && target != tabState.selectedItem) {
                        actions.onSelectTab(target)
                    }
                }
                BlockerCollapsingHeaderLayout(
                    state = headerState,
                    collapseEnabled = !list.isSelectionMode,
                    pinnedTopBar = {
                        AppDetailPinnedTopBar(
                            header = header,
                            list = list,
                            searchQuery = searchQuery,
                            headerState = headerState,
                            actions = topBarActions,
                            showBackButton = showBackButton,
                            batchRunning = !control.batchActionsEnabled,
                        )
                    },
                    collapsibleHero = {
                        AppDetailHeaderHero(
                            header = header,
                            headerState = headerState,
                            onLaunchApp = topBarActions.onLaunchApp,
                        )
                    },
                    stickyHeader = {
                        AppDetailStickyTabs(
                            tabState = tabState,
                            pagerState = pagerState,
                            onSelectTab = actions.onSelectTab,
                        )
                    },
                ) {
                    HorizontalPager(
                        state = pagerState,
                        key = { page -> tabState.items[page].routeName },
                        modifier = Modifier.fillMaxSize(),
                    ) { page ->
                        AppDetailTabPage(
                            tab = tabState.items[page],
                            app = app,
                            header = header,
                            list = list,
                            control = control,
                            rowActions = rowActions,
                            actions = actions,
                        )
                    }
                }
            }

            val bottomInset = WindowInsets.systemBars.asPaddingValues().calculateBottomPadding()
            ProcessingProgressSnackbar(
                progress = control.batch?.let {
                    ProcessingProgress(
                        current = it.done ?: 0,
                        total = it.total,
                        isEnabling = it.goal != ControlGoal.BLOCK,
                        isIndeterminate = it.done == null,
                        awaitingReview = it.awaitingReview,
                    )
                },
                onDismiss = {},
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(start = 16.dp, end = 16.dp, bottom = 16.dp + bottomInset),
            )
        }
    }
}

@Composable
private fun AppDetailStickyTabs(
    tabState: TabState<AppDetailTabs>,
    pagerState: PagerState,
    onSelectTab: (AppDetailTabs) -> Unit,
) {
    BlockerScrollableTabRow(
        selectedTabIndex = tabState.currentIndex,
        containerColor = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        tabState.items.forEachIndexed { index, tab ->
            BlockerTab(
                selected = index == pagerState.currentPage,
                onClick = { onSelectTab(tab) },
                text = { Text(text = stringResource(id = tab.titleRes, tabState.itemCount[tab] ?: 0)) },
            )
        }
    }
}

@Composable
private fun AppDetailTabPage(
    tab: AppDetailTabs,
    app: HeaderApp,
    header: AppHeaderUiState,
    list: ComponentListUiState,
    control: ControlUiState,
    rowActions: ComponentRowActions,
    actions: AppDetailActions,
) {
    when (tab) {
        AppDetailTabs.Info -> SummaryContent(
            app = app,
            isLibCheckerInstalled = header.showLibChecker,
            onShowAppInfoClick = actions.onShowInLibChecker,
            showBackgroundActivity = header.launch == LaunchMode.OWN_USER && header.backgroundActivityAvailable,
            onShowBackgroundActivity = actions.onShowBackgroundActivity,
            onExportRules = actions.onExportRules,
            onImportRules = actions.onImportRules,
            onExportIfw = actions.onExportIfw,
            onImportIfw = actions.onImportIfw,
            onResetIfw = actions.onResetIfw,
        )

        AppDetailTabs.Sdk -> SdkContent(
            data = list.matchedRules,
            inBatch = control.inBatch,
            switches = control.switches,
            sdkHook = list.sdkHook,
            appLabel = app.label,
            isRefreshing = list.isRefreshing,
            batchRunning = !control.batchActionsEnabled,
            actions = rowActions,
            onRefresh = actions.onRefresh,
            navigateToRuleDetail = actions.navigateToRuleDetail,
            onBlockAll = actions.onBlockAllInRule,
            onEnableAll = actions.onEnableAllInRule,
            onToggleSdkInit = actions.onToggleSdkInit,
            onRecheckHookExtension = actions.onRecheckHookExtension,
        )

        else -> when (val components = list.components) {
            ComponentsUiState.Loading -> LoadingScreen()

            is ComponentsUiState.Loaded -> ComponentTabContent(
                rows = components.components.of(tab),
                inBatch = control.inBatch,
                switches = control.switches,
                isRefreshing = list.isRefreshing,
                actions = rowActions,
                isSelectionMode = list.isSelectionMode,
                selected = list.selected,
                onRefresh = actions.onRefresh,
            )
        }
    }
}

/**
 * What shows while the app is not cached: loading, or why it could not be read. Where access to
 * root or Shizuku would let it be read, access can be granted from here, since without the app
 * there is nothing to act on.
 */
@Composable
private fun AppNotShown(list: ComponentListUiState, onGrantAccess: () -> Unit, modifier: Modifier = Modifier) {
    val failure = list.refreshFailure
    val text = when {
        failure != null -> failure.text()
        list.accessCheckFailed -> stringResource(string.feature_appdetail_api_access_not_checked)
        else -> null
    }
    if (text == null) {
        LoadingScreen(modifier = modifier)
        return
    }
    val accessWouldHelp = list.accessCheckFailed || failure is ReadFailure.UserNotReachable || failure == ReadFailure.ChannelUnavailable
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        ErrorScreen(error = UiMessage(text), modifier = Modifier.weight(1f))
        if (accessWouldHelp) {
            BlockerButton(onClick = onGrantAccess, modifier = Modifier.padding(bottom = 32.dp)) {
                Text(text = stringResource(uiString.core_ui_grant_access))
            }
        }
    }
}

@get:StringRes
private val AppDetailTabs.titleRes: Int
    get() = when (this) {
        AppDetailTabs.Info -> uiString.core_ui_app_info
        AppDetailTabs.Receiver -> uiString.core_ui_receiver_with_count
        AppDetailTabs.Service -> uiString.core_ui_service_with_count
        AppDetailTabs.Activity -> uiString.core_ui_activity_with_count
        AppDetailTabs.Provider -> uiString.core_ui_provider_with_count
        AppDetailTabs.Sdk -> uiString.core_ui_sdk
    }
