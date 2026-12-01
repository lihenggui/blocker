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

package com.merxury.blocker.core.designsystem.segmentedbuttons

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.merxury.blocker.core.designsystem.R
import com.merxury.blocker.core.designsystem.component.PreviewThemes
import com.merxury.blocker.core.designsystem.icon.BlockerIcons
import com.merxury.blocker.core.designsystem.theme.BlockerTheme

/**
 * Single-select Material 3 Expressive connected button group for labeled options.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun <T> SegmentedButtons(
    selectedValue: T,
    items: List<Pair<T, Int>>,
    modifier: Modifier = Modifier,
    onItemSelection: (item: T) -> Unit = {},
) {
    SegmentedButtons(
        items = items,
        isSelected = { it.first == selectedValue },
        onItemSelection = { onItemSelection(it.first) },
        modifier = modifier,
    ) { (_, labelRes), selected ->
        if (selected) {
            Icon(
                imageVector = BlockerIcons.CheckSmall,
                contentDescription = null,
                modifier = Modifier.size(ToggleButtonDefaults.IconSize),
            )
            Spacer(Modifier.size(ToggleButtonDefaults.IconSpacing))
        }
        Text(
            text = stringResource(id = labelRes),
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Single-select Material 3 Expressive connected button group with custom item content.
 * Each segment animates its corner radius via the active expressive motion scheme when pressed
 * or selected.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun <T> SegmentedButtons(
    items: List<T>,
    isSelected: (T) -> Boolean,
    onItemSelection: (T) -> Unit,
    modifier: Modifier = Modifier,
    itemContent: @Composable RowScope.(item: T, selected: Boolean) -> Unit,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        items.forEachIndexed { index, item ->
            val selected = isSelected(item)
            val shapes = when {
                items.size == 1 -> ToggleButtonDefaults.shapesFor(ToggleButtonDefaults.MinHeight)
                index == 0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                index == items.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
            }
            FilledTonalToggleButton(
                checked = selected,
                onCheckedChange = { onItemSelection(item) },
                shapes = shapes,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .semantics {
                        role = Role.RadioButton
                        this.selected = selected
                    },
            ) {
                itemContent(item, selected)
            }
        }
    }
}

@PreviewThemes
@Composable
private fun SegmentedButtonThreePreview() {
    val list = listOf(
        0 to R.string.core_designsystem_back,
        1 to R.string.core_designsystem_clear_search_text_content_desc,
        2 to R.string.core_designsystem_search_icon,
    )
    BlockerTheme {
        Surface {
            SegmentedButtons(
                selectedValue = 0,
                items = list,
            )
        }
    }
}

@PreviewThemes
@Composable
private fun SegmentedButtonTwoPreview() {
    val list = listOf(
        0 to R.string.core_designsystem_back,
        1 to R.string.core_designsystem_clear_search_text_content_desc,
    )
    BlockerTheme {
        Surface {
            SegmentedButtons(
                selectedValue = 0,
                items = list,
            )
        }
    }
}
