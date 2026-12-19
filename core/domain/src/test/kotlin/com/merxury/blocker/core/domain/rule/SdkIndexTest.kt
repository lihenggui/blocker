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

package com.merxury.blocker.core.domain.rule

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.data.device.InstalledAppRepository
import com.merxury.blocker.core.data.repository.catalog.SdkCatalogVersion
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.privileged.UnavailableReason
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.testing.controller.FakePrivilegedChannel
import com.merxury.blocker.core.testing.repository.TestUserDataRepository
import com.merxury.blocker.core.testing.repository.defaultUserData
import com.merxury.blocker.core.testing.repository.device.FakeInstalledAppRepository
import com.merxury.blocker.core.testing.repository.device.FakeSdkCodeRepository
import com.merxury.blocker.core.testing.repository.device.FakeSelectedUserRepository
import com.merxury.blocker.core.testing.util.MainDispatcherRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test

class SdkIndexTest {
    @get:Rule
    val dispatcherRule = MainDispatcherRule()

    private val apps = FakeInstalledAppRepository()
    private val sdkCode = FakeSdkCodeRepository()
    private val userData = TestUserDataRepository().apply { sendUserData(defaultUserData) }
    private val channel = FakePrivilegedChannel(ChannelState.Ready(PrivilegedIdentity.ROOT))

    private fun TestScope.sdkIndex(installedApps: InstalledAppRepository = apps) = SdkIndex(
        installedApps = installedApps,
        sdkCode = sdkCode,
        userData = userData,
        channel = channel,
        selectedUsers = FakeSelectedUserRepository(OWNER),
        appPackageName = SELF_PACKAGE,
        ioDispatcher = dispatcherRule.testDispatcher,
        scope = backgroundScope,
    )

    @Test
    fun givenCachedDexMatches_whenObservedPassively_thenLoadsCacheWithoutScanningApks() = runTest {
        sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/3:rev1", fresh = true))
        sdkCode.cachedDexMatches[AppKey("com.alpha", OWNER)] = setOf("com.posthog.posthog.android")
        apps.sendApps(listOf(installedApp("com.alpha"), installedApp("com.beta")))
        val index = sdkIndex()

        val matches = index.matches(OWNER).first { it.isNotEmpty() }

        assertThat(matches).containsExactly("com.alpha", setOf("com.posthog.posthog.android"))
        assertThat(sdkCode.scannedDexApps).isEmpty()
    }

    @Test
    fun givenUncachedApps_whenKeepScannedStopsEarly_thenCancelsScanAndPreservesCompletedApps() = runTest {
        sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/3:rev1", fresh = true))
        val gate = CompletableDeferred<Unit>()
        sdkCode.dexIdsHandler = { app ->
            when (app.key.packageName) {
                "com.alpha" -> setOf("rule-46")

                "com.beta" -> {
                    gate.await()
                    setOf("com.posthog.posthog.android")
                }

                else -> emptySet()
            }
        }
        apps.sendApps(listOf(installedApp("com.alpha"), installedApp("com.beta")))
        val index = sdkIndex()

        val scanJob = launch { index.keepScanned(OWNER) }
        runCurrent()
        assertThat(sdkCode.scannedDexApps).containsExactly(AppKey("com.alpha", OWNER), AppKey("com.beta", OWNER)).inOrder()
        assertThat(index.state(OWNER).first()).isEqualTo(SdkIndexState.Scanning(done = 0, total = 2))

        scanJob.cancel()
        runCurrent()
        assertThat(index.state(OWNER).first()).isEqualTo(SdkIndexState.Idle)

        gate.complete(Unit)
        val resumeJob = launch { index.keepScanned(OWNER) }
        runCurrent()
        assertThat(index.state(OWNER).first()).isEqualTo(SdkIndexState.Ready(total = 2))
        assertThat(index.matches(OWNER).first()).containsExactly(
            "com.alpha",
            setOf("rule-46"),
            "com.beta",
            setOf("com.posthog.posthog.android"),
        )
        resumeJob.cancel()
    }

