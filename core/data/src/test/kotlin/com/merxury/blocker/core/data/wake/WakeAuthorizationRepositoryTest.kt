// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.data.wake

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.privileged.UnavailableReason
import com.merxury.blocker.core.testing.controller.FakePrivilegedChannel
import kotlinx.coroutines.test.runTest
import org.junit.Test

class WakeAuthorizationRepositoryTest {
    private val ready = ChannelState.Ready(PrivilegedIdentity.ROOT)
    private val notChecked = ChannelState.Unavailable(UnavailableReason.NOT_CHECKED)
    private val channel = FakePrivilegedChannel(notChecked)
    private val authorization = WakeAuthorizationRepository(channel)

    @Test
    fun givenAnotherControllerIsChosen_whenItIsReadyAsTheSameIdentity_thenEmitsAgain() = runTest {
        authorization.readyIdentity.test {
            expectNoEvents()
            channel.setState(ready)
            assertThat(awaitItem()).isEqualTo(PrivilegedIdentity.ROOT)

            channel.setState(notChecked)
            expectNoEvents()
            channel.setState(ready)
            assertThat(awaitItem()).isEqualTo(PrivilegedIdentity.ROOT)
        }
    }
}
