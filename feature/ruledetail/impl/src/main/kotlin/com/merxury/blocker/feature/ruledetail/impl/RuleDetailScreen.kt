/*
 * Copyright 2025 Blocker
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

package com.merxury.blocker.feature.ruledetail.impl

import android.content.ClipData
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.merxury.blocker.core.designsystem.component.BlockerCollapsingHeaderHero
import com.merxury.blocker.core.designsystem.component.BlockerCollapsingHeaderLayout
import com.merxury.blocker.core.designsystem.component.BlockerCollapsingTopBarPinnedRow
import com.merxury.blocker.core.designsystem.component.BlockerTab
import com.merxury.blocker.core.designsystem.component.BlockerTabRow
import com.merxury.blocker.core.designsystem.component.rememberCollapsingHeaderState
import com.merxury.blocker.core.designsystem.theme.IconThemingState
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.ui.ProcessingProgressSnackbar
import com.merxury.blocker.core.ui.TabState
import com.merxury.blocker.core.ui.component.SwitchRequest
import com.merxury.blocker.core.ui.control.ControlMessageSnackbar
import com.merxury.blocker.core.ui.rule.SdkOrRuleIcon
import com.merxury.blocker.core.ui.rule.sdkRuleSubtitle
import com.merxury.blocker.core.ui.screen.ErrorScreen
import com.merxury.blocker.core.ui.screen.LoadingScreen
import com.merxury.blocker.core.ui.sdkhook.SdkHookStatusDialog
import com.merxury.blocker.core.ui.sdkhook.openSdkHookExtensionAppInfo
import com.merxury.blocker.core.ui.sdkhook.openSdkHookReleases
import com.merxury.blocker.core.ui.showTrackedSnackbar
import com.merxury.blocker.feature.ruledetail.RuleDetailSortType
import com.merxury.blocker.feature.ruledetail.api.navigation.RuleDetailTabs
import com.merxury.blocker.feature.ruledetail.impl.RuleInfoUiState.Error
import com.merxury.blocker.feature.ruledetail.impl.component.MatchedAppActions
import com.merxury.blocker.feature.ruledetail.impl.component.RuleDescription
import com.merxury.blocker.feature.ruledetail.impl.component.RuleMatchedAppList
import kotlinx.coroutines.launch
import com.merxury.blocker.core.ui.R.string as uiString
import com.merxury.blocker.feature.ruledetail.api.R.string as ruledetailString

/**
 * Opens the detail screen of an app.
 *
 * @param userId the user whose copy to open; null for the user Blocker runs in
 */
typealias OpenAppDetail = (packageName: String, userId: Int?) -> Unit

/** The user to open [this] app for: null for the user Blocker runs in, [ownUser]. */
internal fun AppKey.userIdFor(ownUser: UserId): Int? = userId.value.takeIf { userId != ownUser }

@Composable
fun RuleDetailScreen(
    onBackClick: () -> Unit,
    snackbarHostState: SnackbarHostState,
    navigateToAppDetail: OpenAppDetail,
    updateIconThemingState: (IconThemingState) -> Unit,
    modifier: Modifier = Modifier,
    showBackButton: Boolean = true,
    viewModel: RuleDetailViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.keepFresh() }
    }
    val actions = rememberMatchedAppActions(viewModel, uiState, navigateToAppDetail)
    Box(modifier = modifier.fillMaxSize()) {
        RuleDetailScreen(
            ruleInfoUiState = uiState.ruleInfo,
            showBackButton = showBackButton,
            onBackClick = onBackClick,
            tabState = uiState.tabState,
            switchTab = viewModel::switchTab,
            appBarUiState = uiState.appBarUiState,
            sortType = uiState.sortType,
            onSortTypeChange = viewModel::updateSortType,
            inBatch = uiState.inBatch,
            switches = uiState.switches,
            actions = actions,
            onBlockAllInPageClick = { viewModel.controlAllComponentsInPage(false) },
            onEnableAllInPageClick = { viewModel.controlAllComponentsInPage(true) },
        )
        val bottomInset = WindowInsets.systemBars.asPaddingValues()
            .calculateBottomPadding()
        ProcessingProgressSnackbar(
            progress = uiState.batch,
            onDismiss = {},
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(
                    start = 16.dp,
                    end = 16.dp,
                    bottom = 16.dp + bottomInset,
                ),
        )
    }
    ControlMessageSnackbar(
        messages = uiState.messages,
        snackbarHostState = snackbarHostState,
        onShow = viewModel::onMessageShown,
        onGrantAccess = viewModel::grantAccess,
    )
    ActivityLaunchFailedSnackbar(
        failure = uiState.actionFailure,
        snackbarHostState = snackbarHostState,
        onShow = viewModel::onActionFailureShown,
        onGrantAccess = viewModel::grantAccess,
    )
    RuleSdkHookMessageSnackbar(
        messages = uiState.sdkHookMessages,
        snackbarHostState = snackbarHostState,
        onShow = viewModel::onSdkHookMessageShown,
        onForceStopApp = viewModel::forceStopApp,
    )
    uiState.sdkHookDialog?.let { dialogState ->
        val appLabel = dialogState.appLabel.takeIf { it.isNotBlank() }
            ?: stringResource(uiString.core_ui_sdk_hook_this_app)
        val isRechecking = (
            (uiState.ruleInfo as? RuleInfoUiState.Success)
                ?.matchedAppsUiState as? MatchedAppsUiState.Loaded
            )
            ?.apps
            ?.any { it.app == dialogState.app && it.initPending } == true
        SdkHookStatusDialog(
            dialog = dialogState.dialog,
            appLabel = appLabel,
            onDismiss = viewModel::dismissSdkHookDialog,
            onOpenDownload = { context.openSdkHookReleases() },
            onRecheck = { viewModel.recheckHookExtension(dialogState.app) },
            onOpenExtensionSettings = { context.openSdkHookExtensionAppInfo() },
            isRechecking = isRechecking,
        )
    }
    RuleSeedColor(
        icon = (uiState.ruleInfo as? RuleInfoUiState.Success)?.seedIcon,
        updateIconThemingState = updateIconThemingState,
    )
}

