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

import androidx.compose.foundation.gestures.Orientation.Vertical
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.merxury.blocker.core.designsystem.component.BlockerPullToRefreshBox
import com.merxury.blocker.core.designsystem.component.scrollbar.DraggableScrollbar
import com.merxury.blocker.core.designsystem.component.scrollbar.rememberDraggableScroller
import com.merxury.blocker.core.designsystem.component.scrollbar.scrollbarState
import com.merxury.blocker.core.designsystem.component.segmentPadding
import com.merxury.blocker.core.designsystem.theme.animateExpressiveItem
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.ui.TrackScrollJank
import com.merxury.blocker.core.ui.component.ComponentRow
import com.merxury.blocker.core.ui.component.ComponentRowActions
import com.merxury.blocker.core.ui.component.NoComponentScreen
import com.merxury.blocker.core.ui.component.SwitchRequest

/**
 * The rows of one component tab, as one segmented list. Pulling down refreshes the app; the rows
 * shown meanwhile are the cached ones.
 *
 * @param switches the switches the user turned, see [ComponentRowItem]
 */
@Composable
internal fun ComponentTabContent(
    rows: List<ComponentRow>,
    inBatch: Set<ComponentId>,
    switches: Map<ComponentId, SwitchRequest>,
    isRefreshing: Boolean,
    actions: ComponentRowActions,
    modifier: Modifier = Modifier,
    isSelectionMode: Boolean = false,
    selected: Set<ComponentId> = emptySet(),
    onRefresh: () -> Unit = {},
) {
    BlockerPullToRefreshBox(
        isRefreshing = isRefreshing,
        onRefresh = onRefresh,
        modifier = modifier.fillMaxSize(),
    ) {
        if (rows.isEmpty()) {
            NoComponentScreen()
        } else {
            ComponentRows(
                rows = rows,
                inBatch = inBatch,
                switches = switches,
                actions = actions,
                isSelectionMode = isSelectionMode,
                selected = selected,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ComponentRows(
    rows: List<ComponentRow>,
    inBatch: Set<ComponentId>,
    switches: Map<ComponentId, SwitchRequest>,
    actions: ComponentRowActions,
    isSelectionMode: Boolean,
    selected: Set<ComponentId>,
) {
    val listState = rememberLazyListState()
    val itemCount = rows.size
    val scrollbarState = listState.scrollbarState(itemsAvailable = itemCount)
    TrackScrollJank(scrollableState = listState, stateName = "component:list")
    Box(Modifier.fillMaxSize()) {
        LazyColumn(modifier = Modifier.testTag("component:list"), state = listState) {
            itemsIndexed(items = rows, key = { _, row -> row.id.className }) { index, row ->
                ComponentRowItem(
                    row = row,
                    shapes = ListItemDefaults.segmentedShapes(index, itemCount),
                    request = switches[row.id],
                    inBatch = row.id in inBatch,
                    actions = actions,
                    modifier = Modifier.animateExpressiveItem(this).segmentPadding(index, itemCount),
                    isSelectionMode = isSelectionMode,
                    isSelected = row.id in selected,
                )
            }
            item {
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
            onThumbMove = listState.rememberDraggableScroller(itemsAvailable = itemCount),
        )
    }
}
