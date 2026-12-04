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

package com.merxury.blocker.core.ui.component

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class SwitchRequestsTest {
    // The switch state the cache holds for the component; on at first.
    private val cached = MutableStateFlow<Boolean?>(true)

    // A change that blocks the component in the cache, as the repository stores what it reads back.
    private val block: suspend () -> Unit = { cached.value = false }

    // The watches of the cache run at once, as on the main thread of a screen.
    private fun test(body: suspend TestScope.(SwitchRequests<String>) -> Unit) = runTest(UnconfinedTestDispatcher()) {
        body(SwitchRequests(backgroundScope))
    }

    @Test
    fun givenSwitchTurned_whenItsChangeRuns_thenItShowsTheTargetAndRuns() = test { switches ->
        val gate = CompletableDeferred<Unit>()

        switches.turn("a", target = false, cached = cached) { gate.await() }

        assertThat(switches.requests.value).containsExactly("a", SwitchRequest(target = false))
        assertThat(switches.isRunning("a")).isTrue()
        assertThat(switches.isRunning("b")).isFalse()
        gate.complete(Unit)
    }

    @Test
    fun givenChangeThatChangedTheCache_whenItEnds_thenItShowsTheStateReadBack() = test { switches ->
        switches.turn("a", target = false, cached = cached, change = block)

        assertThat(switches.requests.value).containsExactly("a", SwitchRequest(target = false, ended = true))
        assertThat(switches.isRunning("a")).isFalse()
    }

    @Test
    fun givenRefusedChange_whenItEnds_thenTheCacheShowsAtOnce() = test { switches ->
        switches.turn("a", target = false, cached = cached) {}

        assertThat(switches.requests.value).isEmpty()
    }

    @Test
    fun givenUnreadableCache_whenTheChangeEnds_thenTheCacheShowsAtOnce() = test { switches ->
        val unreadable = flow<Boolean?> { throw IOException("cache unreadable") }

        switches.turn("a", target = false, cached = unreadable) {}

        assertThat(switches.requests.value).isEmpty()
    }

    @Test
    fun givenEndedRequest_whenTheRowHasSeenTheCacheCatchUp_thenItGoes() = test { switches ->
        switches.turn("a", target = false, cached = cached, change = block)

        switches.settle("a", SwitchRequest(target = false, ended = true))

        assertThat(switches.requests.value).isEmpty()
    }

    @Test
    fun givenEndedRequest_whenTheCacheShowsANewerState_thenItGoesWithoutTheRow() = test { switches ->
        switches.turn("a", target = false, cached = cached, change = block)

        // Another screen enabled it again before the row showed the block.
        cached.value = true

        assertThat(switches.requests.value).isEmpty()
    }

    @Test
    fun givenEndedRequest_whenTheComponentLeavesTheCache_thenItGoes() = test { switches ->
        switches.turn("a", target = false, cached = cached, change = block)

        cached.value = null

        assertThat(switches.requests.value).isEmpty()
    }

    @Test
    fun givenEndedRequest_whenTheCacheCannotBeWatched_thenItGoes() = test { switches ->
        var state = true
        val failingWatch = flow<Boolean?> {
            emit(state)
            if (!state) throw IOException("cache unreadable")
        }

        switches.turn("a", target = false, cached = failingWatch) { state = false }

        assertThat(switches.requests.value).isEmpty()
    }

    @Test
    fun givenNewerRequest_whenTheRowSettlesTheOldOne_thenTheNewerOneStays() = test { switches ->
        switches.turn("a", target = false, cached = cached, change = block)
        switches.turn("a", target = true, cached = cached) { cached.value = true }

        switches.settle("a", SwitchRequest(target = false, ended = true))

        assertThat(switches.requests.value).containsExactly("a", SwitchRequest(target = true, ended = true))
    }

    @Test
    fun givenRunningRequest_whenTheRowSettlesIt_thenItStaysUntilItEnds() = test { switches ->
        val gate = CompletableDeferred<Unit>()
        switches.turn("a", target = false, cached = cached) { gate.await() }

        switches.settle("a", SwitchRequest(target = false))

        assertThat(switches.requests.value).containsExactly("a", SwitchRequest(target = false))
        gate.complete(Unit)
    }

    @Test
    fun givenRestartedChange_whenTheOldWatchWouldFire_thenTheRunningRequestStays() = test { switches ->
        val gate = CompletableDeferred<Unit>()
        switches.turn("a", target = false, cached = cached, change = block)
        switches.turn("a", target = true, cached = cached) { gate.await() }

        cached.value = true

        assertThat(switches.requests.value).containsExactly("a", SwitchRequest(target = true))
        gate.complete(Unit)
    }
}