/** The actions of the matched apps, one object for the life of the screen. */
@Composable
private fun rememberMatchedAppActions(
    viewModel: RuleDetailViewModel,
    uiState: RuleDetailUiState,
    navigateToAppDetail: OpenAppDetail,
): MatchedAppActions {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val currentState by rememberUpdatedState(uiState)
    val openApp by rememberUpdatedState(navigateToAppDetail)
    return remember(viewModel) {
        fun copy(text: String) {
            scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(text, text))) }
        }
        MatchedAppActions(
            onSwitch = viewModel::setEnabled,
            onSwitchSettled = viewModel::onSwitchSettled,
            onLaunchActivity = viewModel::launchActivity,
            onCopyName = ::copy,
            onCopyFullName = ::copy,
            onBlockAll = { viewModel.controlAllComponents(it, enable = false) },
            onEnableAll = { viewModel.controlAllComponents(it, enable = true) },
            onOpenApp = { app -> openApp(app.packageName, app.userIdFor(currentState.ownUser)) },
            onToggleSdkInit = viewModel::toggleSdkInit,
        )
    }
}

@Composable
fun RuleDetailScreen(
    ruleInfoUiState: RuleInfoUiState,
    tabState: TabState<RuleDetailTabs>,
    modifier: Modifier = Modifier,
    showBackButton: Boolean = true,
    appBarUiState: AppBarUiState = AppBarUiState(),
    sortType: RuleDetailSortType = RuleDetailSortType.NAME,
    onSortTypeChange: (RuleDetailSortType) -> Unit = {},
    onBackClick: () -> Unit = {},
    switchTab: (RuleDetailTabs) -> Unit = { _ -> },
    inBatch: Set<ComponentKey> = emptySet(),
    switches: Map<ComponentKey, SwitchRequest> = emptyMap(),
    actions: MatchedAppActions = MatchedAppActions(),
    onBlockAllInPageClick: () -> Unit = { },
    onEnableAllInPageClick: () -> Unit = { },
) {
    when (ruleInfoUiState) {
        RuleInfoUiState.Loading -> {
            LoadingScreen()
        }

        is RuleInfoUiState.Success -> {
            RuleDetailContent(
                modifier = modifier,
                showBackButton = showBackButton,
                ruleInfoUiState = ruleInfoUiState,
                onBackClick = onBackClick,
                appBarUiState = appBarUiState,
                sortType = sortType,
                onSortTypeChange = onSortTypeChange,
                tabState = tabState,
                switchTab = switchTab,
                inBatch = inBatch,
                switches = switches,
                actions = actions,
                onBlockAllInPageClick = onBlockAllInPageClick,
                onEnableAllInPageClick = onEnableAllInPageClick,
            )
        }

        is Error -> {
            ErrorScreen(error = ruleInfoUiState.error)
        }
    }
}

