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

package com.merxury.blocker.core.ui.component

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.merxury.blocker.core.designsystem.component.BlockerListItemDefaults
import com.merxury.blocker.core.designsystem.component.BlockerSwitch
import com.merxury.blocker.core.designsystem.component.animatedOpenShapes
import com.merxury.blocker.core.designsystem.component.expandable
import com.merxury.blocker.core.ui.R.string
import com.merxury.blocker.core.ui.TouchPointHolder

/**
 * One component in a segmented list: its name, the package of its class, the catalog's notes and
 * a switch that is on while the component can run.
 *
 * A tap opens the notes in full, with what stops working once the component is blocked; a row
 * without notes asks for [ComponentRowActions.onClick] instead. A long press opens the menu. In
 * selection mode a check box takes the place of the switch and a tap selects the row.
 *
 * @param shapes the segment's place in its list, see [ListItemDefaults.segmentedShapes]
 * @param request the switch the user turned, shown in place of the cached state
 * @param inBatch whether a batch changes the component, which disables its switch meanwhile
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ComponentListItem(
    row: ComponentRow,
    shapes: ListItemShapes,
    actions: ComponentRowActions,
    modifier: Modifier = Modifier,
    request: SwitchRequest? = null,
    inBatch: Boolean = false,
    isSelectionMode: Boolean = false,
    isSelected: Boolean = false,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }
    var menuOffset by remember { mutableStateOf(DpOffset.Zero) }
    val touchPoint = remember { TouchPointHolder() }
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val hasNotes = row.description != null || row.disableEffect != null
    val open = expanded && hasNotes && !isSelectionMode
    val selected = isSelectionMode && isSelected
    // An ended request bridges the moment until this row has seen its cache catch up, see
    // SettleTracker. A newer state of the cache ends a request in the view model, see SwitchRequests.
    val settleTracker = remember { SettleTracker() }
    LaunchedEffect(request, row.enabled) {
        if (settleTracker.canSettle(request, row.enabled) && request != null) actions.onSwitchSettled(row, request)
    }
    val toggleNotes = { expanded = !expanded }
    Box(modifier) {
        SegmentedListItem(
            onClick = {
                when {
                    isSelectionMode -> actions.onToggleSelected(row)
                    hasNotes -> toggleNotes()
                    else -> actions.onClick(row)
                }
            },
            shapes = animatedOpenShapes(shapes, open = open || selected),
            colors = componentItemColors(open = open, selected = selected),
            modifier = Modifier
                .pointerInput(touchPoint) {
                    awaitEachGesture {
                        touchPoint.position = awaitFirstDown(requireUnconsumed = false).position
                    }
                }
                .then(
                    when {
                        isSelectionMode -> Modifier.semantics { this.selected = isSelected }
                        hasNotes -> Modifier.expandable(open, toggleNotes)
                        else -> Modifier
                    },
                ),
            onLongClick = if (isSelectionMode) {
                null
            } else {
                {
                    menuOffset = touchPoint.menuOffset(density)
                    menuExpanded = true
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                }
            },
            onLongClickLabel = stringResource(string.core_ui_more_menu),
            supportingContent = { ComponentSupportingText(row, open) },
            trailingContent = {
                ComponentRowControl(
                    row = row,
                    checked = request?.target ?: row.enabled,
                    // Taps wait for the running change, which the switch already shows.
                    acceptsTaps = request?.ended != false,
                    busy = inBatch,
                    isSelectionMode = isSelectionMode,
                    isSelected = isSelected,
                    onSwitch = actions.onSwitch,
                )
            },
        ) {
            ComponentHeadline(row)
        }
        ComponentItemMenu(
            expanded = menuExpanded,
            type = row.type,
            offset = menuOffset,
            isServiceRunning = row.isRunning,
            onStopServiceClick = { actions.onStopService(row) },
            onLaunchActivityClick = { actions.onLaunchActivity(row) },
            onCopyNameClick = { actions.onCopyName(row) },
            onCopyPackageNameClick = { actions.onCopyFullName(row) },
            onEditDescriptionClick = actions.onEditDescription?.let { edit -> { edit(row) } },
            onDismissRequest = { menuExpanded = false },
        )
    }
}

/** The class name, followed by a marker while the service runs; the marker wraps under a long name. */
@Composable
private fun ComponentHeadline(row: ComponentRow) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(RunningMarkerSpacing),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(row.id.simpleName)
        if (row.isRunning) RunningMarker()
    }
}

@Composable
private fun RunningMarker() {
    val color = MaterialTheme.colorScheme.tertiary
    Text(
        text = stringResource(string.core_ui_running),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onTertiary,
        maxLines = 1,
        modifier = Modifier
            .drawBehind {
                drawRoundRect(color = color, cornerRadius = CornerRadius(RunningMarkerCorner.toPx()))
            }
            .padding(horizontal = 2.dp, vertical = 1.dp),
    )
}

