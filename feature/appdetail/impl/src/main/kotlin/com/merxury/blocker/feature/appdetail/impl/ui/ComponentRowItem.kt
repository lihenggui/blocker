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

package com.merxury.blocker.feature.appdetail.impl.ui

import androidx.compose.material3.ListItemShapes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.merxury.blocker.core.ui.component.ComponentListItem
import com.merxury.blocker.core.ui.component.ComponentRow
import com.merxury.blocker.core.ui.component.ComponentRowActions
import com.merxury.blocker.core.ui.component.SwitchRequest

/**
 * One component of the app, a segment of its list: its names, the catalog's notes and a switch
 * that shows whether it can run, see [ComponentListItem].
 *
 * @param request the switch the user turned, which shows its target until the cache catches up
 * @param inBatch whether a batch changes the component
 */
@Composable
internal fun ComponentRowItem(
    row: ComponentRow,
    shapes: ListItemShapes,
    request: SwitchRequest?,
    inBatch: Boolean,
    actions: ComponentRowActions,
    modifier: Modifier = Modifier,
    isSelectionMode: Boolean = false,
    isSelected: Boolean = false,
) {
    ComponentListItem(
        row = row,
        shapes = shapes,
        actions = actions,
        modifier = modifier.testTag("component:${row.id.className}"),
        request = request,
        inBatch = inBatch,
        isSelectionMode = isSelectionMode,
        isSelected = isSelected,
    )
}
