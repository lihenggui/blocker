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

package com.merxury.blocker.core.domain.sdkhook

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.data.device.SdkCodeResult
import com.merxury.blocker.core.domain.applist.ReadRunningPackagesUseCase
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.privileged.CallFailure
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.sdk.SdkHookAppState
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.model.sdk.SdkHookToggleResult
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.model.sdk.SdkMatchClause
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.system.AppEnabledSetting
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.testing.controller.FakeAppControl
import com.merxury.blocker.core.testing.controller.FakePrivilegedChannel
import com.merxury.blocker.core.testing.repository.sdkhook.FakeSdkHookRepository
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.time.Instant

class SetSdkInitUseCaseTest {
    private val repository = FakeSdkHookRepository()
    private val appControl = FakeAppControl().apply { running[UserId.SYSTEM] = mutableSetOf(APP.packageName) }
    private val channel = FakePrivilegedChannel(ChannelState.Ready(PrivilegedIdentity.ROOT))
    private val setSdkInit = SetSdkInitUseCase(repository, ReadRunningPackagesUseCase(appControl, channel))
    private var waits = 0
    private var givesUp = false

    @Test
    fun givenAppInScope_whenBlocking_thenAppliesWithoutAskingForScope() = runTest {
        repository.setAppState(APP, SdkHookAppState(status = SdkHookExtensionStatus.Ready))

        assertThat(block()).isEqualTo(SdkHookToggleResult.Applied)
        assertThat(repository.scopeRequests).isEmpty()
        assertThat(waits).isEqualTo(0)
    }

    @Test
    fun givenAppOutOfScope_whenScopeIsGranted_thenFinishesTheChange() = runTest {
        repository.setAppState(APP, SdkHookAppState(status = SdkHookExtensionStatus.OutOfScope))
        repository.scopeHandler = { SdkHookExtensionStatus.Ready }

        assertThat(block()).isEqualTo(SdkHookToggleResult.Applied)
        assertThat(repository.scopeRequests).containsExactly(APP)
        assertThat(repository.toggleCalls).containsExactly(Triple(APP, SDK, true), Triple(APP, SDK, true))
    }

    @Test
    fun givenAppNotRunning_whenBlocking_thenReportsStoppedAppOnlyWhenThatIsKnown() = runTest {
        repository.setAppState(APP, SdkHookAppState(status = SdkHookExtensionStatus.Ready))
        appControl.running.clear()
        assertThat(block()).isEqualTo(SdkHookToggleResult.AppliedToStoppedApp)

        appControl.failures["runningPackages"] = CallFailure.SystemError("unreadable")
        assertThat(block()).isEqualTo(SdkHookToggleResult.Applied)
    }

    @Test
    fun givenAppOutOfScope_whenAllowing_thenDoesNotAskForScope() = runTest {
        repository.setAppState(APP, SdkHookAppState(status = SdkHookExtensionStatus.OutOfScope))

        assertThat(setInit(allow = true)).isEqualTo(SdkHookToggleResult.BlockedByStatus(SdkHookExtensionStatus.OutOfScope))
        assertThat(repository.scopeRequests).isEmpty()
        assertThat(waits).isEqualTo(0)
    }

    @Test
    fun givenAppOutOfScope_whenScopeIsRefused_thenReportsStatusAndDoesNotRetry() = runTest {
        repository.setAppState(APP, SdkHookAppState(status = SdkHookExtensionStatus.OutOfScope))

        assertThat(block()).isEqualTo(SdkHookToggleResult.BlockedByStatus(SdkHookExtensionStatus.OutOfScope))
        assertThat(repository.toggleCalls).hasSize(1)
    }

    @Test
    fun givenAppOutOfScope_whenUserGivesUpWaiting_thenDropsTheChange() = runTest {
        repository.setAppState(APP, SdkHookAppState(status = SdkHookExtensionStatus.OutOfScope))
        givesUp = true

        assertThat(block()).isNull()
        assertThat(repository.toggleCalls).hasSize(1)
    }

    @Test
    fun givenOtherBlockingStatus_whenBlocking_thenDoesNotAskForScope() = runTest {
        repository.setAppState(APP, SdkHookAppState(status = SdkHookExtensionStatus.NotActive))

        assertThat(block()).isEqualTo(SdkHookToggleResult.BlockedByStatus(SdkHookExtensionStatus.NotActive))
        assertThat(repository.scopeRequests).isEmpty()
    }

    private suspend fun block() = setInit(allow = false)

    private suspend fun setInit(allow: Boolean) = setSdkInit(installedApp, scan, match, allow) {
        waits++
        if (givesUp) null else repository.requestScope(APP)
    }

    private companion object {
        const val SDK = "com.example.ads"
        val APP = AppKey("com.example.target", UserId.SYSTEM)
        val installedApp = InstalledApp(
            key = APP,
            uid = 10123,
            label = "Target",
            versionName = "1.0",
            versionCode = 1L,
            isSystem = false,
            enabled = true,
            enabledSetting = AppEnabledSetting.DEFAULT,
            apkPath = "/data/app/base.apk",
            dataDir = "/data/user/0/com.example.target",
            firstInstallTime = Instant.fromEpochMilliseconds(1_000L),
            lastUpdateTime = Instant.fromEpochMilliseconds(1_000L),
            minSdk = 26,
            targetSdk = 35,
        )
        val match = SdkMatch(
            app = APP,
            rule = SdkRule(id = SDK, name = "Example Ads", match = listOf(SdkMatchClause(listOf("class:com.example.ads.AdsSdk")))),
            initialization = emptyList(),
            metadataReadable = true,
            startupMetadataReadable = true,
            callers = emptyList(),
            callersTruncated = false,
            apkSetRevision = "apk-rev-1",
            recognitionRevision = "rec-rev-1",
        )
        val scan = SdkCodeResult.Scanned(matches = listOf(match), supportedCount = 1, sequence = 1L, fresh = true, startupScanned = true)
    }
}
