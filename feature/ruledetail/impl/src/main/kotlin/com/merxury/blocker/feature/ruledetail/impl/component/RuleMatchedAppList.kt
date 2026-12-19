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

package com.merxury.blocker.feature.ruledetail.impl.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import com.merxury.blocker.core.designsystem.component.BlockerBodyLargeText
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.model.ComponentType.ACTIVITY
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.ui.R.string
import com.merxury.blocker.core.ui.collapseList.CollapsibleList
import com.merxury.blocker.core.ui.collapseList.collapsibleGroup
import com.merxury.blocker.core.ui.component.ComponentListItem
import com.merxury.blocker.core.ui.component.ComponentRow
import com.merxury.blocker.core.ui.component.ComponentRowActions
import com.merxury.blocker.core.ui.component.SwitchRequest
import com.merxury.blocker.core.ui.component.SwitchRequests
import com.merxury.blocker.core.ui.screen.LoadingScreen
import com.merxury.blocker.feature.ruledetail.impl.MatchedApp
import com.merxury.blocker.feature.ruledetail.impl.MatchedAppsUiState
import com.merxury.blocker.feature.ruledetail.api.R.string as ruledetailString

/**
 * What the matched apps and their component rows can ask for. A component is named with the user
 * of the app its row is in, so an action acts on what the row shows.
 */
class MatchedAppActions(
    /** A component's switch was turned; true means on. */
    val onSwitch: (ComponentKey, Boolean) -> Unit = { _, _ -> },
    /** A row no longer needs its ended switch request, see [SwitchRequests.settle]. */
    val onSwitchSettled: (ComponentKey, SwitchRequest) -> Unit = { _, _ -> },
    val onLaunchActivity: (ComponentKey) -> Unit = {},
    val onCopyName: (String) -> Unit = {},
    val onCopyFullName: (String) -> Unit = {},
    val onBlockAll: (MatchedApp) -> Unit = {},
    val onEnableAll: (MatchedApp) -> Unit = {},
    val onOpenApp: (AppKey) -> Unit = {},
)

/**
 * The apps with components the rule matches, each expandable to those components. A switch
 * shows whether its component can run. It moves as soon as it is turned and ignores taps until
 * that change ends; a change of a batch disables it.
 *
 * @param inBatch the components a batch changes, with the user of their app
 * @param switches the switches the user turned, by component and the user of its app
 */
@Composable
fun RuleMatchedAppList(
    ruleMatchedAppListUiState: MatchedAppsUiState,
    modifier: Modifier = Modifier,
    hasInitControl: Boolean = false,
    inBatch: Set<ComponentKey> = emptySet(),
    switches: Map<ComponentKey, SwitchRequest> = emptyMap(),
    actions: MatchedAppActions = MatchedAppActions(),
) {
    when (ruleMatchedAppListUiState) {
        MatchedAppsUiState.Loading -> LoadingScreen()

        is MatchedAppsUiState.Loaded -> {
            if (ruleMatchedAppListUiState.apps.isEmpty()) {
                NoApplicableAppScreen()
                return
            }
            // A group is told apart by its app and user, so another user's app never takes its place.
            val apps = ruleMatchedAppListUiState.apps.associateBy { it.app.groupKey() }
            val users = ruleMatchedAppListUiState.apps.associate { it.app.packageName to it.app.userId }
            val codeOnlySubtitle = stringResource(
                id = if (hasInitControl) {
                    ruledetailString.feature_ruledetail_api_code_only_init_control
                } else {
                    ruledetailString.feature_ruledetail_api_code_only_no_components
                },
            )
            CollapsibleList(
                modifier = modifier.testTag("rule:matchedAppList"),
                groups = ruleMatchedAppListUiState.apps.map { collapsibleGroup(key = it.app.groupKey(), title = it.label, icon = it.icon, rows = it.rows) },
                itemKey = { it.id.className },
                navigationMenuItemDesc = string.core_ui_open_app_detail,
                navigateToDetail = { group -> apps[group.key]?.let { actions.onOpenApp(it.app) } },
                onBlockAllClick = { group -> apps[group.key]?.let(actions.onBlockAll) },
                onEnableAllClick = { group -> apps[group.key]?.let(actions.onEnableAll) },
                groupExpandable = { it.items.isNotEmpty() },
                groupShowBatchActions = { it.items.isNotEmpty() },
                groupSubtitle = { if (it.items.isEmpty()) codeOnlySubtitle else null },
                onHeaderClick = { group -> apps[group.key]?.let { actions.onOpenApp(it.app) } },
            ) { row, shapes, itemModifier ->
                val user = users[row.id.packageName] ?: return@CollapsibleList
                val key = ComponentKey(row.id, user)
                MatchedComponentItem(
                    row = row,
                    key = key,
                    shapes = shapes,
                    request = switches[key],
                    inBatch = key in inBatch,
                    actions = actions,
                    modifier = itemModifier,
                )
            }
        }
    }
}

/** Tells apart the group of [this] app among the groups of the list, with the user it belongs to. */
private fun AppKey.groupKey(): String = "${userId.value}/$packageName"

@Composable
private fun MatchedComponentItem(
    row: ComponentRow,
    key: ComponentKey,
    shapes: ListItemShapes,
    request: SwitchRequest?,
    inBatch: Boolean,
    actions: MatchedAppActions,
    modifier: Modifier = Modifier,
) {
    // The rows act on the user of the app they are in, which the row itself does not hold.
    val rowActions = remember(key, actions) {
        ComponentRowActions(
            onSwitch = { _, enabled -> actions.onSwitch(key, enabled) },
            onSwitchSettled = { _, request -> actions.onSwitchSettled(key, request) },
            onLaunchActivity = { actions.onLaunchActivity(key) },
            onCopyName = { actions.onCopyName(it.id.simpleName) },
            onCopyFullName = { actions.onCopyFullName(it.id.className) },
        )
    }
    ComponentListItem(
        row = row,
        shapes = shapes,
        actions = rowActions,
        modifier = modifier,
        request = request,
        inBatch = inBatch,
    )
}

@Composable
fun NoApplicableAppScreen(
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BlockerBodyLargeText(
            text = stringResource(id = string.core_ui_no_applicable_app),
            color = MaterialTheme.colorScheme.outline,
        )
    }
}

@Composable
@Preview
private fun RuleMatchedAppListPreview() {
    val row = ComponentRow(
        id = ComponentId("com.merxury.blocker.test1", "com.merxury.blocker.test1.ui.component.ComponentListActivity"),
        type = ACTIVITY,
        enabled = true,
    )
    val uiState = MatchedAppsUiState.Loaded(
        listOf(
            MatchedApp(app = AppKey("com.merxury.blocker.test1", UserId.SYSTEM), label = "Blocker", icon = null, rows = listOf(row)),
            MatchedApp(app = AppKey("com.merxury.blocker.test2", UserId.SYSTEM), label = "Test long long long long long name", icon = null, rows = emptyList()),
        ),
    )
    BlockerTheme {
        Surface {
            RuleMatchedAppList(
                ruleMatchedAppListUiState = uiState,
            )
        }
    }
}
