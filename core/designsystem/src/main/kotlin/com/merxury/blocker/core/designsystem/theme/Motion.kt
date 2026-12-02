// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.designsystem.theme

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect

/**
 * Active [SharedTransitionScope] when single-pane hero transitions are enabled, or null in
 * multi-pane layouts and standalone previews/tests.
 */
val LocalSharedTransitionScope = compositionLocalOf<SharedTransitionScope?> { null }

/**
 * Active [AnimatedVisibilityScope] provided by the current navigation entry, or null outside
 * navigation transitions.
 */
val LocalNavAnimatedVisibilityScope = compositionLocalOf<AnimatedVisibilityScope?> { null }

/** Shared-element key matching an app's icon across list rows and the app detail header. */
fun appIconSharedElementKey(packageName: String): String = "app-icon:$packageName"

/**
 * Applies a shared-element modifier driven by the theme's expressive spatial spring when both
 * [LocalSharedTransitionScope] and [LocalNavAnimatedVisibilityScope] are available and [enabled].
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun Modifier.sharedElementIfAvailable(key: Any, enabled: Boolean = true): Modifier {
    if (!enabled) return this
    val sharedScope = LocalSharedTransitionScope.current ?: return this
    val animatedScope = LocalNavAnimatedVisibilityScope.current ?: return this
    val boundsSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Rect>()
    return with(sharedScope) {
        sharedElement(
            sharedContentState = rememberSharedContentState(key = key),
            animatedVisibilityScope = animatedScope,
            boundsTransform = { _, _ -> boundsSpec },
        )
    }
}

/**
 * Animates lazy list item appearance, removal, and placement using the theme's Material 3
 * Expressive motion scheme.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun Modifier.animateExpressiveItem(scope: LazyItemScope): Modifier = with(scope) {
    val motion = MaterialTheme.motionScheme
    animateItem(
        fadeInSpec = motion.defaultEffectsSpec(),
        placementSpec = motion.defaultSpatialSpec(),
        fadeOutSpec = motion.defaultEffectsSpec(),
    )
}
