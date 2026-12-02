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

package com.merxury.blocker.core.ui.component

/**
 * What a component row can ask for. One object serves every row of a screen, so rows whose data
 * did not change are skipped when the screen recomposes.
 */
class ComponentRowActions(
    /** The switch was turned; true means on. */
    val onSwitch: (ComponentRow, Boolean) -> Unit = { _, _ -> },
    /** The row no longer needs its ended switch request, see [SwitchRequests.settle]. */
    val onSwitchSettled: (ComponentRow, SwitchRequest) -> Unit = { _, _ -> },
    /** A row without catalog notes was tapped outside selection mode. */
    val onClick: (ComponentRow) -> Unit = {},
    /** Opens the editor of the row's description; null leaves the item out of the menu. */
    val onEditDescription: ((ComponentRow) -> Unit)? = null,
    /** The row was tapped in selection mode. */
    val onToggleSelected: (ComponentRow) -> Unit = {},
    val onStopService: (ComponentRow) -> Unit = {},
    val onLaunchActivity: (ComponentRow) -> Unit = {},
    val onCopyName: (ComponentRow) -> Unit = {},
    val onCopyFullName: (ComponentRow) -> Unit = {},
)
