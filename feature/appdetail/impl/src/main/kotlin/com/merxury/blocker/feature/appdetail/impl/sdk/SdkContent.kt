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

package com.merxury.blocker.feature.appdetail.impl.sdk

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.merxury.blocker.core.designsystem.component.BlockerBodySmallText
import com.merxury.blocker.core.designsystem.component.BlockerListItemDefaults
import com.merxury.blocker.core.designsystem.component.BlockerSwitch
import com.merxury.blocker.core.designsystem.component.segmentPadding
import com.merxury.blocker.core.designsystem.theme.animateExpressiveItem
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.sdk.SdkHookAppState
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.ui.collapseList.CollapsibleHeader
import com.merxury.blocker.core.ui.component.ComponentRowActions
import com.merxury.blocker.core.ui.component.NoComponentScreen
import com.merxury.blocker.core.ui.component.SwitchRequest
import com.merxury.blocker.core.ui.screen.LoadingScreen
import com.merxury.blocker.feature.appdetail.api.R.plurals
import com.merxury.blocker.feature.appdetail.api.R.string
import com.merxury.blocker.feature.appdetail.impl.MatchedRule
import com.merxury.blocker.feature.appdetail.impl.MatchedRulesUiState
import com.merxury.blocker.feature.appdetail.impl.ui.ComponentRowItem
import com.merxury.blocker.core.ui.R.string as uiString

/**
 * The identified SDKs and matched general rules of the app, each expandable to its declared
 * components. Hookable SDKs additionally expose a single initialization switch backed by the
 * independent Blocker Extension Pack, completely orthogonal to PM/IFW component controls.
 */
