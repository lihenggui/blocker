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

package com.merxury.blocker.core.domain.control

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ComponentStatus
import com.merxury.blocker.core.model.component.ControlLayer
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ComponentOutcome
import com.merxury.blocker.core.model.control.ControlFailure
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.control.ControlResult
import com.merxury.blocker.core.model.control.blockLayers
import com.merxury.blocker.core.model.data.ControllerType
import com.merxury.blocker.core.model.history.OperationSource
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.privileged.UnavailableReason
import com.merxury.blocker.core.testing.controller.FakePrivilegedChannel
import com.merxury.blocker.core.testing.repository.TestUserDataRepository
import com.merxury.blocker.core.testing.repository.defaultUserData
import com.merxury.blocker.core.testing.repository.device.FakeComponentStatusRepository
import com.merxury.blocker.core.testing.repository.device.FakeInstalledAppRepository
import com.merxury.blocker.core.testing.repository.device.fakeOperationRecorder
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ControlComponentUseCaseTest {
    private val denied = ChannelState.Unavailable(UnavailableReason.DENIED)
    private val userData = TestUserDataRepository().apply { sendUserData(defaultUserData.copy(controllerType = ControllerType.SHIZUKU)) }
    private val channel = FakePrivilegedChannel(denied)
    private val components = FakeComponentStatusRepository()
    private val layersFor = GetControlLayersUseCase(userData, channel)
    private val review = ReviewComponentBlockUseCase({ error("Unexpected review") }, FakeInstalledAppRepository()) { { error("Unexpected confirmation") } }
    private val status = ComponentStatus(
        ComponentDeclaration(ComponentId("com.a", "com.a.Service"), ComponentType.SERVICE, exported = true, enabledInManifest = true),
        ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED),
    )

    @Test
    fun givenShizukuNotConnected_whenBlocking_thenLayersFollowTheIdentityItConnectsAs() = runTest {
        val expected = mapOf(
            PrivilegedIdentity.ROOT to ControlLayer.INTENT_FIREWALL,
            PrivilegedIdentity.SYSTEM to ControlLayer.INTENT_FIREWALL,
            PrivilegedIdentity.SHELL to ControlLayer.PACKAGE_MANAGER,
        )
        for ((identity, layer) in expected) {
            channel.setState(denied)
            channel.connectResult = ChannelState.Ready(identity)
            assertWithMessage("$identity").that(layersFor(ControlGoal.BLOCK)).containsExactly(layer)
        }
    }

    @Test
    fun givenShizukuRefused_whenGettingLayers_thenOnlyABlockAsksForAccess() = runTest {
        channel.connectResult = denied

        assertThat(layersFor(ControlGoal.ENABLE)).containsExactlyElementsIn(ControlLayer.entries)
        assertThat(layersFor(ControlGoal.UNBLOCK)).containsExactlyElementsIn(ControlLayer.entries)
        assertThat(channel.connectCount).isEqualTo(0)
        assertThat(layersFor(ControlGoal.BLOCK)).isNull()
        assertThat(channel.connectCount).isEqualTo(1)
    }

    @Test
    fun givenRootControllerTypes_whenBlocking_thenLayersNeedNoConnection() = runTest {
        for (type in ControllerType.entries - ControllerType.SHIZUKU) {
            userData.setControllerType(type)
            assertThat(layersFor(ControlGoal.BLOCK)).isEqualTo(type.blockLayers)
        }
        assertThat(channel.connectCount).isEqualTo(0)
    }

    @Test
    fun givenShizukuRefused_whenBlockingAComponent_thenItFailsAfterOneRequestAndNothingIsSent() = runTest {
        channel.connectResult = denied
        components.sendComponents(UserId.SYSTEM, listOf(status))
        val control = ControlComponentUseCase(components, layersFor, fakeOperationRecorder(), review)
        val key = ComponentKey(status.declaration.id, UserId.SYSTEM)

        val outcome = control(key, ControlGoal.BLOCK, OperationSource.APP_DETAIL, ref = null)

        assertThat(outcome).isEqualTo(
            ComponentOutcome(key, status.state, ControlResult.FAILED, mapOf(ControlLayer.PACKAGE_MANAGER to ControlFailure.ChannelUnavailable)),
        )
        assertThat(channel.connectCount).isEqualTo(1)
        assertThat(components.requests).isEmpty()
    }
}
