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

import androidx.compose.foundation.gestures.Orientation.Vertical
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.merxury.blocker.core.designsystem.component.BlockerBodyLargeText
import com.merxury.blocker.core.designsystem.component.BlockerBodySmallText
import com.merxury.blocker.core.designsystem.component.BlockerListItemDefaults
import com.merxury.blocker.core.designsystem.component.scrollbar.DraggableScrollbar
import com.merxury.blocker.core.designsystem.component.scrollbar.rememberDraggableScroller
import com.merxury.blocker.core.designsystem.component.scrollbar.scrollbarState
import com.merxury.blocker.core.designsystem.component.segmentPadding
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.designsystem.theme.animateExpressiveItem
import com.merxury.blocker.core.model.ComponentType.ACTIVITY
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.ui.R.string
import com.merxury.blocker.core.ui.collapseList.CollapsibleHeader
import com.merxury.blocker.core.ui.component.ComponentListItem
import com.merxury.blocker.core.ui.component.ComponentRow
import com.merxury.blocker.core.ui.component.ComponentRowActions
import com.merxury.blocker.core.ui.component.SwitchRequest
import com.merxury.blocker.core.ui.component.SwitchRequests
import com.merxury.blocker.core.ui.screen.LoadingScreen
import com.merxury.blocker.core.ui.sdkhook.SdkInitToggleItem
import com.merxury.blocker.core.ui.sdkhook.buildSdkControlSubtitle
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
    val onToggleSdkInit: (AppKey, Boolean) -> Unit = { _, _ -> },
)

