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

package com.merxury.blocker.core.privileged

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.privileged.CallFailure
import com.merxury.blocker.core.model.privileged.CallResult
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.privileged.UnavailableReason
import com.merxury.blocker.core.privileged.calls.ForceStop
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private val CALL = ForceStop("com.example", UserId(0))

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RootWithShizukuFallbackTransportTest {

    private val scope = TestScope(UnconfinedTestDispatcher())
    private val root = FakeTransport()
    private val shizuku = FakeTransport()

    private fun TestScope.transport() = RootWithShizukuFallbackTransport(root, shizuku, backgroundScope)

    @Test
    fun givenDirectRootSucceeds_whenConnect_thenUsesDirectRootWithoutTouchingShizuku() = scope.runTest {
        val transport = transport()

        assertThat(transport.connect()).isEqualTo(ChannelState.Ready(PrivilegedIdentity.ROOT))
        assertThat(transport.execute(CALL)).isEqualTo(CallResult.Success(Unit))
        assertThat(root.acquireCount).isEqualTo(1)
        assertThat(root.sent).containsExactly(CALL)
        assertThat(shizuku.acquireCount).isEqualTo(0)
        assertThat(shizuku.sent).isEmpty()
    }

    @Test
    fun givenDirectRootDeniedAndShizukuProvidesRoot_whenConnect_thenUsesShizukuAndStaysOnIt() = scope.runTest {
        root.acquireResult = ChannelState.Unavailable(UnavailableReason.DENIED)
        shizuku.acquireResult = ChannelState.Ready(PrivilegedIdentity.ROOT)
        val transport = transport()

        assertThat(transport.connect()).isEqualTo(ChannelState.Ready(PrivilegedIdentity.ROOT))
        assertThat(transport.execute(CALL)).isEqualTo(CallResult.Success(Unit))
        // Subsequent connect reuses the active Shizuku fallback without retrying traditional su.
        assertThat(transport.connect()).isEqualTo(ChannelState.Ready(PrivilegedIdentity.ROOT))

        assertThat(root.acquireCount).isEqualTo(1)
        assertThat(shizuku.acquireCount).isEqualTo(1)
        assertThat(shizuku.sent).containsExactly(CALL)
    }

    @Test
    fun givenDirectRootDeniedAndShizukuProvidesSystem_whenConnect_thenFallsBackToShizuku() = scope.runTest {
        root.acquireResult = ChannelState.Unavailable(UnavailableReason.DENIED)
        shizuku.acquireResult = ChannelState.Ready(PrivilegedIdentity.SYSTEM)
        val transport = transport()

        assertThat(transport.connect()).isEqualTo(ChannelState.Ready(PrivilegedIdentity.SYSTEM))
        assertThat(transport.execute(CALL)).isEqualTo(CallResult.Success(Unit))
        assertThat(shizuku.sent).containsExactly(CALL)
    }

    @Test
    fun givenDirectRootDeniedAndShizukuProvidesShellOnly_whenConnect_thenReportsRootDenied() = scope.runTest {
        root.acquireResult = ChannelState.Unavailable(UnavailableReason.DENIED)
        shizuku.acquireResult = ChannelState.Ready(PrivilegedIdentity.SHELL)
        val transport = transport()

        assertThat(transport.connect()).isEqualTo(ChannelState.Unavailable(UnavailableReason.DENIED))
        assertThat(transport.state.value).isEqualTo(ChannelState.Unavailable(UnavailableReason.DENIED))
        assertThat(transport.executeIfReady(CALL)).isEqualTo(CallResult.Failure(CallFailure.ChannelUnavailable))
        assertThat(shizuku.sent).isEmpty()
    }

    @Test
    fun givenShizukuFallbackActive_whenShizukuDropsToShell_thenFallbackBecomesUnavailable() = scope.runTest {
        root.acquireResult = ChannelState.Unavailable(UnavailableReason.DENIED)
        shizuku.acquireResult = ChannelState.Ready(PrivilegedIdentity.ROOT)
        val transport = transport()
        assertThat(transport.connect()).isEqualTo(ChannelState.Ready(PrivilegedIdentity.ROOT))

        shizuku.acquireResult = ChannelState.Ready(PrivilegedIdentity.SHELL)
        shizuku.connect()

        assertThat(transport.state.value).isEqualTo(ChannelState.Unavailable(UnavailableReason.DENIED))
        assertThat(transport.isConnectionCurrent()).isFalse()
    }

    @Test
    fun givenShizukuFallbackActive_whenShizukuDies_thenFallbackReflectsNotRunning() = scope.runTest {
        root.acquireResult = ChannelState.Unavailable(UnavailableReason.DENIED)
        shizuku.acquireResult = ChannelState.Ready(PrivilegedIdentity.ROOT)
        val transport = transport()
        assertThat(transport.connect()).isEqualTo(ChannelState.Ready(PrivilegedIdentity.ROOT))

        shizuku.throwOnSend = ChannelLostException(UnavailableReason.NOT_RUNNING, "Shizuku stopped")
        assertThat(transport.execute(CALL)).isEqualTo(CallResult.Failure(CallFailure.ChannelUnavailable))
        assertThat(transport.state.value).isEqualTo(ChannelState.Unavailable(UnavailableReason.NOT_RUNNING))
    }

    @Test
    fun givenDirectRootDenied_whenShizukuLaterBecomesRootCapable_thenPromotesToShizuku() = scope.runTest {
        root.acquireResult = ChannelState.Unavailable(UnavailableReason.DENIED)
        shizuku.acquireResult = ChannelState.Unavailable(UnavailableReason.NOT_RUNNING)
        val transport = transport()
        assertThat(transport.connect()).isEqualTo(ChannelState.Unavailable(UnavailableReason.DENIED))

        shizuku.acquireResult = ChannelState.Ready(PrivilegedIdentity.ROOT)
        shizuku.connect()

        assertThat(transport.state.value).isEqualTo(ChannelState.Ready(PrivilegedIdentity.ROOT))
        assertThat(transport.executeIfReady(CALL)).isEqualTo(CallResult.Success(Unit))
        assertThat(shizuku.sent).containsExactly(CALL)
    }

    @Test
    fun givenShizukuAlreadyNotRunningAndNoBinder_whenConnectAgain_thenSkipsRedundantShizukuWait() = scope.runTest {
        root.acquireResult = ChannelState.Unavailable(UnavailableReason.DENIED)
        shizuku.acquireResult = ChannelState.Unavailable(UnavailableReason.NOT_RUNNING)
        var binderAlive = false
        val transport = RootWithShizukuFallbackTransport(root, shizuku, backgroundScope) { binderAlive }

        assertThat(transport.connect()).isEqualTo(ChannelState.Unavailable(UnavailableReason.DENIED))
        assertThat(shizuku.acquireCount).isEqualTo(1)

        // Second connect does not re-wait on Shizuku while its binder is still absent.
        assertThat(transport.connect()).isEqualTo(ChannelState.Unavailable(UnavailableReason.DENIED))
        assertThat(shizuku.acquireCount).isEqualTo(1)

        // Once Shizuku's binder appears, connect probes Shizuku again and switches over.
        binderAlive = true
        shizuku.acquireResult = ChannelState.Ready(PrivilegedIdentity.ROOT)
        assertThat(transport.connect()).isEqualTo(ChannelState.Ready(PrivilegedIdentity.ROOT))
        assertThat(shizuku.acquireCount).isEqualTo(2)
    }
}
