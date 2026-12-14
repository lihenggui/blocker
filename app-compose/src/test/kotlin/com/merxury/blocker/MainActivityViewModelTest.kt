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

package com.merxury.blocker

import androidx.lifecycle.ViewModelStore
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.domain.control.BatchKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.testing.util.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MainActivityViewModelTest {
    @get:Rule val mainDispatcher = MainDispatcherRule()

    @Test
    fun givenTwoIdenticalPrompts_whenAnOldCallbackArrives_thenOnlyTheCurrentDecisionCanWrite() = runTest {
        val fixture = BlockConfirmationFixture(backgroundScope)
        val store = ViewModelStore()
        val model = fixture.viewModel(store)
        backgroundScope.launch { model.uiState.collect() }

        val first = async { fixture.blockOne() }
        runCurrent()
        val previous = checkNotNull(model.uiState.value.blockDialog)
        model.onBlockDecision(previous, false)
        runCurrent()
        assertThat(first.isCancelled).isTrue()
        assertThat(model.uiState.value.blockDialog).isNull()

        val second = async { fixture.blockOne() }
        runCurrent()
        val current = checkNotNull(model.uiState.value.blockDialog)
        assertThat(current).isNotSameInstanceAs(previous)
        model.onBlockDecision(previous, true)
        runCurrent()
        assertThat(fixture.components.requests).isEmpty()
        assertThat(second.isCompleted).isFalse()

        model.onBlockDecision(current, true)
        runCurrent()
        second.await()
        assertThat(fixture.components.requests.single().components).containsExactly(fixture.sync)
        assertThat(model.uiState.value.blockDialog).isNull()
        store.clear()
    }

    @Test
    fun givenQueuedAndPreparingReviews_whenLastHostCloses_thenNoOldRequestCanResume() = runTest {
        val fixture = BlockConfirmationFixture(backgroundScope)
        val previous = ViewModelStore()
        fixture.viewModel(previous)
        val store = ViewModelStore()
        val model = fixture.viewModel(store)
        backgroundScope.launch { model.uiState.collect() }
        val keys = listOf(BatchKey.Search(UserId.SYSTEM), BatchKey.GeneralRules(UserId.SYSTEM), BatchKey.Search(UserId(10)))
        val runs = keys.map(fixture::reserve)
        val targets = listOf(fixture.sync, fixture.other)
        fixture.runner.start(runs[0], targets, fixture.layers)
        fixture.runner.start(runs[1], targets, fixture.layers)
        runCurrent()
        val original = checkNotNull(model.uiState.value.blockDialog)

        previous.clear()
        runCurrent()
        assertThat(model.uiState.value.blockDialog).isSameInstanceAs(original)
        store.clear()
        val replacement = ViewModelStore()
        val next = fixture.viewModel(replacement)
        backgroundScope.launch { next.uiState.collect() }
        fixture.runner.start(runs[2], targets, fixture.layers)
        runCurrent()
        assertThat(runs.all { it.outcomes.isCancelled }).isTrue()
        assertThat(keys.all { fixture.runner.current(it) == null }).isTrue()
        assertThat(next.uiState.value.blockDialog).isNull()
        assertThat(fixture.components.requests).isEmpty()

        val run = fixture.reserve(keys.first())
        fixture.runner.start(run, targets, fixture.layers)
        runCurrent()
        next.onBlockDecision(original, true)
        runCurrent()
        assertThat(next.uiState.value.blockDialog).isNotNull()
        assertThat(fixture.components.requests).isEmpty()
        replacement.clear()
        runCurrent()
        assertThat(run.outcomes.isCancelled).isTrue()
    }
}
