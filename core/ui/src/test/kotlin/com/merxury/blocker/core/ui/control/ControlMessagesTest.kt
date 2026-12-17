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

package com.merxury.blocker.core.ui.control

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ControlLayer
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ComponentOutcome
import com.merxury.blocker.core.model.control.ControlFailure
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.control.ControlResult
import org.junit.Test

class ControlMessagesTest {
    private val id = ComponentId("com.example.app", "com.example.app.Main")
    private val key = ComponentKey(id, UserId(0))

    @Test
    fun givenSkippedOutcomeWithStateNotConfirmed_whenConvertingToMessages_thenReportsNotChanged() {
        val outcome = ComponentOutcome(
            key = key,
            state = ControlState.UNKNOWN,
            result = ControlResult.SKIPPED,
            failures = mapOf(ControlLayer.PACKAGE_MANAGER to ControlFailure.StateNotConfirmed),
        )

        assertThat(outcome.toMessage(id, ControlGoal.BLOCK)).isEqualTo(
            ControlMessage.ComponentNotChanged(name = id.simpleName, goal = ControlGoal.BLOCK),
        )
        assertThat(batchSummary(listOf(outcome))).isEqualTo(
            ControlMessage.BatchDone(notChanged = 1),
        )
    }

    @Test
    fun givenSkippedOutcomeForProtectedFirewallComponent_whenConvertingToMessages_thenPreservesProtectionMessage() {
        val outcome = ComponentOutcome(
            key = key,
            state = ControlState.UNKNOWN,
            result = ControlResult.SKIPPED,
            failures = mapOf(ControlLayer.INTENT_FIREWALL to ControlFailure.FirewallProtectedComponent),
        )

        assertThat(outcome.toMessage(id, ControlGoal.BLOCK)).isEqualTo(ControlMessage.FirewallSelfBlockRefused)
        assertThat(batchSummary(listOf(outcome))).isEqualTo(
            ControlMessage.BatchDone(notChanged = 0, firewallSelfBlockRefused = true),
        )
    }
}
