// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.navigation

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MotionScheme
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEvent

// Material Shared Axis X fixed travel distance (MaterialSharedAxis).
internal val SharedAxisSlideDistance = 30.dp

/**
 * Exit travel sign (-1 moves left, +1 moves right) for hierarchical forward/back navigation.
 * In LTR, pushing moves screens left and popping moves screens right; RTL mirrors both.
 */
internal fun sharedAxisExitSign(forward: Boolean, layoutDirection: LayoutDirection): Int {
    val ltrForward = if (forward) -1 else 1
    return if (layoutDirection == LayoutDirection.Ltr) ltrForward else -ltrForward
}

/**
 * Exit travel sign (-1 moves left, +1 moves right) for edge-driven predictive back.
 * Swiping from the left edge pushes the screen right; swiping from the right edge pushes it left.
 */
internal fun predictivePopExitSign(
    @NavigationEvent.SwipeEdge swipeEdge: Int,
    layoutDirection: LayoutDirection,
): Int = when (swipeEdge) {
    NavigationEvent.EDGE_LEFT -> 1
    NavigationEvent.EDGE_RIGHT -> -1
    else -> sharedAxisExitSign(forward = false, layoutDirection = layoutDirection)
}

/**
 * Material 3 Expressive Shared Axis X transition for forward and standard back navigation.
 * Spatial motion uses the expressive spatial spring while alpha uses critically damped effects springs.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun sharedAxisTransition(
    motion: MotionScheme,
    forward: Boolean,
    layoutDirection: LayoutDirection,
    distance: Int,
): ContentTransform {
    val exitSign = sharedAxisExitSign(forward, layoutDirection)
    val slide = motion.defaultSpatialSpec<IntOffset>()
    val enter = fadeIn(motion.defaultEffectsSpec()) + slideInHorizontally(slide) { -exitSign * distance }
    val exit = fadeOut(motion.fastEffectsSpec()) + slideOutHorizontally(slide) { exitSign * distance }
    return enter togetherWith exit
}

/**
 * Material 3 Expressive predictive back transition for within-stack pops.
 * Follows the active swipe edge and pairs the spatial spring with slowEffectsSpec fade-out so
 * scrubbing via SeekableTransitionState keeps the exiting screen legible until halfway through
 * and dissolves it cleanly without a sharp-edged floating rectangle or pop-out at commit.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun sharedAxisPredictivePop(
    motion: MotionScheme,
    @NavigationEvent.SwipeEdge swipeEdge: Int,
    layoutDirection: LayoutDirection,
    distance: Int,
): ContentTransform {
    val exitSign = predictivePopExitSign(swipeEdge, layoutDirection)
    val slide = motion.defaultSpatialSpec<IntOffset>()
    val enter = fadeIn(motion.defaultEffectsSpec()) + slideInHorizontally(slide) { -exitSign * distance }
    val exit = fadeOut(motion.slowEffectsSpec()) + slideOutHorizontally(slide) { exitSign * distance }
    return enter togetherWith exit
}