@Composable
fun RuleDetailContent(
    tabState: TabState<RuleDetailTabs>,
    switchTab: (RuleDetailTabs) -> Unit,
    ruleInfoUiState: RuleInfoUiState.Success,
    onBackClick: () -> Unit,
    modifier: Modifier = Modifier,
    showBackButton: Boolean = true,
    appBarUiState: AppBarUiState = AppBarUiState(),
    sortType: RuleDetailSortType = RuleDetailSortType.NAME,
    onSortTypeChange: (RuleDetailSortType) -> Unit = {},
    inBatch: Set<ComponentKey> = emptySet(),
    switches: Map<ComponentKey, SwitchRequest> = emptyMap(),
    actions: MatchedAppActions = MatchedAppActions(),
    onBlockAllInPageClick: () -> Unit = { },
    onEnableAllInPageClick: () -> Unit = { },
) {
    val headerState = rememberCollapsingHeaderState()
    val pagerState = rememberPagerState(initialPage = tabState.currentIndex) { tabState.items.size }
    val coroutineScope = rememberCoroutineScope()
    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = modifier.fillMaxSize(),
    ) {
        BlockerCollapsingHeaderLayout(
            state = headerState,
            pinnedTopBar = {
                BlockerCollapsingTopBarPinnedRow(
                    title = ruleInfoUiState.ruleInfo.name,
                    collapsedFraction = { headerState.collapsedFraction },
                    showBackButton = showBackButton,
                    onNavigationClick = onBackClick,
                    actions = {
                        RuleDetailAppBarActions(
                            appBarUiState = appBarUiState,
                            sortType = sortType,
                            onSortTypeChange = onSortTypeChange,
                            blockAllComponents = onBlockAllInPageClick,
                            enableAllComponents = onEnableAllInPageClick,
                            batchActionsEnabled = ruleInfoUiState.batchActionsEnabled,
                        )
                    },
                )
            },
            collapsibleHero = {
                val rule = ruleInfoUiState.ruleInfo
                BlockerCollapsingHeaderHero(
                    title = rule.name,
                    subtitle = sdkRuleSubtitle(
                        company = rule.company,
                        category = rule.category,
                        capabilities = rule.capabilities,
                    ).orEmpty(),
                    summary = "",
                    collapsedFraction = { headerState.collapsedFraction },
                    iconSource = rule.iconUrl,
                    iconContent = if (rule.iconUrl == null && rule.category != null) {
                        {
                            SdkOrRuleIcon(
                                icon = null,
                                category = rule.category,
                                contentDescription = rule.name,
                                size = 80.dp,
                            )
                        }
                    } else {
                        null
                    },
                )
            },
            stickyHeader = {
                BlockerTabRow(
                    selectedTabIndex = pagerState.currentPage,
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    tabState.items.forEachIndexed { index, tabItem ->
                        BlockerTab(
                            selected = index == pagerState.currentPage,
                            onClick = {
                                switchTab(tabItem)
                                coroutineScope.launch {
                                    pagerState.animateScrollToPage(index)
                                }
                            },
                            text = {
                                Text(
                                    text = stringResource(
                                        id = tabItem.titleRes,
                                    ),
                                )
                            },
                        )
                    }
                }
            },
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
            ) {
                when (it) {
                    0 -> RuleMatchedAppList(
                        ruleMatchedAppListUiState = ruleInfoUiState.matchedAppsUiState,
                        ruleName = ruleInfoUiState.ruleInfo.name,
                        inBatch = inBatch,
                        switches = switches,
                        actions = actions,
                    )

                    1 -> RuleDescription(rule = ruleInfoUiState.ruleInfo)
                }
            }
        }
    }
}

@Composable
internal fun RuleSdkHookMessageSnackbar(
    messages: List<QueuedRuleSdkHookMessage>,
    snackbarHostState: SnackbarHostState,
    onShow: (Long) -> Unit,
    onForceStopApp: (AppKey) -> Unit,
) {
    val current = messages.firstOrNull()
    val text = when (val msg = current?.message) {
        is RuleSdkHookMessage.RestartRequired -> if (msg.appLabel.isNotBlank()) {
            stringResource(ruledetailString.feature_ruledetail_api_sdk_hook_restart_app_required, msg.appLabel)
        } else {
            stringResource(uiString.core_ui_sdk_hook_restart_required)
        }

        is RuleSdkHookMessage.AppliesOnNextStart -> if (msg.appLabel.isNotBlank()) {
            stringResource(ruledetailString.feature_ruledetail_api_sdk_hook_app_next_start, msg.appLabel)
        } else {
            stringResource(uiString.core_ui_sdk_hook_next_start)
        }

        RuleSdkHookMessage.UnsupportedForApp -> stringResource(ruledetailString.feature_ruledetail_api_sdk_hook_unsupported_for_app)

        RuleSdkHookMessage.Failed -> stringResource(uiString.core_ui_sdk_hook_failed)

        RuleSdkHookMessage.ForceStopped -> stringResource(uiString.core_ui_sdk_hook_force_stopped)

        RuleSdkHookMessage.ForceStopFailed -> stringResource(uiString.core_ui_sdk_hook_force_stop_failed)

        null -> null
    }
    val forceStopLabel = stringResource(uiString.core_ui_force_stop)
    val currentOnShow by rememberUpdatedState(onShow)
    val currentOnForceStop by rememberUpdatedState(onForceStopApp)
    LaunchedEffect(current?.id) {
        val queued = current ?: return@LaunchedEffect
        val messageText = text ?: return@LaunchedEffect
        val restart = queued.message as? RuleSdkHookMessage.RestartRequired
        val result = snackbarHostState.showTrackedSnackbar(
            message = messageText,
            actionLabel = if (restart?.canForceStop == true) forceStopLabel else null,
            duration = if (restart != null) SnackbarDuration.Long else SnackbarDuration.Short,
            withDismissAction = true,
            onShown = { currentOnShow(queued.id) },
        )
        if (restart != null && result == SnackbarResult.ActionPerformed) {
            currentOnForceStop(restart.app)
        }
    }
}

@get:StringRes
private val RuleDetailTabs.titleRes: Int
    get() = when (this) {
        RuleDetailTabs.Description -> uiString.core_ui_description
        RuleDetailTabs.Applicable -> uiString.core_ui_applicable_application
    }
