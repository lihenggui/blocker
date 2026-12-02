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

package com.merxury.blocker.core.designsystem

import androidx.compose.animation.core.FloatExponentialDecaySpec
import androidx.compose.animation.core.generateDecayAnimationSpec
import androidx.compose.animation.core.tween
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.saveable.SaverScope
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.designsystem.component.CollapsingHeaderState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test

class CollapsingHeaderStateTest {
    @Test
    fun givenZeroHeroHeight_whenMeasured_thenReportsCollapsedSoPinnedTitleShows() {
        val state = CollapsingHeaderState(initialCollapsedFraction = 0f)
        state.updateHeightOffsetLimit(0)

        assertThat(state.collapsedFraction).isEqualTo(1f)
        assertThat(state.isCollapsed).isTrue()

        // When space becomes available again, the saved expanded fraction is restored.
        state.updateHeightOffsetLimit(200)
        assertThat(state.collapsedFraction).isEqualTo(0f)
        assertThat(state.isExpanded).isTrue()
    }

    @Test
    fun givenMeasuredHero_whenConsumingUpAndDownScroll_thenClampsWithinLimitAndReportsConsumed() {
        val state = CollapsingHeaderState()
        state.updateHeightOffsetLimit(200)

        val firstCollapse = state.consumeScroll(-80f)
        assertThat(firstCollapse).isEqualTo(-80f)
        assertThat(state.collapsedFraction).isWithin(0.001f).of(0.4f)

        val restCollapse = state.consumeScroll(-200f)
        assertThat(restCollapse).isEqualTo(-120f)
        assertThat(state.isCollapsed).isTrue()

        val expand = state.consumeScroll(250f)
        assertThat(expand).isEqualTo(200f)
        assertThat(state.isExpanded).isTrue()
    }

    @Test
    fun givenHalfCollapsedState_whenHeroHeightChangesOnResize_thenPreservesCollapsedFraction() {
        val state = CollapsingHeaderState()
        state.updateHeightOffsetLimit(200)
        state.consumeScroll(-100f)
        assertThat(state.collapsedFraction).isWithin(0.001f).of(0.5f)

        // Simulate font-scale or rotation changing the measured hero height to 320px.
        state.updateHeightOffsetLimit(320)

        assertThat(state.collapsedFraction).isWithin(0.001f).of(0.5f)
        assertThat(state.heightOffset).isWithin(0.01f).of(-160f)
    }

    @Test
    fun givenSavedState_whenRestoredAgainstNewHeroHeight_thenRestoresProportion() {
        val original = CollapsingHeaderState()
        original.updateHeightOffsetLimit(240)
        original.consumeScroll(-240f)

        val saved = with(CollapsingHeaderState.Saver) { SaverScope { true }.save(original) }
        val restored = CollapsingHeaderState.Saver.restore(requireNotNull(saved))!!
        restored.updateHeightOffsetLimit(300)

        assertThat(restored.isCollapsed).isTrue()
        assertThat(restored.heightOffset).isWithin(0.01f).of(-300f)
    }

    @Test
    fun givenRegisteredCollapseBlocker_whenActiveAndUnregistered_thenReflectsBlockedState() {
        val state = CollapsingHeaderState()
        var pulling = true
        val unregister = state.registerCollapseBlocker { pulling }

        assertThat(state.isCollapseBlocked()).isTrue()

        pulling = false
        assertThat(state.isCollapseBlocked()).isFalse()

        pulling = true
        unregister()
        assertThat(state.isCollapseBlocked()).isFalse()
    }

    @Test
    fun givenHeroHeightGrowsDuringSnap_whenSnapFinishes_thenReachesNewLimit() = runTest {
        val state = CollapsingHeaderState()
        state.updateHeightOffsetLimit(100)
        state.consumeScroll(-60f)

        var frameNanos = 0L
        val clock = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                frameNanos += 16_000_000L
                if (frameNanos == 48_000_000L) {
                    // Simulate hero growing mid-snap from 100px to 200px.
                    state.updateHeightOffsetLimit(200)
                }
                return onFrame(frameNanos)
            }
        }

        withContext(clock) {
            val job = launch {
                state.settle(
                    velocity = 0f,
                    flingAnimationSpec = null,
                    snapAnimationSpec = tween(durationMillis = 80),
                )
            }
            job.join()
        }

        assertThat(state.isCollapsed).isTrue()
        assertThat(state.heightOffset).isWithin(0.1f).of(-200f)
    }

    @Test
    fun givenExpansionFlingStartingFromCollapsed_whenAnimateToCollapsedCalled_thenCancelsFling() = runTest {
        val state = CollapsingHeaderState()
        state.updateHeightOffsetLimit(200)
        state.consumeScroll(-200f)

        val secondFrameStarted = CompletableDeferred<Unit>()
        val releaseSecondFrame = CompletableDeferred<Unit>()
        var frameCount = 0
        val clock = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                frameCount++
                if (frameCount == 2) {
                    secondFrameStarted.complete(Unit)
                    releaseSecondFrame.await()
                }
                return onFrame(frameCount * 16_000_000L)
            }
        }

        withContext(clock) {
            val flingJob = launch {
                state.settle(
                    velocity = 2000f,
                    flingAnimationSpec = FloatExponentialDecaySpec().generateDecayAnimationSpec(),
                    snapAnimationSpec = null,
                )
            }
            secondFrameStarted.await()
            // Still at collapsed boundary before the second frame advances the fling.
            state.animateToCollapsed(tween(durationMillis = 50))
            releaseSecondFrame.complete(Unit)
            flingJob.join()
        }

        assertThat(state.isCollapsed).isTrue()
        assertThat(state.heightOffset).isWithin(0.1f).of(-200f)
    }
}
