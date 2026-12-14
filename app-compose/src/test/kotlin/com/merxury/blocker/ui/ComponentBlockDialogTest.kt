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

package com.merxury.blocker.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.BlockConfirmationFixture
import com.merxury.blocker.R
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.domain.control.BatchKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ControlGoal
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35, 36], qualifiers = "zh-rCN")
class ComponentBlockDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun showDialog(fixture: BlockConfirmationFixture) {
        val viewModel = fixture.viewModel(compose.activity.viewModelStore)
        compose.setContent {
            val state by viewModel.uiState.collectAsStateWithLifecycle()
            BlockerTheme { ComponentBlockDialog(state.blockDialog, viewModel::onBlockDecision) }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenOneSyncService_whenSelectionSizeChanges_thenSummaryUsesTotalForPlural() = runTest {
        val fixture = BlockConfirmationFixture(backgroundScope)
        showDialog(fixture)
        val key = BatchKey.Search(UserId.SYSTEM)
        val onlySync = checkNotNull(fixture.runner.reserve(key, ControlGoal.BLOCK, listOf(fixture.sync.id)))
        fixture.runner.start(onlySync, listOf(fixture.sync), fixture.layers)
        testScheduler.runCurrent()
        compose.onNodeWithText("Blocker will skip the only selected component.").assertExists()
        compose.onNodeWithText(compose.activity.getString(android.R.string.ok)).performClick()
        testScheduler.runCurrent()
        assertThat(onlySync.outcomes.isCancelled).isTrue()

        val mixed = fixture.reserve(key)
        fixture.runner.start(mixed, listOf(fixture.sync, fixture.other), fixture.layers)
        testScheduler.runCurrent()
        compose.onNodeWithText("Blocker will skip 1 of the 2 selected components.").assertExists()
        compose.onNodeWithText(compose.activity.getString(android.R.string.cancel)).performClick()
        testScheduler.runCurrent()
        assertThat(mixed.outcomes.isCancelled).isTrue()
        assertThat(fixture.components.requests).isEmpty()
    }

    @Test
    fun givenSyncService_whenCancellingThenReviewingABatch_thenOnlyOrdinaryServiceProceeds() = runTest {
        val fixture = BlockConfirmationFixture(backgroundScope)
        showDialog(fixture)
        val single = async { fixture.blockOne() }
        testScheduler.runCurrent()
        compose.onNodeWithText(fixture.sync.id.flatten()).assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.block_anyway)).assertExists()
        compose.onNodeWithText(compose.activity.getString(android.R.string.cancel)).performClick()
        testScheduler.runCurrent()
        assertThat(single.isCancelled).isTrue()
        assertThat(fixture.components.requests).isEmpty()

        val batch = fixture.reserve(BatchKey.Search(UserId.SYSTEM))
        fixture.runner.start(batch, listOf(fixture.sync, fixture.other), fixture.layers)
        testScheduler.runCurrent()
        compose.onNodeWithText("已选择 2 个组件，将跳过以下 1 个同步服务。").assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.block_anyway)).assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.skip_sync_continue)).performClick()
        batch.outcomes.await()
        assertThat(fixture.components.requests.single().components).containsExactly(fixture.other)
    }
}
