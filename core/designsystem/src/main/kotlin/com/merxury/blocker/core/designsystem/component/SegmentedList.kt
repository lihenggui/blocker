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

package com.merxury.blocker.core.designsystem.component

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp

/** Values shared by the segmented lists of Blocker. */
object BlockerListItemDefaults {
    /** The space between a segmented list and the edges of its pane: the margin of a compact window. */
    val SegmentedListMargin = 16.dp

    /** Segments on a `surface` screen take `surfaceContainer`, so they stay visible as a group. */
    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Composable
    fun segmentedColors(): ListItemColors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
}

/**
 * [shapes] whose resting corners round to the large shape while [open], moving with the default
 * spatial spring. Only the resting shape changes, so the pressed and focused shapes stay those of
 * Material 3. The shape object stays the same while its corners move, so the list item keeps its
 * interaction state.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun animatedOpenShapes(shapes: ListItemShapes, open: Boolean): ListItemShapes {
    val base = shapes.shape as? CornerBasedShape ?: return shapes
    val large = MaterialTheme.shapes.large
    val progress = animateFloatAsState(
        targetValue = if (open) 1f else 0f,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "Open list item corners",
    )
    return remember(shapes, base, large, progress) {
        shapes.copy(
            shape = base.copy(
                topStart = AnimatedCorner(base.topStart, large.topStart, progress),
                topEnd = AnimatedCorner(base.topEnd, large.topEnd, progress),
                bottomEnd = AnimatedCorner(base.bottomEnd, large.bottomEnd, progress),
                bottomStart = AnimatedCorner(base.bottomStart, large.bottomStart, progress),
            ),
        )
    }
}

/** A corner between [from] and [to] by [fraction], read when the shape is drawn. */
class AnimatedCorner(
    private val from: CornerSize,
    private val to: CornerSize,
    private val fraction: State<Float>,
) : CornerSize {
    override fun toPx(shapeSize: Size, density: Density): Float = lerp(
        from.toPx(shapeSize, density),
        to.toPx(shapeSize, density),
        fraction.value,
    ).coerceAtLeast(0f)
}

/** Lets accessibility services expand or collapse an element that [onToggle] opens and closes. */
fun Modifier.expandable(expanded: Boolean, onToggle: () -> Unit): Modifier = semantics {
    val action = {
        onToggle()
        true
    }
    if (expanded) collapse(action = action) else expand(action = action)
}

/**
 * Places segment [index] of [count] in a lazy list: the list margin at its sides, above the first
 * segment and below the last, and the segmented gap between segments.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
fun Modifier.segmentPadding(index: Int, count: Int): Modifier = padding(
    start = BlockerListItemDefaults.SegmentedListMargin,
    end = BlockerListItemDefaults.SegmentedListMargin,
    top = if (index == 0) BlockerListItemDefaults.SegmentedListMargin else ListItemDefaults.SegmentedGap,
    bottom = if (index == count - 1) BlockerListItemDefaults.SegmentedListMargin else 0.dp,
)
