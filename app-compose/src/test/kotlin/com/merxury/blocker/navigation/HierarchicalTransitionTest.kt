// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.navigation

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MotionScheme
import androidx.compose.ui.unit.LayoutDirection
import androidx.navigationevent.NavigationEvent
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class HierarchicalTransitionTest {
    @Test
    fun givenLtr_whenNavigatingForwardAndBack_thenExitSignMovesLeftThenRight() {
        assertThat(sharedAxisExitSign(forward = true, LayoutDirection.Ltr)).isEqualTo(-1)
        assertThat(sharedAxisExitSign(forward = false, LayoutDirection.Ltr)).isEqualTo(1)
    }

    @Test
    fun givenRtl_whenNavigatingForwardAndBack_thenExitSignMirrorsLtr() {
        assertThat(sharedAxisExitSign(forward = true, LayoutDirection.Rtl)).isEqualTo(1)
        assertThat(sharedAxisExitSign(forward = false, LayoutDirection.Rtl)).isEqualTo(-1)
    }

    @Test
    fun givenEdgeSwipe_whenPredictingBack_thenExitSignFollowsSwipeDirection() {
        assertThat(predictivePopExitSign(NavigationEvent.EDGE_LEFT, LayoutDirection.Ltr)).isEqualTo(1)
        assertThat(predictivePopExitSign(NavigationEvent.EDGE_RIGHT, LayoutDirection.Ltr)).isEqualTo(-1)
        assertThat(predictivePopExitSign(NavigationEvent.EDGE_LEFT, LayoutDirection.Rtl)).isEqualTo(1)
        assertThat(predictivePopExitSign(NavigationEvent.EDGE_RIGHT, LayoutDirection.Rtl)).isEqualTo(-1)
    }

    @Test
    fun givenNonEdgeSwipe_whenPredictingBack_thenExitSignFallsBackToStandardPopDirection() {
        assertThat(predictivePopExitSign(NavigationEvent.EDGE_NONE, LayoutDirection.Ltr)).isEqualTo(1)
        assertThat(predictivePopExitSign(NavigationEvent.EDGE_NONE, LayoutDirection.Rtl)).isEqualTo(-1)
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Test
    fun whenBuildingSharedAxisTransitions_thenBothEnterAndExitAreDefined() {
        val motion = MotionScheme.expressive()
        val forward = sharedAxisTransition(motion, forward = true, LayoutDirection.Ltr, distance = 90)
        val pop = sharedAxisTransition(motion, forward = false, LayoutDirection.Ltr, distance = 90)
        val predictive = sharedAxisPredictivePop(motion, NavigationEvent.EDGE_RIGHT, LayoutDirection.Ltr, distance = 90)

        assertThat(forward.targetContentEnter).isNotNull()
        assertThat(forward.initialContentExit).isNotNull()
        assertThat(pop.targetContentEnter).isNotNull()
        assertThat(pop.initialContentExit).isNotNull()
        assertThat(predictive.targetContentEnter).isNotNull()
        assertThat(predictive.initialContentExit).isNotNull()
    }
}
