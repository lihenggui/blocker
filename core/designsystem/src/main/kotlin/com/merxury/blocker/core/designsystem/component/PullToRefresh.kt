// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.designsystem.component

import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity

/**
 * Pull-to-refresh container using the Material 3 Expressive morphing loading indicator.
 *
 * When placed inside [BlockerCollapsingHeaderLayout], downward overscroll expands the collapsing
 * header first before engaging the refresh indicator, and pushing back up retracts an active
 * refresh indicator before collapsing the header.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BlockerPullToRefreshBox(
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val state = rememberPullToRefreshState()
    val headerState = LocalCollapsingHeaderState.current
    val flingSpec = rememberSplineBasedDecay<Float>()
    val snapSpec = DefaultCollapsingHeaderSnapSpec

    val currentIsRefreshing by rememberUpdatedState(isRefreshing)
    if (headerState != null) {
        DisposableEffect(headerState, state) {
            val unregister = headerState.registerCollapseBlocker {
                !currentIsRefreshing && state.distanceFraction > 0f
            }
            onDispose(unregister)
        }
    }

    val preRefreshConnection = if (headerState != null) {
        remember(headerState, flingSpec, snapSpec) {
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    // PullToRefreshBox (parent) has already consumed any upward delta needed to
                    // retract an active pull gesture; collapse the header with the remainder before
                    // the inner list scrolls.
                    if (available.y < 0f && !headerState.isCollapsed) {
                        headerState.cancelAnimation()
                        val consumedY = headerState.consumeScroll(available.y)
                        return Offset(0f, consumedY)
                    }
                    return Offset.Zero
                }

                override fun onPostScroll(
                    consumed: Offset,
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    if (available.y > 0f && !headerState.isExpanded) {
                        headerState.cancelAnimation()
                        val consumedY = headerState.consumeScroll(available.y)
                        return Offset(0f, consumedY)
                    }
                    return Offset.Zero
                }

                override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                    if (available.y > 0f && !headerState.isExpanded) {
                        val consumedY = headerState.settle(
                            velocity = available.y,
                            flingAnimationSpec = flingSpec,
                            snapAnimationSpec = snapSpec,
                        )
                        return Velocity(0f, consumedY)
                    }
                    return Velocity.Zero
                }
            }
        }
    } else {
        null
    }

    PullToRefreshBox(
        isRefreshing = isRefreshing,
        onRefresh = onRefresh,
        modifier = modifier,
        state = state,
        indicator = {
            PullToRefreshDefaults.LoadingIndicator(
                state = state,
                isRefreshing = isRefreshing,
                modifier = Modifier.align(Alignment.TopCenter),
            )
        },
        content = {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (preRefreshConnection != null) {
                            Modifier.nestedScroll(preRefreshConnection)
                        } else {
                            Modifier
                        },
                    ),
                content = content,
            )
        },
    )
}
