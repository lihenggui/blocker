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

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.DecayAnimationSpec
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val HERO_PARALLAX_FACTOR = 0.45f
private val MinReservedBodyHeight = 120.dp
private const val HEADER_BACKGROUND_ID = "collapsingHeader:background"
private const val PINNED_HEADER_ID = "collapsingHeader:pinned"
private const val HERO_HEADER_ID = "collapsingHeader:hero"
private const val STICKY_HEADER_ID = "collapsingHeader:sticky"
private const val BODY_CONTENT_ID = "collapsingHeader:body"

internal fun heroContentAlpha(collapsedFraction: Float): Float = (1f - collapsedFraction * 2.2f).coerceIn(0f, 1f)

internal fun collapsedTitleAlpha(collapsedFraction: Float): Float = ((collapsedFraction - 0.25f) / 0.35f).coerceIn(0f, 1f)

/**
 * Coordinates a pinned top bar, a dynamically measured collapsible hero section, an optional
 * sticky header (such as a tab row), and scrollable body content.
 *
 * Collapse/expand offset reads are deferred to layout and draw phases so scrolling does not
 * recompose the header or body. Upward drags collapse in [NestedScrollConnection.onPreScroll];
 * downward drags expand in [NestedScrollConnection.onPostScroll] after the inner list reaches
 * the top. The header and sticky bar also accept vertical drag gestures directly so empty or
 * short tabs can still expand and collapse the hero.
 *
 * On very short windows, the pinned bar and sticky header are measured first and the hero height
 * is capped against the remaining budget so tabs never overlap body content and the body keeps
 * visible scrollable space.
 */
