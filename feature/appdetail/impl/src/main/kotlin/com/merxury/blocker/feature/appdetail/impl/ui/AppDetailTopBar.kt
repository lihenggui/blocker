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

package com.merxury.blocker.feature.appdetail.impl.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import com.merxury.blocker.core.designsystem.component.BlockerCollapsingHeaderHero
import com.merxury.blocker.core.designsystem.component.BlockerCollapsingTopBarPinnedRow
import com.merxury.blocker.core.designsystem.component.BlockerSearchTextField
import com.merxury.blocker.core.designsystem.component.CollapsingHeaderState
import com.merxury.blocker.core.designsystem.theme.appIconSharedElementKey
import com.merxury.blocker.core.designsystem.theme.sharedElementIfAvailable
import com.merxury.blocker.core.ui.topbar.SelectedAppTopBar
import com.merxury.blocker.feature.appdetail.api.R.plurals
import com.merxury.blocker.feature.appdetail.api.R.string
import com.merxury.blocker.feature.appdetail.api.navigation.AppDetailTabs
import com.merxury.blocker.feature.appdetail.impl.AppHeaderUiState
import com.merxury.blocker.feature.appdetail.impl.ComponentListUiState
import com.merxury.blocker.feature.appdetail.impl.LaunchMode
import com.merxury.blocker.feature.appdetail.impl.MatchedRulesUiState
import com.merxury.blocker.feature.appdetail.impl.listsComponents

/** What the top bar can ask for. */
class TopBarActions(
    val onBack: () -> Unit = {},
    val onLaunchApp: () -> Unit = {},
    val onSearchModeChange: (Boolean) -> Unit = {},
    val onSearch: (String) -> Unit = {},
    val onBlockAllInTab: () -> Unit = {},
    val onEnableAllInTab: () -> Unit = {},
    val onSortClick: () -> Unit = {},
    val onSelectionModeChange: (Boolean) -> Unit = {},
    val onSelectAll: () -> Unit = {},
    val onBlockSelected: () -> Unit = {},
    val onEnableSelected: () -> Unit = {},
    val onShareAppRules: () -> Unit = {},
    val onShareAllRules: () -> Unit = {},
)

/**
 * The pinned top bar of the app detail screen. Smoothly transitions between the normal navigation
 * bar (which fades in the compact app title as the hero collapses, or hosts the full-width search
 * field) and [SelectedAppTopBar] while components are being selected.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AppDetailPinnedTopBar(
    header: AppHeaderUiState,
    list: ComponentListUiState,
    searchQuery: String?,
    headerState: CollapsingHeaderState,
    actions: TopBarActions,
    modifier: Modifier = Modifier,
    showBackButton: Boolean = true,
    batchRunning: Boolean = false,
) {
    val motion = MaterialTheme.motionScheme
    AnimatedContent(
        targetState = list.isSelectionMode,
        transitionSpec = {
            fadeIn(motion.defaultEffectsSpec()) togetherWith
                fadeOut(motion.fastEffectsSpec()) using
                SizeTransform(clip = false)
        },
        label = "AppDetailPinnedTopBar",
        modifier = modifier,
    ) { inSelectionMode ->
        if (inSelectionMode) {
            SelectedAppTopBar(
                title = plurals.feature_appdetail_api_selected_component_count,
                selectedItemCount = list.selected.size,
                selectedComponentCount = list.selected.size,
                onNavigationClick = { actions.onSelectionModeChange(false) },
                onSelectAll = actions.onSelectAll,
                onBlockAllSelectedComponents = actions.onBlockSelected,
                onEnableAllSelectedComponents = actions.onEnableSelected,
                actionsEnabled = !batchRunning,
            )
        } else {
            val tab = list.tabs.selectedItem
            val isSearching = tab.listsComponents && searchQuery != null
            BlockerCollapsingTopBarPinnedRow(
                title = header.app?.label.orEmpty(),
                collapsedFraction = { headerState.collapsedFraction },
                showBackButton = showBackButton || searchQuery != null,
                onNavigationClick = {
                    if (searchQuery != null) actions.onSearchModeChange(false) else actions.onBack()
                },
                titleContent = if (isSearching) {
                    {
                        // Opened with a keyword, as from the search screen, the keyboard stays closed.
                        val focusOnStart = remember { searchQuery.isEmpty() }
                        BlockerSearchTextField(
                            modifier = Modifier.fillMaxWidth(),
                            focusOnStart = focusOnStart,
                            searchQuery = searchQuery,
                            onSearchQueryChange = actions.onSearch,
                            onSearchTrigger = actions.onSearch,
                            placeholder = {
                                Text(
                                    text = stringResource(id = string.feature_appdetail_api_search_components),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        )
                    }
                } else {
                    null
                },
                actions = {
                    val hasBatchTargets = tab != AppDetailTabs.Sdk ||
                        (list.matchedRules is MatchedRulesUiState.Loaded && list.matchedRules.rules.any { it.rows.isNotEmpty() })
                    TopBarActionIcons(
                        tab = tab,
                        isSearching = isSearching,
                        hasCustomizedRules = header.hasCustomizedRules,
                        actions = actions,
                        batchActionsEnabled = !batchRunning && hasBatchTargets,
                    )
                },
            )
        }
    }
}

/**
 * The collapsible hero section with the app's name, package, version, profile label (when outside
 * Blocker's own user), and launchable icon.
 */
