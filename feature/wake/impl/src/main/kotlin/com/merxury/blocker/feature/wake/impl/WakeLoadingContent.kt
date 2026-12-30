// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.feature.wake.impl

import androidx.compose.animation.Crossfade
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.merxury.blocker.core.ui.screen.LoadingScreen

/** Shows the loading indicator until [content] has something to show, then fades to it. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun WakeLoadingContent(loading: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Crossfade(
        targetState = loading,
        modifier = modifier,
        animationSpec = MaterialTheme.motionScheme.slowEffectsSpec(),
        label = "Wake content",
    ) { isLoading ->
        if (isLoading) LoadingScreen() else content()
    }
}
