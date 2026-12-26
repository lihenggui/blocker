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

package com.merxury.blocker.feature.appdetail.impl

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.data.device.SdkCodeResult
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.sdk.SdkEntryPoint
import com.merxury.blocker.core.model.sdk.SdkHookAppState
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.model.sdk.SdkHookToggleResult
import com.merxury.blocker.core.model.sdk.SdkInitialization
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.model.sdk.SdkMatchClause
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkStartup
import com.merxury.blocker.core.testing.util.MainDispatcherRule
import com.merxury.blocker.core.ui.sdkhook.SdkHookDialog
import com.merxury.blocker.feature.appdetail.api.navigation.AppDetailTabs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SdkHookViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val validRuntimeId = "a".repeat(64)

    private fun TestScope.show(fixture: AppDetailFixture) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { fixture.list.uiState.collect() }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { fixture.list.keepFresh() }
    }

    @Test
    fun givenSdkTabDefault_whenMatchesLoad_thenSdkIsFirstAndAppInfoIsLast() = runTest {
        val fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, tab = AppDetailTabs.Sdk.routeName)
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.sendComponents(component("MainReceiver", type = ComponentType.RECEIVER))
        fixture.sdkCode.result = fullScan(listOf(hookableSdkMatch()))

        show(fixture)

        val tabs = fixture.list.uiState.value.tabs
        assertThat(tabs.items).containsExactly(AppDetailTabs.Sdk, AppDetailTabs.Receiver, AppDetailTabs.Info).inOrder()
        assertThat(tabs.selectedItem).isEqualTo(AppDetailTabs.Sdk)
        assertThat(fixture.sdkCode.scanRequests).containsExactly(OWN_APP to true)
    }

    @Test
    fun givenSdkTabDefault_whenNoSdksMatch_thenFallsBackAndPreservesSelectionAcrossRefresh() = runTest {
        val fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, tab = AppDetailTabs.Sdk.routeName)
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        val pushService = component("PushService", type = ComponentType.SERVICE)
        fixture.sendComponents(pushService)

        val secondScan = CompletableDeferred<SdkCodeResult>()
        var scanCount = 0
        fixture.sdkCode.handler = {
            if (++scanCount == 1) fullScan(emptyList()) else secondScan.await()
        }

        show(fixture)

        val tabs = fixture.list.uiState.value.tabs
        assertThat(tabs.items).containsExactly(AppDetailTabs.Service, AppDetailTabs.Info).inOrder()
        assertThat(tabs.selectedItem).isEqualTo(AppDetailTabs.Service)

        // Select a component on the fallback tab, then trigger refresh.
        fixture.list.setSelectionMode(true)
        fixture.list.toggleSelected(pushService.declaration.id)
        fixture.list.refresh()

        assertThat(fixture.list.uiState.value.tabs.selectedItem).isEqualTo(AppDetailTabs.Service)
        assertThat(fixture.list.uiState.value.isSelectionMode).isTrue()
        assertThat(fixture.list.uiState.value.selected).containsExactly(pushService.declaration.id)

        secondScan.complete(fullScan(emptyList()))
        assertThat(fixture.list.uiState.value.selected).containsExactly(pushService.declaration.id)
    }

    @Test
    fun givenReadyExtension_whenTogglingHookableSdk_thenUpdatesStateShowsRestartAndRefreshesRunningOnForceStop() = runTest {
        val fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, tab = AppDetailTabs.Sdk.routeName)
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.sendComponents(component("Main"))
        fixture.appControl.running[OWN_APP.userId] = mutableSetOf(OWN_APP.packageName)
        fixture.sdkHook.defaultStatus = SdkHookExtensionStatus.Ready
        fixture.sdkHook.setAppState(OWN_APP, SdkHookAppState(status = SdkHookExtensionStatus.Ready))
        fixture.sdkCode.result = fullScan(listOf(hookableSdkMatch(), nonHookableSdkMatch()))

        show(fixture)

        val loaded = (fixture.list.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(loaded.single { it.sdkId == "com.example.ads" }.hookSupported).isTrue()
        assertThat(loaded.single { it.sdkId == "com.example.nonhook" }.hookSupported).isFalse()

        fixture.list.toggleSdkInit("com.example.ads", allow = false)
        assertThat(fixture.list.uiState.value.sdkHook.blockedSdkIds).containsExactly("com.example.ads")
        assertThat(fixture.list.uiState.value.message)
            .isEqualTo(ListMessage.SdkHookRestartRequired(id = 1L, canForceStop = true))

        // Repeated toggle emits a distinct message ID so StateFlow does not conflate it.
        fixture.list.toggleSdkInit("com.example.ads", allow = true)
        assertThat(fixture.list.uiState.value.message)
            .isEqualTo(ListMessage.SdkHookRestartRequired(id = 2L, canForceStop = true))

        val runningReadsBefore = fixture.serviceControl.runningRequests.size
        fixture.list.forceStopApp()
        assertThat(fixture.appControl.calls).contains("forceStop $OWN_APP")
        assertThat(fixture.serviceControl.runningRequests.size).isEqualTo(runningReadsBefore + 1)
        assertThat(fixture.list.uiState.value.message).isEqualTo(ListMessage.SdkHookForceStopped)
    }

    @Test
    fun givenOfflineVerifiedCatalogScan_whenLoaded_thenShowsHookSwitchAndWithholdsWithoutStartupScan() = runTest {
        val fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, tab = AppDetailTabs.Sdk.routeName)
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.sendComponents(component("Main"))
        // Cold-start / offline installed catalog has fresh=false and recognitionRevision=null,
        // yet full startup scan is still hookable.
        fixture.sdkCode.result = fullScan(
            listOf(hookableSdkMatch().copy(recognitionRevision = null)),
            fresh = false,
        )

        show(fixture)

        val offlineLoaded = (fixture.list.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(offlineLoaded.single { it.sdkId == "com.example.ads" }.hookSupported).isTrue()

        // Without startup scan metadata, hook switch must be withheld.
        val lightFixture = AppDetailFixture(mainDispatcherRule.testDispatcher, tab = AppDetailTabs.Sdk.routeName)
        lightFixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        lightFixture.sendComponents(component("Main"))
        lightFixture.sdkCode.result = fullScan(listOf(hookableSdkMatch())).copy(startupScanned = false)

        show(lightFixture)

        val lightLoaded = (lightFixture.list.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(lightLoaded.single { it.sdkId == "com.example.ads" }.hookSupported).isFalse()
    }

    @Test
    fun givenZeroComponentSdks_whenLoaded_thenHookableSortsAboveNonHookable() = runTest {
        val fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, tab = AppDetailTabs.Sdk.routeName)
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.sendComponents(component("Main"))
        val alphaNonHookable = nonHookableSdkMatch().let {
            it.copy(rule = it.rule.copy(name = "Alpha Plain SDK"))
        }
        val zetaHookable = hookableSdkMatch().let {
            it.copy(rule = it.rule.copy(name = "Zeta Ads SDK"))
        }
        fixture.sdkCode.result = fullScan(listOf(alphaNonHookable, zetaHookable))

        show(fixture)

        val loaded = (fixture.list.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(loaded.map { it.sdkId }).containsExactly("com.example.ads", "com.example.nonhook").inOrder()
    }

    @Test
    fun givenOutOfScopeDialogOpen_whenExtensionBecomesReady_thenDismissesObsoleteDialog() = runTest {
        val fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, tab = AppDetailTabs.Sdk.routeName)
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.sendComponents(component("Main"))
        fixture.sdkHook.defaultStatus = SdkHookExtensionStatus.OutOfScope
        fixture.sdkHook.setAppState(OWN_APP, SdkHookAppState(status = SdkHookExtensionStatus.OutOfScope))
        fixture.sdkCode.result = fullScan(listOf(hookableSdkMatch()))

        show(fixture)

        fixture.list.toggleSdkInit("com.example.ads", allow = false)
        assertThat(fixture.list.uiState.value.sdkHookDialog).isEqualTo(SdkHookDialog.OutOfScope)

        fixture.sdkHook.setAppState(OWN_APP, SdkHookAppState(status = SdkHookExtensionStatus.Ready))
        assertThat(fixture.list.uiState.value.sdkHookDialog).isNull()
    }

    @Test
    fun givenOutOfScopeDialogRechecked_whenStillOutOfScope_thenResurfacesGuidanceDialog() = runTest {
        val fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, tab = AppDetailTabs.Sdk.routeName)
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.sendComponents(component("Main"))
        fixture.sdkHook.defaultStatus = SdkHookExtensionStatus.OutOfScope
        fixture.sdkHook.setAppState(OWN_APP, SdkHookAppState(status = SdkHookExtensionStatus.OutOfScope))
        fixture.sdkCode.result = fullScan(listOf(hookableSdkMatch()))

        show(fixture)

        fixture.list.toggleSdkInit("com.example.ads", allow = false)
        assertThat(fixture.list.uiState.value.sdkHookDialog).isEqualTo(SdkHookDialog.OutOfScope)

        fixture.list.dismissSdkHookDialog()
        fixture.list.recheckHookExtension(resurfaceDialog = true)
        assertThat(fixture.list.uiState.value.sdkHookDialog).isEqualTo(SdkHookDialog.OutOfScope)

        fixture.sdkHook.refreshHandler = { _, _ -> SdkHookExtensionStatus.Ready }
        fixture.list.recheckHookExtension(resurfaceDialog = true)
        assertThat(fixture.list.uiState.value.sdkHookDialog).isNull()
    }

    @Test
    fun givenAppOutOfScope_whenScopeIsGranted_thenFinishesTheToggleAndAsksForRestart() = runTest {
        val fixture = outOfScopeFixture()
        val answer = CompletableDeferred<SdkHookExtensionStatus>()
        fixture.sdkHook.scopeHandler = { answer.await() }
        show(fixture)

        fixture.list.toggleSdkInit("com.example.ads", allow = false)
        assertThat(fixture.list.uiState.value.sdkHookDialog).isEqualTo(SdkHookDialog.AwaitingScope)
        assertThat(fixture.list.uiState.value.message).isNull()

        answer.complete(SdkHookExtensionStatus.Ready)
        assertThat(fixture.list.uiState.value.sdkHookDialog).isNull()
        assertThat(fixture.list.uiState.value.sdkHook.blockedSdkIds).containsExactly("com.example.ads")
        assertThat(fixture.list.uiState.value.message)
            .isEqualTo(ListMessage.SdkHookRestartRequired(id = 1L, canForceStop = true))
    }

    @Test
    fun givenAwaitingScope_whenDialogDismissed_thenDropsTheChange() = runTest {
        val fixture = outOfScopeFixture()
        val answer = CompletableDeferred<SdkHookExtensionStatus>()
        fixture.sdkHook.scopeHandler = { answer.await() }
        show(fixture)

        fixture.list.toggleSdkInit("com.example.ads", allow = false)
        fixture.list.dismissSdkHookDialog()
        answer.complete(SdkHookExtensionStatus.Ready)

        assertThat(fixture.sdkHook.toggleCalls).hasSize(1)
        assertThat(fixture.list.uiState.value.sdkHookDialog).isNull()
        assertThat(fixture.list.uiState.value.message).isNull()
    }

    @Test
    fun givenScopeJustGranted_whenDialogDismissedWhileTheChangeIsMade_thenStillReportsTheChange() = runTest {
        val fixture = outOfScopeFixture()
        val write = CompletableDeferred<SdkHookToggleResult>()
        fixture.sdkHook.toggleHandler = { _, _, _, _ ->
            if (fixture.sdkHook.toggleCalls.size == 1) {
                SdkHookToggleResult.BlockedByStatus(SdkHookExtensionStatus.OutOfScope)
            } else {
                write.await()
            }
        }
        fixture.sdkHook.scopeHandler = { SdkHookExtensionStatus.Ready }
        show(fixture)

        fixture.list.toggleSdkInit("com.example.ads", allow = false)
        assertThat(fixture.sdkHook.toggleCalls).hasSize(2)
        assertThat(fixture.list.uiState.value.sdkHookDialog).isNull()

        fixture.list.dismissSdkHookDialog()
        write.complete(SdkHookToggleResult.Applied)
        assertThat(fixture.list.uiState.value.message)
            .isEqualTo(ListMessage.SdkHookRestartRequired(id = 1L, canForceStop = true))
    }

    @Test
    fun givenAppNotRunning_whenToggling_thenSaysItAppliesOnNextStart() = runTest {
        val fixture = outOfScopeFixture()
        fixture.appControl.running.clear()
        fixture.sdkHook.setAppState(OWN_APP, SdkHookAppState(status = SdkHookExtensionStatus.Ready))
        show(fixture)

        fixture.list.toggleSdkInit("com.example.ads", allow = false)

        assertThat(fixture.list.uiState.value.message).isEqualTo(ListMessage.SdkHookAppliesOnNextStart(id = 1L))
    }

    @Test
    fun givenBlockedSdkOutOfScope_whenAddingToScope_thenReconcilesOnceGrantedOrExplainsRefusal() = runTest {
        val fixture = outOfScopeFixture()
        show(fixture)

        fixture.list.requestSdkHookScope()
        assertThat(fixture.list.uiState.value.sdkHookDialog).isEqualTo(SdkHookDialog.OutOfScope)
        fixture.list.dismissSdkHookDialog()

        val refreshCountBefore = fixture.sdkHook.refreshCalls.size
        fixture.sdkHook.scopeHandler = { SdkHookExtensionStatus.Ready }
        fixture.list.requestSdkHookScope()
        assertThat(fixture.sdkHook.scopeRequests).containsExactly(OWN_APP, OWN_APP)
        assertThat(fixture.sdkHook.refreshCalls.size).isEqualTo(refreshCountBefore + 1)
        assertThat(fixture.list.uiState.value.sdkHookDialog).isNull()
        assertThat(fixture.list.uiState.value.message)
            .isEqualTo(ListMessage.SdkHookRestartRequired(id = 1L, canForceStop = true))
    }

    @Test
    fun givenBridgeUnavailable_whenTogglingAndRefreshing_thenShowsDialogAndRechecksExtension() = runTest {
        val fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, tab = AppDetailTabs.Sdk.routeName)
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.sendComponents(component("Main"))
        fixture.sdkHook.defaultStatus = SdkHookExtensionStatus.BridgeUnavailable
        fixture.sdkHook.setAppState(OWN_APP, SdkHookAppState(status = SdkHookExtensionStatus.BridgeUnavailable))
        fixture.sdkCode.result = fullScan(listOf(hookableSdkMatch()))

        show(fixture)

        val refreshCountBefore = fixture.sdkHook.refreshCalls.size
        fixture.list.toggleSdkInit("com.example.ads", allow = false)
        assertThat(fixture.list.uiState.value.sdkHookDialog).isEqualTo(SdkHookDialog.BridgeUnavailable)

        fixture.list.refresh()
        assertThat(fixture.sdkHook.refreshCalls.size).isEqualTo(refreshCountBefore + 1)
        assertThat(fixture.list.uiState.value.sdkHookDialog).isEqualTo(SdkHookDialog.BridgeUnavailable)

        fixture.sdkHook.setAppState(OWN_APP, SdkHookAppState(status = SdkHookExtensionStatus.NotActive))
        assertThat(fixture.list.uiState.value.sdkHookDialog).isEqualTo(SdkHookDialog.NotActive)

        fixture.sdkHook.setAppState(OWN_APP, SdkHookAppState(status = SdkHookExtensionStatus.Ready))
        assertThat(fixture.list.uiState.value.sdkHookDialog).isNull()
    }

    @Test
    fun givenBridgeDialogOpenOffSdkTab_whenRechecking_thenStillReconcilesAndReportsStorageFailure() = runTest {
        val fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, tab = AppDetailTabs.Sdk.routeName)
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.sendComponents(component("Main"))
        fixture.sdkHook.defaultStatus = SdkHookExtensionStatus.BridgeUnavailable
        fixture.sdkHook.setAppState(OWN_APP, SdkHookAppState(status = SdkHookExtensionStatus.BridgeUnavailable))
        fixture.sdkCode.result = fullScan(listOf(hookableSdkMatch()))

        show(fixture)

        fixture.list.toggleSdkInit("com.example.ads", allow = false)
        assertThat(fixture.list.uiState.value.sdkHookDialog).isEqualTo(SdkHookDialog.BridgeUnavailable)

        // Switch away from the SDK tab while the dialog is open, then trigger explicit recheck.
        fixture.list.selectTab(AppDetailTabs.Info)
        val refreshCountBefore = fixture.sdkHook.refreshCalls.size
        fixture.sdkHook.setAppState(OWN_APP, SdkHookAppState(status = SdkHookExtensionStatus.StorageFailed))
        fixture.list.recheckHookExtension(resurfaceDialog = true)

        assertThat(fixture.sdkHook.refreshCalls.size).isEqualTo(refreshCountBefore + 1)
        assertThat(fixture.list.uiState.value.sdkHookDialog).isNull()
        assertThat(fixture.list.uiState.value.message).isEqualTo(ListMessage.SdkHookFailed)
    }

    @Test
    fun givenRescanInProgressOffSdkTab_whenRechecking_thenReconcilesOnceScanFinishes() = runTest {
        val fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, tab = AppDetailTabs.Sdk.routeName)
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.sendComponents(component("Main"))
        fixture.sdkHook.defaultStatus = SdkHookExtensionStatus.BridgeUnavailable
        fixture.sdkHook.setAppState(OWN_APP, SdkHookAppState(status = SdkHookExtensionStatus.BridgeUnavailable))
        val secondScan = CompletableDeferred<SdkCodeResult>()
        var scanCount = 0
        fixture.sdkCode.handler = {
            if (++scanCount == 1) fullScan(listOf(hookableSdkMatch())) else secondScan.await()
        }

        val keepFreshJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { fixture.list.keepFresh() }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { fixture.list.uiState.collect() }

        fixture.list.toggleSdkInit("com.example.ads", allow = false)
        assertThat(fixture.list.uiState.value.sdkHookDialog).isEqualTo(SdkHookDialog.BridgeUnavailable)

        fixture.list.selectTab(AppDetailTabs.Info)
        val refreshCountBefore = fixture.sdkHook.refreshCalls.size
        fixture.list.refresh()
        // Tap Recheck while the rescan is still Loading off the SDK tab; direct recheck runs immediately.
        fixture.sdkHook.setAppState(OWN_APP, SdkHookAppState(status = SdkHookExtensionStatus.Ready))
        fixture.list.recheckHookExtension(resurfaceDialog = true)
        keepFreshJob.cancel()
        assertThat(fixture.sdkHook.refreshCalls.size).isEqualTo(refreshCountBefore + 1)
        assertThat(fixture.list.uiState.value.sdkHookDialog).isNull()

        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { fixture.list.keepFresh() }
        secondScan.complete(fullScan(listOf(hookableSdkMatch())))
    }

    private suspend fun outOfScopeFixture() = AppDetailFixture(
        mainDispatcherRule.testDispatcher,
        tab = AppDetailTabs.Sdk.routeName,
    ).also { fixture ->
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.sendComponents(component("Main"))
        fixture.appControl.running[OWN_APP.userId] = mutableSetOf(OWN_APP.packageName)
        fixture.sdkHook.setAppState(OWN_APP, SdkHookAppState(status = SdkHookExtensionStatus.OutOfScope))
        fixture.sdkCode.result = fullScan(listOf(hookableSdkMatch()))
    }

    private fun fullScan(
        matches: List<SdkMatch>,
        fresh: Boolean = true,
    ) = SdkCodeResult.Scanned(
        matches = matches,
        supportedCount = matches.size,
        sequence = 1L,
        fresh = fresh,
        startupScanned = true,
        runtimeTargetIdentity = validRuntimeId,
        targetSigners = "signer-a",
        firstInstallTimeMs = 1_000L,
    )

    private fun hookableSdkMatch() = SdkMatch(
        app = OWN_APP,
        rule = SdkRule(
            id = "com.example.ads",
            name = "Example Ads",
            match = listOf(SdkMatchClause(listOf("class:com.example.ads.AdsSdk"))),
        ),
        initialization = listOf(
            SdkInitialization(
                route = SdkStartup.EXPLICIT,
                entryPoint = SdkEntryPoint.StaticMethod("Lcom/example/ads/AdsSdk;->init()V"),
                concrete = true,
            ),
        ),
        metadataReadable = true,
        startupMetadataReadable = true,
        callers = emptyList(),
        callersTruncated = false,
        apkSetRevision = "apk-rev-1",
        recognitionRevision = "rec-rev-1",
    )

    private fun nonHookableSdkMatch() = SdkMatch(
        app = OWN_APP,
        rule = SdkRule(
            id = "com.example.nonhook",
            name = "Non Hookable SDK",
            match = listOf(SdkMatchClause(listOf("class:com.example.nonhook.Sdk"))),
        ),
        initialization = listOf(
            SdkInitialization(
                route = SdkStartup.EXPLICIT,
                entryPoint = SdkEntryPoint.StaticMethod("Lcom/example/nonhook/Sdk;->init()Ljava/lang/Object;"),
                concrete = true,
            ),
        ),
        metadataReadable = true,
        startupMetadataReadable = true,
        callers = emptyList(),
        callersTruncated = false,
        apkSetRevision = "apk-rev-1",
        recognitionRevision = "rec-rev-1",
    )
}
