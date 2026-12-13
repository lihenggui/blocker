// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.R
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.domain.control.ComponentBlockReview
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ControlLayer
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.control.ControlRequest
import com.merxury.blocker.core.testing.repository.device.FakeInstalledAppRepository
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
        val id = ComponentId("test.app", "test.app.Backup")
        val sync = ComponentDeclaration(id, ComponentType.SERVICE, exported = true, enabledInManifest = true)
        val other = sync.copy(id = ComponentId("test.app", "test.app.Other"))
        val review = ComponentBlockReview({ setOf(id) }, FakeInstalledAppRepository())
        val request = ControlRequest(UserId.SYSTEM, listOf(sync), ControlGoal.BLOCK, setOf(ControlLayer.INTENT_FIREWALL))
        compose.setContent { BlockerTheme { ComponentBlockDialog(review) } }
        val single = async { review.review(request, batch = false) }
        testScheduler.runCurrent()
        compose.onNodeWithText(id.flatten()).assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.block_anyway)).assertExists()
        compose.onNodeWithText(compose.activity.getString(android.R.string.cancel)).performClick()
        testScheduler.runCurrent()
        assertThat(single.isCancelled).isTrue()

        val batch = async { review.review(request.copy(components = listOf(sync, other)), batch = true) }
        testScheduler.runCurrent()
        compose.onNodeWithText(compose.activity.getString(R.string.block_anyway)).assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.skip_sync_continue)).performClick()
        assertThat(batch.await().components).containsExactly(other)
    }
}
