// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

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

    @Test
    fun givenSyncService_whenCancellingThenReviewingABatch_thenOnlyOrdinaryServiceProceeds() = runTest {
        val fixture = BlockConfirmationFixture(backgroundScope)
        val viewModel = fixture.viewModel(compose.activity.viewModelStore)
        compose.setContent {
            val state by viewModel.uiState.collectAsStateWithLifecycle()
            BlockerTheme { ComponentBlockDialog(state.blockDialog, viewModel::onBlockDecision) }
        }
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
        compose.onNodeWithText(compose.activity.getString(R.string.block_anyway)).assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.skip_sync_continue)).performClick()
        batch.outcomes.await()
        assertThat(fixture.components.requests.single().components).containsExactly(fixture.other)
    }
}
