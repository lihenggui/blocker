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

package com.merxury.blocker.core.ui.sdkhook

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SdkHookDialogHostTest {
    private val host = SdkHookDialogHost<String>()

    @Test
    fun givenWaitingDialog_whenRequestAnswers_thenReturnsAnswerAndClosesDialog() = runTest {
        val answer = CompletableDeferred<Int>()
        val result = async { host.showWhile("waiting") { answer.await() } }
        runCurrent()
        assertThat(host.dialog.value).isEqualTo("waiting")

        answer.complete(1)
        assertThat(result.await()).isEqualTo(1)
        assertThat(host.dialog.value).isNull()
    }

    @Test
    fun givenWaitingDialog_whenClosed_thenCancelsRequestAndReturnsNull() = runTest {
        val answer = CompletableDeferred<Int>()
        var cancelled = false
        val result = async {
            host.showWhile("waiting") {
                try {
                    answer.await()
                } finally {
                    cancelled = !answer.isCompleted
                }
            }
        }
        runCurrent()

        host.dialog.value = null
        assertThat(result.await()).isNull()
        assertThat(cancelled).isTrue()
    }

    @Test
    fun givenOpenDialog_whenChangesQueue_thenOnlyItsOwnerRunsUntilItCloses() = runTest {
        val ran = mutableListOf<String>()
        host.dialog.value = "a"
        launch { host.inTurn(isOwn = { it == "b" }) { ran += "b" } }
        runCurrent()
        launch { host.inTurn(isOwn = { it == "a" }) { ran += "a" } }
        runCurrent()
        assertThat(ran).containsExactly("a")

        host.dialog.value = null
        runCurrent()
        assertThat(ran).containsExactly("a", "b").inOrder()
    }

    @Test
    fun givenRunningChange_whenAnotherStarts_thenItWaitsForItsTurn() = runTest {
        val first = CompletableDeferred<Unit>()
        val ran = mutableListOf<String>()
        launch {
            host.inTurn {
                first.await()
                ran += "first"
            }
        }
        launch { host.inTurn { ran += "second" } }
        runCurrent()
        assertThat(ran).isEmpty()

        first.complete(Unit)
        runCurrent()
        assertThat(ran).containsExactly("first", "second").inOrder()
    }
}
