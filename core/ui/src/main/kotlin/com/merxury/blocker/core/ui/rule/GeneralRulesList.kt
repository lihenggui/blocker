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

package com.merxury.blocker.core.ui.rule

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation.Vertical
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.unit.dp
import com.merxury.blocker.core.designsystem.component.PreviewThemes
import com.merxury.blocker.core.designsystem.component.expandable
import com.merxury.blocker.core.designsystem.component.scrollbar.DraggableScrollbar
import com.merxury.blocker.core.designsystem.component.scrollbar.rememberDraggableScroller
import com.merxury.blocker.core.designsystem.component.scrollbar.scrollbarState
import com.merxury.blocker.core.designsystem.icon.BlockerIcons
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.normalizeGeneralRuleId
import com.merxury.blocker.core.ui.R
import com.merxury.blocker.core.ui.previewparameter.RuleListPreviewParameterProvider

@Composable
fun GeneralRulesList(
    matchedRules: List<GeneralRule>,
    unmatchedRules: List<GeneralRule>,
    modifier: Modifier = Modifier,
    highlightSelectedRule: Boolean = false,
    selectedRuleId: String? = null,
    onClick: (String) -> Unit = {},
) {
    val listState = rememberLazyListState()
    var notFoundExpanded by rememberSaveable { mutableStateOf(false) }
    val normalizedSelectedId = selectedRuleId?.takeIf { it.isNotBlank() }?.let(::normalizeGeneralRuleId)
    val collapseNotFound = matchedRules.isNotEmpty() && unmatchedRules.isNotEmpty()
    val showUnmatched = !collapseNotFound || notFoundExpanded
    val visibleItems = (
        matchedRules.size +
            (if (collapseNotFound) 1 else 0) +
            (if (showUnmatched) unmatchedRules.size else 0)
        ).coerceAtLeast(1)
    val scrollbarState = listState.scrollbarState(itemsAvailable = visibleItems)

    Box(modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.testTag("rule:list"),
            state = listState,
        ) {
            if (matchedRules.isNotEmpty()) {
                item(key = "found-header") {
                    RuleItemHeader(title = stringResource(id = R.string.core_ui_found_with_count, matchedRules.size))
                }
                items(matchedRules, key = { "matched:${it.id}" }) {
                    val isSelected = highlightSelectedRule && normalizeGeneralRuleId(it.id) == normalizedSelectedId
                    RuleItem(
                        item = it,
                        isSelected = isSelected,
                        onClick = onClick,
                    )
                }
            }
            if (collapseNotFound) {
                item(key = "not-found-toggle") {
                    NotFoundSectionHeader(
                        count = unmatchedRules.size,
                        expanded = notFoundExpanded,
                        onClick = { notFoundExpanded = !notFoundExpanded },
                    )
                }
            } else if (unmatchedRules.isNotEmpty()) {
                item(key = "not-found-header") {
                    RuleItemHeader(title = stringResource(id = R.string.core_ui_not_found_with_count, unmatchedRules.size))
                }
            }
            if (unmatchedRules.isNotEmpty() && showUnmatched) {
                items(unmatchedRules, key = { "unmatched:${it.id}" }) {
                    val isSelected = highlightSelectedRule && normalizeGeneralRuleId(it.id) == normalizedSelectedId
                    RuleItem(
                        item = it,
                        isSelected = isSelected,
                        onClick = onClick,
                    )
                }
            }
            item(key = "rules-bottom-spacer") {
                Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.safeDrawing))
            }
        }
        listState.DraggableScrollbar(
            modifier = Modifier
                .fillMaxHeight()
                .padding(horizontal = 2.dp)
                .align(Alignment.CenterEnd)
                .testTag("rule:scrollbar"),
            state = scrollbarState,
            orientation = Vertical,
            onThumbMove = listState.rememberDraggableScroller(itemsAvailable = visibleItems),
        )
    }
}

@Composable
private fun NotFoundSectionHeader(
    count: Int,
    expanded: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        HorizontalDivider(modifier = Modifier.padding(horizontal = 8.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("rule:notFoundToggle")
                .expandable(expanded = expanded, onToggle = onClick)
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Icon(
                imageVector = if (expanded) BlockerIcons.ExpandLess else BlockerIcons.ExpandMore,
                contentDescription = if (expanded) {
                    stringResource(R.string.core_ui_collapse_list)
                } else {
                    stringResource(R.string.core_ui_expand_list)
                },
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = stringResource(R.string.core_ui_not_found_with_count, count),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        HorizontalDivider()
    }
}

@Composable
@PreviewThemes
private fun GeneralRuleScreenPreview(
    @PreviewParameter(RuleListPreviewParameterProvider::class)
    ruleList: List<GeneralRule>,
) {
    BlockerTheme {
        Surface {
            GeneralRulesList(
                matchedRules = ruleList,
                unmatchedRules = ruleList,
                highlightSelectedRule = true,
                selectedRuleId = "rule-1",
            )
        }
    }
}