/**
 * The apps matched by the rule, each expandable to its SDK initialization control switch (when
 * supported) and declared components. A switch shows whether its component can run. It moves as
 * soon as it is turned and ignores taps until that change ends; a change of a batch disables it.
 *
 * @param inBatch the components a batch changes, with the user of their app
 * @param switches the switches the user turned, by component and the user of its app
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun RuleMatchedAppList(
    ruleMatchedAppListUiState: MatchedAppsUiState,
    modifier: Modifier = Modifier,
    ruleName: String = "",
    inBatch: Set<ComponentKey> = emptySet(),
    switches: Map<ComponentKey, SwitchRequest> = emptyMap(),
    actions: MatchedAppActions = MatchedAppActions(),
    initialExpandedKeys: Set<String> = emptySet(),
) {
    when (ruleMatchedAppListUiState) {
        MatchedAppsUiState.Loading -> LoadingScreen()

        is MatchedAppsUiState.Loaded -> {
            val apps = ruleMatchedAppListUiState.apps
            if (apps.isEmpty()) {
                NoApplicableAppScreen()
                return
            }
            val listState = rememberLazyListState()
            var expandedKeys by rememberSaveable { mutableStateOf(initialExpandedKeys) }
            val anyExpandable = apps.any { it.isExpandable }
            val visibleItems = apps.sumOf { app ->
                val expanded = app.isExpandable && app.app.groupKey() in expandedKeys
                if (!expanded) {
                    1
                } else {
                    val hasHook = app.hasHookControl
                    val hasComponents = app.rows.isNotEmpty()
                    1 +
                        (if (hasHook) 1 else 0) +
                        (if (hasHook && hasComponents) 1 else 0) +
                        app.rows.size
                }
            }.coerceAtLeast(1)
            val scrollbarState = listState.scrollbarState(itemsAvailable = visibleItems)

            Box(modifier = modifier.fillMaxSize()) {
                LazyColumn(
                    modifier = Modifier.testTag("rule:matchedAppList"),
                    state = listState,
                ) {
                    apps.forEach { app ->
                        val groupKey = app.app.groupKey()
                        matchedAppItems(
                            app = app,
                            groupKey = groupKey,
                            ruleName = ruleName,
                            expanded = app.isExpandable && groupKey in expandedKeys,
                            reserveExpandSlot = anyExpandable,
                            inBatch = inBatch,
                            switches = switches,
                            actions = actions,
                            onToggleExpand = {
                                expandedKeys = if (groupKey in expandedKeys) {
                                    expandedKeys - groupKey
                                } else {
                                    expandedKeys + groupKey
                                }
                            },
                        )
                    }
                    item(key = "rule-matched-bottom-spacer") {
                        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.safeDrawing))
                    }
                }
                listState.DraggableScrollbar(
                    modifier = Modifier
                        .fillMaxHeight()
                        .padding(horizontal = 2.dp)
                        .align(Alignment.CenterEnd),
                    state = scrollbarState,
                    orientation = Vertical,
                    onThumbMove = listState.rememberDraggableScroller(itemsAvailable = visibleItems),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun LazyListScope.matchedAppItems(
    app: MatchedApp,
    groupKey: String,
    ruleName: String,
    expanded: Boolean,
    reserveExpandSlot: Boolean,
    inBatch: Set<ComponentKey>,
    switches: Map<ComponentKey, SwitchRequest>,
    actions: MatchedAppActions,
    onToggleExpand: () -> Unit,
) {
    val hasComponents = app.rows.isNotEmpty()
    val hasHook = app.hasHookControl
    val expandable = app.isExpandable

    item(key = groupKey) {
        val blockedCount = app.rows.count { !it.enabled }
        val enabledCount = app.rows.count { it.enabled }
        val subtitle = buildSdkControlSubtitle(
            componentCount = app.rows.size,
            blockedCount = blockedCount,
            hasHook = hasHook,
            initBlocked = app.initBlocked,
            fallbackText = if (!hasComponents && !hasHook) {
                stringResource(ruledetailString.feature_ruledetail_api_code_only_no_components)
            } else {
                null
            },
        )
        Column(modifier = Modifier.animateExpressiveItem(this)) {
            CollapsibleHeader(
                title = app.label,
                icon = app.icon,
                matchedCount = app.rows.size,
                blockedCount = blockedCount,
                enabledCount = enabledCount,
                navigationMenuItemDesc = string.core_ui_open_app_detail,
                navigation = { actions.onOpenApp(app.app) },
                onBlockAllClick = { actions.onBlockAll(app) },
                onEnableAllClick = { actions.onEnableAll(app) },
                expanded = expanded,
                onCardArrowClick = {
                    if (expandable) onToggleExpand()
                },
                annotatedSubtitle = subtitle,
                expandable = expandable,
                reserveExpandSlot = reserveExpandSlot,
                showBatchActions = hasComponents,
                onHeaderClick = if (!expandable) {
                    { actions.onOpenApp(app.app) }
                } else {
                    null
                },
            )
            HorizontalDivider()
        }
    }
    if (expanded) {
        if (hasHook) {
            item(key = "$groupKey/init-hook") {
                val targetTitle = if (ruleName.isNotBlank()) "${app.label}, $ruleName" else app.label
                SdkInitToggleItem(
                    sdkTitle = targetTitle,
                    checked = !app.initBlocked,
                    enabled = !app.initPending,
                    onToggle = { allow -> actions.onToggleSdkInit(app.app, allow) },
                    testTag = "rule:hookSwitch:${app.app.packageName}",
                    modifier = Modifier
                        .animateExpressiveItem(this)
                        .padding(
                            start = BlockerListItemDefaults.SegmentedListMargin,
                            end = BlockerListItemDefaults.SegmentedListMargin,
                            top = 12.dp,
                            bottom = if (hasComponents) 0.dp else 12.dp,
                        ),
                )
            }
        }
        if (hasComponents && hasHook) {
            item(key = "$groupKey/components-header") {
                BlockerBodySmallText(
                    text = stringResource(string.core_ui_sdk_components_section, app.rows.size),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .animateExpressiveItem(this)
                        .padding(start = 16.dp, end = 16.dp, top = 16.dp),
                )
            }
        }
        val count = app.rows.size
        itemsIndexed(
            items = app.rows,
            key = { _, row -> "$groupKey/${row.id.className}" },
        ) { index, row ->
            val key = ComponentKey(row.id, app.app.userId)
            val rowPadding = if (hasHook && index == 0) {
                Modifier.padding(
                    start = BlockerListItemDefaults.SegmentedListMargin,
                    end = BlockerListItemDefaults.SegmentedListMargin,
                    top = 8.dp,
                    bottom = if (count == 1) BlockerListItemDefaults.SegmentedListMargin else 0.dp,
                )
            } else {
                Modifier.segmentPadding(index, count)
            }
            MatchedComponentItem(
                row = row,
                key = key,
                shapes = ListItemDefaults.segmentedShapes(index, count),
                request = switches[key],
                inBatch = key in inBatch,
                actions = actions,
                modifier = Modifier.animateExpressiveItem(this).then(rowPadding),
            )
        }
    }
}

private val MatchedApp.hasHookControl: Boolean
    get() = hookSupported || initBlocked

private val MatchedApp.isExpandable: Boolean
    get() = rows.isNotEmpty() || hasHookControl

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
            MatchedApp(
                app = AppKey("com.merxury.blocker.test1", UserId.SYSTEM),
                label = "Blocker",
                icon = null,
                rows = listOf(row),
                hookSupported = true,
                initBlocked = true,
            ),
            MatchedApp(
                app = AppKey("com.merxury.blocker.test2", UserId.SYSTEM),
                label = "Test long long long long long name",
                icon = null,
                rows = emptyList(),
                hookSupported = true,
            ),
        ),
    )
    BlockerTheme {
        Surface {
            RuleMatchedAppList(
                ruleMatchedAppListUiState = uiState,
                ruleName = "Firebase Analytics",
            )
        }
    }
}