@Composable
fun BlockerCollapsingHeaderLayout(
    state: CollapsingHeaderState,
    pinnedTopBar: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    collapsibleHero: (@Composable () -> Unit)? = null,
    stickyHeader: (@Composable () -> Unit)? = null,
    collapseEnabled: Boolean = true,
    headerContainerColor: Color = MaterialTheme.colorScheme.surfaceVariant,
    content: @Composable () -> Unit,
) {
    val isCollapsible = collapseEnabled && collapsibleHero != null
    val flingSpec = rememberSplineBasedDecay<Float>()
    val snapSpec = DefaultCollapsingHeaderSnapSpec
    val scope = rememberCoroutineScope()
    val nestedScrollConnection = rememberCollapsingHeaderNestedScroll(
        state = state,
        enabled = isCollapsible,
        flingSpec = flingSpec,
        snapSpec = snapSpec,
    )
    val headerDragModifier = Modifier.draggable(
        state = rememberDraggableState { delta ->
            if (isCollapsible) {
                state.cancelAnimation()
                state.consumeScroll(delta)
            }
        },
        orientation = Orientation.Vertical,
        enabled = isCollapsible,
        onDragStopped = { velocity ->
            scope.launch {
                state.settle(
                    velocity = velocity,
                    flingAnimationSpec = flingSpec,
                    snapAnimationSpec = snapSpec,
                )
            }
        },
    )

    val headerContentColor = contentColorFor(headerContainerColor)

    CompositionLocalProvider(LocalCollapsingHeaderState provides state.takeIf { isCollapsible }) {
        Layout(
            modifier = modifier
                .fillMaxSize()
                .nestedScroll(nestedScrollConnection),
            content = {
                Surface(
                    color = headerContainerColor,
                    modifier = Modifier
                        .layoutId(HEADER_BACKGROUND_ID)
                        .fillMaxWidth(),
                ) {}
                Box(
                    modifier = Modifier
                        .layoutId(PINNED_HEADER_ID)
                        .fillMaxWidth()
                        .zIndex(2f)
                        .then(headerDragModifier),
                ) {
                    CompositionLocalProvider(LocalContentColor provides headerContentColor) {
                        pinnedTopBar()
                    }
                }
                if (collapsibleHero != null) {
                    Box(
                        modifier = Modifier
                            .layoutId(HERO_HEADER_ID)
                            .fillMaxWidth()
                            .then(headerDragModifier),
                    ) {
                        CompositionLocalProvider(LocalContentColor provides headerContentColor) {
                            CollapsibleHeroSlot(
                                state = state,
                                visible = collapseEnabled,
                                hero = collapsibleHero,
                            )
                        }
                    }
                }
                if (stickyHeader != null) {
                    Box(
                        modifier = Modifier
                            .layoutId(STICKY_HEADER_ID)
                            .fillMaxWidth()
                            .zIndex(1f)
                            .then(headerDragModifier),
                    ) {
                        CompositionLocalProvider(LocalContentColor provides headerContentColor) {
                            stickyHeader()
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .layoutId(BODY_CONTENT_ID)
                        .fillMaxWidth(),
                ) {
                    content()
                }
            },
        ) { measurables, constraints ->
            val loose = constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)
            val pinned = measurables.first { it.layoutId == PINNED_HEADER_ID }.measure(loose)
            val sticky = measurables.firstOrNull { it.layoutId == STICKY_HEADER_ID }?.measure(loose)
            val stickyHeight = sticky?.height ?: 0
            val maxHeroHeight = if (constraints.hasBoundedHeight) {
                val remainingAfterFixed = (constraints.maxHeight - pinned.height - stickyHeight).coerceAtLeast(0)
                val reservedBody = minOf(MinReservedBodyHeight.roundToPx(), remainingAfterFixed / 2)
                (remainingAfterFixed - reservedBody).coerceAtLeast(0)
            } else {
                Constraints.Infinity
            }
            val hero = measurables.firstOrNull { it.layoutId == HERO_HEADER_ID }?.measure(
                constraints.copy(minHeight = 0, maxHeight = maxHeroHeight),
            )
            val heroHeight = hero?.height ?: 0
            val headerHeight = pinned.height + heroHeight + stickyHeight
            val background = measurables.first { it.layoutId == HEADER_BACKGROUND_ID }.measure(
                constraints.copy(minHeight = headerHeight, maxHeight = headerHeight),
            )
            val bodyHeight = if (constraints.hasBoundedHeight) {
                (constraints.maxHeight - headerHeight).coerceAtLeast(0)
            } else {
                Constraints.Infinity
            }
            val body = measurables.first { it.layoutId == BODY_CONTENT_ID }.measure(
                constraints.copy(
                    minHeight = if (constraints.hasBoundedHeight) bodyHeight else 0,
                    maxHeight = bodyHeight,
                ),
            )
            val totalHeight = if (constraints.hasBoundedHeight) {
                maxOf(constraints.maxHeight, headerHeight)
            } else {
                headerHeight + body.height
            }
            layout(constraints.maxWidth, totalHeight) {
                background.placeRelative(0, 0)
                pinned.placeRelative(0, 0)
                hero?.placeRelative(0, pinned.height)
                sticky?.placeRelative(0, pinned.height + heroHeight)
                body.placeRelative(0, headerHeight)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CollapsibleHeroSlot(
    state: CollapsingHeaderState,
    visible: Boolean,
    hero: @Composable () -> Unit,
) {
    val motion = MaterialTheme.motionScheme
    val minHeroTitleLineHeight = MaterialTheme.typography.headlineMedium.lineHeight
    AnimatedVisibility(
        visible = visible,
        enter = expandVertically(motion.defaultSpatialSpec()) + fadeIn(motion.defaultEffectsSpec()),
        exit = shrinkVertically(motion.defaultSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clipToBounds()
                .layout { measurable, constraints ->
                    val measureConstraints = if (constraints.hasBoundedHeight) {
                        constraints.copy(minHeight = 0)
                    } else {
                        constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)
                    }
                    val placeable = measurable.measure(measureConstraints)
                    val expandedHeight = placeable.height
                    val availableTextHeight = if (constraints.hasBoundedHeight) {
                        heroVerticalPadding(
                            maxHeightPx = constraints.maxHeight,
                            preferredTopPx = HeroPreferredTopPadding.roundToPx(),
                            preferredBottomPx = HeroPreferredBottomPadding.roundToPx(),
                            minContentPx = HeroMinPaddedContentHeight.roundToPx(),
                        ).let { (top, bottom) -> (constraints.maxHeight - top - bottom).coerceAtLeast(0) }
                    } else {
                        Int.MAX_VALUE
                    }
                    val tooShortForTitle = constraints.hasBoundedHeight &&
                        availableTextHeight < minHeroTitleLineHeight.roundToPx()
                    state.updateHeightOffsetLimit(
                        collapsibleHeightPx = expandedHeight,
                        tooShortForTitle = tooShortForTitle,
                    )
                    val visibleHeight = (expandedHeight + state.heightOffset)
                        .roundToInt()
                        .coerceIn(0, expandedHeight)
                    layout(placeable.width, visibleHeight) {
                        if (visibleHeight > 0) {
                            val parallaxY = (state.heightOffset * HERO_PARALLAX_FACTOR).roundToInt()
                            placeable.placeRelativeWithLayer(0, parallaxY) {
                                alpha = heroContentAlpha(state.collapsedFraction)
                            }
                        }
                    }
                },
        ) {
            hero()
        }
    }
}

@Composable
private fun rememberCollapsingHeaderNestedScroll(
    state: CollapsingHeaderState,
    enabled: Boolean,
    flingSpec: DecayAnimationSpec<Float>,
    snapSpec: AnimationSpec<Float>,
): NestedScrollConnection = remember(state, enabled, flingSpec, snapSpec) {
    object : NestedScrollConnection {
        private var sawVerticalScroll = false

        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (!enabled) return Offset.Zero
            if (abs(available.y) > 0f) sawVerticalScroll = true
            if (available.y < 0f && !state.isCollapseBlocked()) {
                state.cancelAnimation()
                val consumedY = state.consumeScroll(available.y)
                return Offset(0f, consumedY)
            }
            return Offset.Zero
        }

        override fun onPostScroll(
            consumed: Offset,
            available: Offset,
            source: NestedScrollSource,
        ): Offset {
            if (!enabled) return Offset.Zero
            if (abs(consumed.y) > 0f || abs(available.y) > 0f) sawVerticalScroll = true
            if (available.y > 0f) {
                state.cancelAnimation()
                val consumedY = state.consumeScroll(available.y)
                return Offset(0f, consumedY)
            }
            return Offset.Zero
        }

        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
            val shouldSettle = sawVerticalScroll || abs(available.y) > 1f
            sawVerticalScroll = false
            if (!enabled || !shouldSettle) return Velocity.Zero
            val consumedY = state.settle(
                velocity = available.y,
                flingAnimationSpec = flingSpec,
                snapAnimationSpec = snapSpec,
            )
            return Velocity(0f, consumedY)
        }
    }
}