@Composable
internal fun SdkContent(
    data: MatchedRulesUiState,
    inBatch: Set<ComponentId>,
    switches: Map<ComponentId, SwitchRequest>,
    actions: ComponentRowActions,
    modifier: Modifier = Modifier,
    sdkHook: SdkHookAppState = SdkHookAppState(),
    appLabel: String = "",
    batchRunning: Boolean = false,
    navigateToRuleDetail: (String) -> Unit = {},
    onBlockAll: (MatchedRule) -> Unit = {},
    onEnableAll: (MatchedRule) -> Unit = {},
    onToggleSdkInit: (sdkId: String, allow: Boolean) -> Unit = { _, _ -> },
    onRecheckHookExtension: () -> Unit = {},
    initialExpandedKeys: Set<String> = emptySet(),
) {
    var expanded by rememberSaveable { mutableStateOf(initialExpandedKeys) }
    val listState = rememberLazyListState()
    when (data) {
        MatchedRulesUiState.Loading -> LoadingScreen()

        is MatchedRulesUiState.Loaded -> if (data.rules.isEmpty()) {
            NoComponentScreen()
        } else {
            MatchedRuleList(
                rules = data.rules,
                expanded = expanded,
                onToggleExpand = { key ->
                    expanded = if (key in expanded) expanded - key else expanded + key
                },
                listState = listState,
                inBatch = inBatch,
                switches = switches,
                sdkHook = sdkHook,
                appLabel = appLabel,
                batchRunning = batchRunning,
                actions = actions,
                navigateToRuleDetail = navigateToRuleDetail,
                onBlockAll = onBlockAll,
                onEnableAll = onEnableAll,
                onToggleSdkInit = onToggleSdkInit,
                onRecheckHookExtension = onRecheckHookExtension,
                modifier = modifier,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MatchedRuleList(
    rules: List<MatchedRule>,
    expanded: Set<String>,
    onToggleExpand: (String) -> Unit,
    listState: LazyListState,
    inBatch: Set<ComponentId>,
    switches: Map<ComponentId, SwitchRequest>,
    sdkHook: SdkHookAppState,
    appLabel: String,
    batchRunning: Boolean,
    actions: ComponentRowActions,
    navigateToRuleDetail: (String) -> Unit,
    onBlockAll: (MatchedRule) -> Unit,
    onEnableAll: (MatchedRule) -> Unit,
    onToggleSdkInit: (sdkId: String, allow: Boolean) -> Unit,
    onRecheckHookExtension: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val showScopeBanner = sdkHook.status == SdkHookExtensionStatus.OutOfScope &&
        rules.any { it.hookSupported }
    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(modifier = Modifier.testTag("app:sdkList"), state = listState) {
            item(key = "sdk-scope-banner") {
                AnimatedVisibility(
                    visible = showScopeBanner,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    SdkHookOutOfScopeBanner(
                        appLabel = appLabel,
                        onRecheck = onRecheckHookExtension,
                        modifier = Modifier.animateExpressiveItem(this@item),
                    )
                }
            }
            rules.forEach { rule ->
                val hasExclusive = rule.rows.isNotEmpty()
                val hasShared = rule.sharedRows.isNotEmpty()
                val sdkId = rule.sdkId
                val hasHook = rule.hookSupported && sdkId != null
                val expandable = hasExclusive || hasShared || hasHook
                val isExpanded = expandable && rule.key in expanded
                item(key = rule.key) {
                    val blockedCount = rule.rows.count { !it.enabled }
                    val enabledCount = rule.rows.count { it.enabled }
                    val subtitle = when {
                        hasExclusive && hasShared -> buildString {
                            append(stringResource(uiString.core_ui_matched, rule.rows.size, blockedCount, enabledCount))
                            append(" · ")
                            append(
                                pluralStringResource(
                                    id = plurals.feature_appdetail_api_sdk_shared_components_count,
                                    count = rule.sharedRows.size,
                                    rule.sharedRows.size,
                                ),
                            )
                        }

                        hasExclusive -> null

                        hasShared -> pluralStringResource(
                            id = plurals.feature_appdetail_api_sdk_shared_components_count,
                            count = rule.sharedRows.size,
                            rule.sharedRows.size,
                        )

                        !rule.metadataReadable -> stringResource(string.feature_appdetail_api_sdk_metadata_unreadable)

                        else -> ""
                    }
                    CollapsibleHeader(
                        modifier = Modifier.animateExpressiveItem(this),
                        title = rule.title,
                        icon = rule.icon,
                        matchedCount = rule.rows.size,
                        blockedCount = blockedCount,
                        enabledCount = enabledCount,
                        navigationMenuItemDesc = uiString.core_ui_open_rule_detail,
                        navigation = { rule.ruleId?.let(navigateToRuleDetail) },
                        onBlockAllClick = { onBlockAll(rule) },
                        onEnableAllClick = { onEnableAll(rule) },
                        batchActionsEnabled = !batchRunning,
                        expanded = isExpanded,
                        onCardArrowClick = {
                            if (expandable) onToggleExpand(rule.key)
                        },
                        subtitle = subtitle,
                        expandable = expandable,
                        showNavigation = rule.ruleId != null,
                        showBatchActions = hasExclusive,
                    )
                    HorizontalDivider()
                }
                if (isExpanded) {
                    if (hasHook) {
                        item(key = "${rule.key}/init-hook") {
                            SdkInitToggleItem(
                                sdkId = sdkId,
                                sdkTitle = rule.title,
                                checked = sdkId !in sdkHook.blockedSdkIds,
                                enabled = sdkId !in sdkHook.pendingSdkIds,
                                onToggle = { allow -> onToggleSdkInit(sdkId, allow) },
                                modifier = Modifier
                                    .animateExpressiveItem(this)
                                    .padding(
                                        start = BlockerListItemDefaults.SegmentedListMargin,
                                        end = BlockerListItemDefaults.SegmentedListMargin,
                                        top = 12.dp,
                                        bottom = if (hasExclusive || hasShared) 0.dp else 12.dp,
                                    ),
                            )
                        }
                    }
                    if (hasExclusive && hasHook) {
                        item(key = "${rule.key}/components-header") {
                            BlockerBodySmallText(
                                text = stringResource(
                                    string.feature_appdetail_api_sdk_components_section,
                                    rule.rows.size,
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .animateExpressiveItem(this)
                                    .padding(start = 16.dp, end = 16.dp, top = 16.dp),
                            )
                        }
                    }
                    val count = rule.rows.size
                    itemsIndexed(items = rule.rows, key = { _, row -> "${rule.key}/${row.id.className}" }) { index, row ->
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
                        ComponentRowItem(
                            row = row,
                            shapes = ListItemDefaults.segmentedShapes(index, count),
                            request = switches[row.id],
                            inBatch = row.id in inBatch,
                            actions = actions,
                            modifier = Modifier.animateExpressiveItem(this).then(rowPadding),
                        )
                    }
                    if (hasShared) {
                        item(key = "${rule.key}/shared-header") {
                            BlockerBodySmallText(
                                text = stringResource(string.feature_appdetail_api_sdk_shared_components),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .animateExpressiveItem(this)
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                        val sharedCount = rule.sharedRows.size
                        itemsIndexed(
                            items = rule.sharedRows,
                            key = { _, row -> "${rule.key}/shared/${row.id.className}" },
                        ) { index, row ->
                            ComponentRowItem(
                                row = row,
                                shapes = ListItemDefaults.segmentedShapes(index, sharedCount),
                                request = switches[row.id],
                                inBatch = row.id in inBatch,
                                actions = actions,
                                modifier = Modifier.animateExpressiveItem(this).segmentPadding(index, sharedCount),
                            )
                        }
                    }
                }
            }
            item {
                Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.safeDrawing))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SdkInitToggleItem(
    sdkId: String,
    sdkTitle: String,
    checked: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(string.feature_appdetail_api_sdk_hook_allow_init)
    val switchDescription = stringResource(
        string.feature_appdetail_api_sdk_hook_switch_desc,
        sdkTitle,
    )
    SegmentedListItem(
        onClick = { onToggle(!checked) },
        enabled = enabled,
        shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
        colors = BlockerListItemDefaults.segmentedColors(),
        modifier = modifier
            .testTag("sdk:hookSwitch:$sdkId")
            .semantics(mergeDescendants = true) {
                role = Role.Switch
                toggleableState = ToggleableState(checked)
                contentDescription = switchDescription
            },
        trailingContent = {
            BlockerSwitch(
                checked = checked,
                enabled = enabled,
                onCheckedChange = null,
            )
        },
    ) {
        Text(text = label)
    }
}