@Composable
internal fun AppDetailHeaderHero(
    header: AppHeaderUiState,
    headerState: CollapsingHeaderState,
    onLaunchApp: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val app = header.app
    val version = app?.let {
        stringResource(string.feature_appdetail_api_data_with_explanation, it.versionName, it.versionCode)
    }
    val profile = header.profile?.headerText()
    // Without the app, as while it cannot be read, the profile stands alone.
    val summary = when {
        version != null && profile != null -> stringResource(string.feature_appdetail_api_summary_with_profile, version, profile)
        else -> version ?: profile.orEmpty()
    }
    val sharedElementEnabled by remember(headerState) {
        derivedStateOf { headerState.collapsedFraction < 0.75f }
    }
    BlockerCollapsingHeaderHero(
        title = app?.label.orEmpty(),
        subtitle = app?.packageName.orEmpty(),
        summary = summary,
        collapsedFraction = { headerState.collapsedFraction },
        iconSource = app?.icon,
        iconModifier = if (app != null) {
            Modifier.sharedElementIfAvailable(
                key = appIconSharedElementKey(app.packageName),
                enabled = sharedElementEnabled,
            )
        } else {
            Modifier
        },
        // An app that cannot be opened from here offers no launch action at all.
        onIconClick = onLaunchApp.takeIf { header.launch != LaunchMode.NONE },
        modifier = modifier,
    )
}

/**
 * Search icon and overflow menus for the pinned top bar: on component tabs both search and the
 * menu; on the matched rules tab only the menu; nothing on the app info tab (except Share when
 * customized rules exist).
 */
@Composable
private fun RowScope.TopBarActionIcons(
    tab: AppDetailTabs,
    isSearching: Boolean,
    hasCustomizedRules: Boolean,
    actions: TopBarActions,
    batchActionsEnabled: Boolean,
) {
    if (tab.listsComponents && !isSearching) {
        SearchActionMenu(onSearchModeChange = actions.onSearchModeChange)
    }
    if (hasCustomizedRules) {
        ShareAction(shareAppRule = actions.onShareAppRules, shareAllRules = actions.onShareAllRules)
    }
    if (tab != AppDetailTabs.Info) {
        MoreActionMenu(
            blockAllComponents = actions.onBlockAllInTab,
            enableAllComponents = actions.onEnableAllInTab,
            onAdvanceSortClick = actions.onSortClick,
            switchSelectedMode = actions.onSelectionModeChange,
            listActions = tab.listsComponents,
            batchActionsEnabled = batchActionsEnabled,
        )
    }
}