    @Test
    fun givenFailedApkScan_whenAccessRecoversOrNewSessionStarts_thenRetriesAndRecovers() = runTest {
        channel.setState(ChannelState.Unavailable(UnavailableReason.NOT_CHECKED))
        sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/3:rev1", fresh = true))
        var failScan = true
        sdkCode.dexIdsHandler = { if (failScan) null else setOf("rule-15") }
        apps.sendApps(listOf(installedApp("com.alpha")))
        val index = sdkIndex()

        val activeJob = launch { index.keepScanned(OWNER) }
        runCurrent()
        assertThat(index.state(OWNER).first()).isEqualTo(SdkIndexState.Ready(total = 1, failed = 1))
        assertThat(index.matches(OWNER).first()).isEmpty()

        failScan = false
        channel.setState(ChannelState.Ready(PrivilegedIdentity.ROOT))
        runCurrent()
        assertThat(index.state(OWNER).first()).isEqualTo(SdkIndexState.Ready(total = 1, failed = 0))
        assertThat(index.matches(OWNER).first()).containsExactly("com.alpha", setOf("rule-15"))
        activeJob.cancel()
    }

    @Test
    fun givenAppUpdatedOrUninstalled_whenAppsChange_thenDropsStaleDexMatches() = runTest {
        sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/3:rev1", fresh = true))
        val initial = installedApp("com.alpha")
        sdkCode.cachedDexMatches[initial.key] = setOf("com.posthog.posthog.android")
        apps.sendApps(listOf(initial))
        val index = sdkIndex()

        assertThat(index.matches(OWNER).first { it.isNotEmpty() }).containsKey("com.alpha")

        // App version update invalidates previous DEX match even while package stays installed.
        sdkCode.cachedDexMatches.clear()
        apps.sendApps(listOf(initial.copy(versionCode = initial.versionCode + 1)))
        assertThat(index.matches(OWNER).first { it.isEmpty() }).isEmpty()

        // Uninstall also keeps it absent.
        apps.sendApps(emptyList())
        assertThat(index.matches(OWNER).first()).isEmpty()
    }

    @Test
    fun givenAppDetailPopulatesCache_whenDexCacheUpdates_thenPassiveObserverPicksItUp() = runTest {
        sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/3:rev1", fresh = true))
        apps.sendApps(listOf(installedApp("com.alpha")))
        val index = sdkIndex()

        val collected = mutableListOf<Map<String, Set<String>>>()
        val job = backgroundScope.launch { index.matches(OWNER).collect { collected += it } }
        runCurrent()
        assertThat(collected.last()).isEmpty()

        sdkCode.cachedDexMatches[AppKey("com.alpha", OWNER)] = setOf("rule-15")
        sdkCode.notifyDexCacheUpdated()
        runCurrent()

        assertThat(collected.last()).containsExactly("com.alpha", setOf("rule-15"))
        assertThat(sdkCode.scannedDexApps).isEmpty()
        job.cancel()
    }

    @Test
    fun givenUpstreamAppFlowFails_whenRetrying_thenRecoversWithoutCrashingCoordinator() = runTest {
        sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/3:rev1", fresh = true))
        sdkCode.cachedDexMatches[AppKey("com.alpha", OWNER)] = setOf("rule-46")
        apps.sendApps(listOf(installedApp("com.alpha")))
        var broken = true
        val flakyApps = object : InstalledAppRepository by apps {
            override fun apps(user: UserId): Flow<List<InstalledApp>> = flow {
                check(!broken) { "Transient Room failure" }
                emitAll(apps.apps(user))
            }
        }
        val index = sdkIndex(installedApps = flakyApps)

        val collected = mutableListOf<Map<String, Set<String>>>()
        val job = backgroundScope.launch { index.matches(OWNER).collect { collected += it } }
        runCurrent()
        assertThat(collected.last()).isEmpty()

        broken = false
        advanceTimeBy(SdkIndex.RETRY_MILLIS + 100)
        runCurrent()

        assertThat(collected.last()).containsExactly("com.alpha", setOf("rule-46"))
        job.cancel()
    }
}
