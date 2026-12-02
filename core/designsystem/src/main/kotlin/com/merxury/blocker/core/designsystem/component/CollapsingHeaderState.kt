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

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.DecayAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * State holder for a collapsing hero header.
 *
 * Unlike pixel-based savers, [Saver] stores only [collapsedFraction] (`0f..1f`), so configuration
 * changes (rotation, split-screen, font scale, or status bar inset changes) restore the same
 * visual collapse ratio against the newly measured hero height.
 */
@Stable
class CollapsingHeaderState(
    initialCollapsedFraction: Float = 0f,
) {
    private var pendingRestoreFraction: Float? = initialCollapsedFraction.coerceIn(0f, 1f)
    private var hasMeasuredLimit by mutableStateOf(false)
    private var heroTooShortForTitle by mutableStateOf(false)
    private var activeAnimationJob: Job? = null
    private val collapseBlockers = linkedSetOf<() -> Boolean>()

    /**
     * Negative limit equal to `-heroHeightPx` once the collapsible hero has been measured.
     */
    var heightOffsetLimit: Float by mutableFloatStateOf(0f)
        private set

    /**
     * Current vertical offset in `[heightOffsetLimit, 0f]`.
     * `0f` means fully expanded; [heightOffsetLimit] means fully collapsed.
     */
    var heightOffset: Float by mutableFloatStateOf(0f)
        internal set

    /**
     * Collapse progress in `[0f, 1f]`, where `0f` is fully expanded and `1f` is fully collapsed.
     * When measured with zero available hero height (for example in a very short window),
     * reports `1f` so the pinned top bar reveals its title.
     */
    val collapsedFraction: Float
        get() {
            val limit = heightOffsetLimit
            if (limit >= 0f) {
                return if (hasMeasuredLimit) 1f else (pendingRestoreFraction ?: 0f)
            }
            if (heightOffset == 0f) return 0f
            return (heightOffset / limit).coerceIn(0f, 1f)
        }

    /**
     * Effective collapse fraction used to reveal the pinned top bar title. Matches
     * [collapsedFraction], except when the window is too short for the hero to fit a single
     * title line, in which case it returns `1f` so the pinned title stays readable.
     */
    val pinnedTitleFraction: Float
        get() = if (heroTooShortForTitle) 1f else collapsedFraction

    /**
     * Expansion progress in `[0f, 1f]`, where `1f` is fully expanded and `0f` is fully collapsed.
     */
    val expandedFraction: Float
        get() = 1f - collapsedFraction

    val isExpanded: Boolean
        get() = collapsedFraction <= SETTLED_EPSILON

    val isCollapsed: Boolean
        get() = collapsedFraction >= 1f - SETTLED_EPSILON

    /**
     * Updates [heightOffsetLimit] from the measured hero height in pixels while keeping the
     * current [collapsedFraction] intact across layout/configuration changes.
     */
    fun updateHeightOffsetLimit(
        collapsibleHeightPx: Int,
        tooShortForTitle: Boolean = false,
    ) {
        heroTooShortForTitle = tooShortForTitle
        val newLimit = -collapsibleHeightPx.coerceAtLeast(0).toFloat()
        if (hasMeasuredLimit && newLimit == heightOffsetLimit) return
        val currentFraction = pendingRestoreFraction ?: collapsedFraction
        hasMeasuredLimit = true
        heightOffsetLimit = newLimit
        if (newLimit < 0f) {
            pendingRestoreFraction = null
            heightOffset = if (currentFraction == 0f) {
                0f
            } else {
                (newLimit * currentFraction).coerceIn(newLimit, 0f)
            }
        } else {
            pendingRestoreFraction = currentFraction
            heightOffset = 0f
        }
    }

    /**
     * Applies a vertical scroll delta (`< 0` collapses, `> 0` expands) and returns the amount
     * actually consumed.
     */
    fun consumeScroll(deltaY: Float): Float {
        if (heightOffsetLimit >= 0f || deltaY == 0f) return 0f
        val oldOffset = heightOffset
        val newOffset = (oldOffset + deltaY).coerceIn(heightOffsetLimit, 0f)
        heightOffset = newOffset
        return newOffset - oldOffset
    }

    /**
     * Registers a predicate that temporarily blocks upward collapse (e.g. while an inner
     * pull-to-refresh indicator is actively pulled down). Returns a handle to unregister.
     */
    fun registerCollapseBlocker(blocker: () -> Boolean): () -> Unit {
        collapseBlockers.add(blocker)
        return { collapseBlockers.remove(blocker) }
    }

    internal fun isCollapseBlocked(): Boolean = collapseBlockers.any { it() }

    /**
     * Synchronously cancels any in-flight fling or snap animation without touching sibling
     * coroutines in the caller's scope.
     */
    fun cancelAnimation() {
        activeAnimationJob?.cancel()
        activeAnimationJob = null
    }

    /**
     * Consumes remaining fling [velocity] with [flingAnimationSpec], then snaps to the nearest
     * settled state (`0f` or [heightOffsetLimit]) with [snapAnimationSpec] if left halfway.
     *
     * Returns the vertical velocity consumed.
     */
    suspend fun settle(
        velocity: Float,
        flingAnimationSpec: DecayAnimationSpec<Float>?,
        snapAnimationSpec: AnimationSpec<Float>?,
    ): Float {
        if (heightOffsetLimit >= 0f) return 0f
        if (isExpanded && velocity >= -1f) {
            heightOffset = 0f
            return 0f
        }
        if (isCollapsed && velocity <= 1f) {
            heightOffset = heightOffsetLimit
            return 0f
        }
        var remainingVelocity = velocity
        runAnimation {
            if (flingAnimationSpec != null && abs(velocity) > 1f) {
                var lastValue = 0f
                AnimationState(
                    initialValue = 0f,
                    initialVelocity = velocity,
                ).animateDecay(flingAnimationSpec) {
                    val delta = value - lastValue
                    val consumed = consumeScroll(delta)
                    lastValue = value
                    remainingVelocity = this.velocity
                    if (abs(delta - consumed) > 0.5f) {
                        this.cancelAnimation()
                    }
                }
            }
            if (snapAnimationSpec != null && heightOffset < 0f && heightOffset > heightOffsetLimit) {
                val targetFraction = if (collapsedFraction < 0.5f) 0f else 1f
                AnimationState(initialValue = collapsedFraction).animateTo(
                    targetValue = targetFraction,
                    animationSpec = snapAnimationSpec,
                ) {
                    applyFraction(value)
                }
            }
        }
        return velocity - remainingVelocity
    }

    /** Smoothly collapses the hero header using [animationSpec]. */
    suspend fun animateToCollapsed(
        animationSpec: AnimationSpec<Float> = DefaultCollapsingHeaderSnapSpec,
    ) {
        cancelAnimation()
        if (heightOffsetLimit >= 0f) {
            pendingRestoreFraction = 1f
            return
        }
        if (isCollapsed) {
            heightOffset = heightOffsetLimit
            return
        }
        runAnimation {
            AnimationState(initialValue = collapsedFraction).animateTo(
                targetValue = 1f,
                animationSpec = animationSpec,
            ) {
                applyFraction(value)
            }
        }
    }

    /** Smoothly expands the hero header using [animationSpec]. */
    suspend fun animateToExpanded(
        animationSpec: AnimationSpec<Float> = DefaultCollapsingHeaderSnapSpec,
    ) {
        cancelAnimation()
        if (heightOffsetLimit >= 0f) {
            pendingRestoreFraction = 0f
            return
        }
        if (isExpanded) {
            heightOffset = 0f
            return
        }
        runAnimation {
            AnimationState(initialValue = collapsedFraction).animateTo(
                targetValue = 0f,
                animationSpec = animationSpec,
            ) {
                applyFraction(value)
            }
        }
    }

    private fun applyFraction(fraction: Float) {
        val clampedFraction = fraction.coerceIn(0f, 1f)
        val limit = heightOffsetLimit
        heightOffset = if (limit < 0f) {
            (limit * clampedFraction).coerceIn(limit, 0f)
        } else {
            pendingRestoreFraction = clampedFraction
            0f
        }
    }

    private suspend fun runAnimation(block: suspend () -> Unit) {
        activeAnimationJob?.cancel()
        coroutineScope {
            val job = launch { block() }
            activeAnimationJob = job
            try {
                job.join()
            } finally {
                if (activeAnimationJob === job) {
                    activeAnimationJob = null
                }
            }
        }
    }

    companion object {
        private const val SETTLED_EPSILON = 0.005f

        val Saver: Saver<CollapsingHeaderState, Float> = Saver(
            save = {
                val raw = if (it.heightOffsetLimit < 0f) {
                    it.collapsedFraction
                } else {
                    it.pendingRestoreFraction ?: 0f
                }
                if (raw < 0.5f) 0f else 1f
            },
            restore = { CollapsingHeaderState(initialCollapsedFraction = it) },
        )
    }
}

/**
 * Critically damped spring used to settle bounded collapsing headers without rebounding off
 * their expanded/collapsed limits, matching Material 3 top app bar settling physics.
 */
internal val DefaultCollapsingHeaderSnapSpec: AnimationSpec<Float> = spring(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = Spring.StiffnessMediumLow,
)

/**
 * Provides the nearest ancestor [CollapsingHeaderState] so inner scrollables such as
 * [BlockerPullToRefreshBox] can coordinate expansion and pull-to-refresh seamlessly.
 */
val LocalCollapsingHeaderState = compositionLocalOf<CollapsingHeaderState?> { null }

/** Remembers a [CollapsingHeaderState] across configuration changes and process recreation. */
@Composable
fun rememberCollapsingHeaderState(
    initialCollapsedFraction: Float = 0f,
): CollapsingHeaderState = rememberSaveable(saver = CollapsingHeaderState.Saver) {
    CollapsingHeaderState(initialCollapsedFraction = initialCollapsedFraction)
}