/**
 * The package of the class on one line, then the notes: the description in [DESCRIPTION_PREVIEW_LINES]
 * lines while closed, all of it and the blocking effect while [open].
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ComponentSupportingText(row: ComponentRow, open: Boolean) {
    val motion = MaterialTheme.motionScheme
    Column {
        val classPackage = row.id.className.substringBeforeLast('.', missingDelimiterValue = "")
        if (classPackage.isNotEmpty()) {
            Text(
                text = classPackage,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
        }
        if (row.description != null || row.disableEffect != null) {
            AnimatedContent(
                targetState = open,
                transitionSpec = {
                    fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.defaultEffectsSpec()) using
                        SizeTransform(clip = true) { _, _ -> motion.defaultSpatialSpec() }
                },
                contentAlignment = Alignment.TopStart,
                label = "Component notes",
            ) { shown -> ComponentNotes(row, shown) }
        }
    }
}

@Composable
private fun ComponentNotes(row: ComponentRow, open: Boolean) {
    Column {
        row.description?.let { description ->
            Text(
                text = description,
                maxLines = if (open) Int.MAX_VALUE else DESCRIPTION_PREVIEW_LINES,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val effect = row.disableEffect
        if (open && effect != null) {
            Column(Modifier.padding(top = NotesParagraphSpacing)) {
                Text(
                    text = stringResource(string.core_ui_blocking_effect),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(effect)
            }
        }
    }
}

/**
 * The switch, or in selection mode a check box for the row, fading from one to the other in one
 * place, so the row keeps its width. Only the control shown takes taps and speaks to
 * accessibility services.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ComponentRowControl(
    row: ComponentRow,
    checked: Boolean,
    acceptsTaps: Boolean,
    busy: Boolean,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onSwitch: (ComponentRow, Boolean) -> Unit,
) {
    val selecting by animateFloatAsState(
        targetValue = if (isSelectionMode) 1f else 0f,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "Component row control",
    )
    val name = row.id.simpleName
    // While its change runs the switch takes no taps, and neither does the row behind it.
    val swallowTaps = if (!acceptsTaps && !isSelectionMode) {
        Modifier.pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false).consume()
                waitForUpOrCancellation()?.consume()
            }
        }
    } else {
        Modifier
    }
    Box(modifier = swallowTaps, contentAlignment = Alignment.Center) {
        BlockerSwitch(
            checked = checked,
            // A running change takes no taps; its switch keeps its colors and its place meanwhile.
            onCheckedChange = if (acceptsTaps && !isSelectionMode) {
                { on -> onSwitch(row, on) }
            } else {
                null
            },
            enabled = !busy,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .graphicsLayer { alpha = 1f - selecting }
                .then(
                    if (isSelectionMode) {
                        Modifier.clearAndSetSemantics {}
                    } else {
                        // Its own node, so a switch without a toggle action never lends its state to the row.
                        Modifier.semantics(mergeDescendants = true) {
                            contentDescription = name
                            if (!acceptsTaps) {
                                role = Role.Switch
                                toggleableState = ToggleableState(checked)
                                if (busy) disabled()
                            }
                        }
                    },
                ),
        )
        // The row selects; the check box only shows it.
        Checkbox(
            checked = isSelected,
            onCheckedChange = null,
            modifier = Modifier.graphicsLayer { alpha = selecting },
        )
    }
}

/** The segment colors: `secondaryContainer` while selected, `surfaceContainerHigh` while open. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun componentItemColors(open: Boolean, selected: Boolean): ListItemColors {
    val base = BlockerListItemDefaults.segmentedColors()
    val scheme = MaterialTheme.colorScheme
    val spec = MaterialTheme.motionScheme.defaultEffectsSpec<Color>()
    val container by animateColorAsState(
        targetValue = when {
            selected -> scheme.secondaryContainer
            open -> scheme.surfaceContainerHigh
            else -> base.containerColor
        },
        animationSpec = spec,
        label = "Component row container",
    )
    val content by animateColorAsState(if (selected) scheme.onSecondaryContainer else base.contentColor, spec, label = "Component row content")
    val supporting by animateColorAsState(
        if (selected) scheme.onSecondaryContainer else base.supportingContentColor,
        spec,
        label = "Component row supporting text",
    )
    return base.copy(containerColor = container, contentColor = content, supportingContentColor = supporting)
}

/** Lines of the description shown while the notes are closed; Material 3 keeps supporting text to three at most. */
private const val DESCRIPTION_PREVIEW_LINES = 2

/** The space between the running marker and the class name, as before the segmented list. */
private val RunningMarkerSpacing = 8.dp

/** The corner of the running marker, as before the segmented list. */
private val RunningMarkerCorner = 4.dp

/** The space between the description and the blocking effect: one step of the 8 dp grid. */
private val NotesParagraphSpacing = 8.dp
