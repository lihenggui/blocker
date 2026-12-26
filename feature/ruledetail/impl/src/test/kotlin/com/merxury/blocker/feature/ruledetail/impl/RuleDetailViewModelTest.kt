/*
 * Copyright 2025 Blocker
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

package com.merxury.blocker.feature.ruledetail.impl

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.data.device.SdkCodeResult
import com.merxury.blocker.core.data.repository.catalog.SdkCatalogVersion
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.privileged.CallFailure
import com.merxury.blocker.core.model.sdk.SdkEntryPoint
import com.merxury.blocker.core.model.sdk.SdkHookAppState
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.model.sdk.SdkHookToggleResult
import com.merxury.blocker.core.model.sdk.SdkInitialization
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.model.sdk.SdkMatchClause
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkStartup
import com.merxury.blocker.core.testing.repository.defaultUserData
import com.merxury.blocker.core.testing.util.MainDispatcherRule
import com.merxury.blocker.core.ui.sdkhook.SdkHookDialog
import com.merxury.blocker.feature.ruledetail.RuleDetailSortType
import com.merxury.blocker.feature.ruledetail.api.navigation.RuleDetailTabs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/** The rule detail lists the apps of the selected user with components the rule matches, from the cache. */
class RuleDetailViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var fixture: RuleDetailFixture
    private val viewModel get() = fixture.viewModel

    @Before
    fun setUp() {
        fixture = RuleDetailFixture(mainDispatcherRule.testDispatcher)
        fixture.selectedUsers.sendUsers(listOf(ownerUser, workUser))
        fixture.installedApps.sendApps(
            listOf(
                installedApp("com.b", label = "Bravo", installedAt = 2_000),
                installedApp("com.a", label = "alpha", installedAt = 1_000),
                installedApp(SELF_PACKAGE, label = "Blocker"),
                installedApp("com.w", WORK, label = "Work app"),
            ),
        )
        fixture.components.sendComponents(
            OWNER,
            listOf(
                component("com.a", "Pm", pm = PmSetting.DISABLED),
                component("com.a", "Ifw", ifw = IfwBlock.BLOCKED),
                component("com.a", "Shipped", enabledInManifest = false),
                component("com.a", "Unreadable", ifw = IfwBlock.UNKNOWN),
                component("com.b", "Open"),
                component(SELF_PACKAGE, "Self"),
            ),
        )
        fixture.components.sendComponents(WORK, listOf(component("com.w", "Work")))
    }

    private fun TestScope.show(keepFresh: Boolean = true) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect() }
        if (keepFresh) backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.keepFresh() }
        settle()
    }

    @Test
    fun givenCachedComponents_whenShown_thenEachMatchedAppWithASwitchPerComponentByName() = runTest {
        show()

        val apps = fixture.apps()
        assertThat(apps.map { it.label }).containsExactly("alpha", "Bravo").inOrder()
        val alpha = apps.first()
        assertThat(alpha.app).isEqualTo(AppKey("com.a", OWNER))
        // Off when PackageManager, the firewall or the manifest blocks it; unreadable firewall rules count as none.
        assertThat(alpha.rows.associate { it.id.simpleName to it.enabled })
            .containsExactly("Ifw", false, "Pm", false, "Shipped", false, "Unreadable", true)
        // As before, which services run is not read, so no row shows one running.
        assertThat(apps.flatMap { it.rows }.none { it.isRunning }).isTrue()
    }

    @Test
    fun givenSeveralKeywords_whenAnAppIsShown_thenItsRowsKeepTheOldOrder() = runTest {
        fixture.rules.sendRuleList(listOf(TRACKER.copy(searchKeyword = listOf("com.tracker.Z", "com.tracker."))))
        fixture.components.sendComponents(
            OWNER,
            listOf(
                component("com.a", "Activity", type = ComponentType.ACTIVITY),
                component("com.a", "Receiver"),
                component("com.a", "ZReceiver"),
                component("com.a", "ZService", type = ComponentType.SERVICE),
            ),
        )
        show()

        // The first keyword's components first, then by type, as the screen listed them before.
        assertThat(fixture.apps().single().rows.map { it.id.simpleName })
            .containsExactly("ZService", "ZReceiver", "Activity", "Receiver").inOrder()
    }

    @Test
    fun givenBlockerMatchesTheRule_whenShown_thenItIsNotListed() = runTest {
        show()

        assertThat(fixture.apps().map { it.app.packageName }).doesNotContain(SELF_PACKAGE)
    }

    @Test
    fun givenWorkProfileSelected_whenShown_thenItsAppsAreMatchedAndIndexed() = runTest {
        show()

        fixture.selectedUsers.select(WORK)
        settle()

        assertThat(fixture.apps().map { it.app }).containsExactly(AppKey("com.w", WORK))
        assertThat(fixture.components.refreshedUsers).containsExactly(OWNER, WORK).inOrder()
    }

    @Test
    fun givenNothingObserves_whenCreated_thenNothingIsIndexed() = runTest {
        show(keepFresh = false)

        assertThat(fixture.components.refreshedUsers).isEmpty()
    }

    @Test
    fun givenTheRule_whenShown_thenItsIconIsAFileAndThemesTheScreenOnlyWithDynamicColour() = runTest {
        show()
        val icon = File("/files/catalog/icon-1/icon/tracker.svg")

        val info = viewModel.uiState.value.ruleInfo as RuleInfoUiState.Success
        assertThat(info.ruleInfo.iconUrl).isEqualTo(icon.absolutePath)
        assertThat(info.seedIcon).isNull()

        fixture.userData.sendUserData(defaultUserData.copy(useDynamicColor = true))
        settle()
        assertThat((viewModel.uiState.value.ruleInfo as RuleInfoUiState.Success).seedIcon).isEqualTo(icon)
    }

    @Test
    fun givenSortChosen_whenShown_thenTheAppsFollowIt() = runTest {
        show()

        viewModel.updateSortType(RuleDetailSortType.RECENTLY_INSTALLED)
        settle()
        assertThat(fixture.apps().map { it.label }).containsExactly("Bravo", "alpha").inOrder()
        viewModel.updateSortType(RuleDetailSortType.MOST_MATCHED)
        settle()
        assertThat(fixture.apps().map { it.label }).containsExactly("alpha", "Bravo").inOrder()
        assertThat(viewModel.uiState.value.sortType).isEqualTo(RuleDetailSortType.MOST_MATCHED)
    }

    @Test
    fun givenSortByMostBlocked_whenAComponentIsBlocked_thenItsAppKeepsItsPlace() = runTest {
        show()
        viewModel.updateSortType(RuleDetailSortType.MOST_BLOCKED)
        settle()
        assertThat(fixture.apps().map { it.label }).containsExactly("alpha", "Bravo").inOrder()

        fixture.components.sendComponents(
            OWNER,
            listOf(
                component("com.a", "Pm"),
                component("com.b", "Open", pm = PmSetting.DISABLED),
                component("com.b", "Other", pm = PmSetting.DISABLED),
            ),
        )
        settle()

        assertThat(fixture.apps().map { it.label }).containsExactly("alpha", "Bravo").inOrder()
        assertThat(fixture.apps().last().rows.map { it.enabled }).containsExactly(false, false)
    }

    @Test
    fun givenAppsShown_whenShownAgainMuchLater_thenTheyStayInPlaceUntilTheNewStates() = runTest {
        viewModel.updateSortType(RuleDetailSortType.MOST_BLOCKED)
        showThenLeave()
        fixture.components.sendComponents(
            OWNER,
            listOf(
                component("com.a", "Pm"),
                component("com.b", "Open", pm = PmSetting.DISABLED),
            ),
        )

        val shown = showAgain()

        assertThat(shown).doesNotContain(MatchedAppsUiState.Loading)
        val apps = shown.map { (it as MatchedAppsUiState.Loaded).apps }
        assertThat(apps.map { list -> list.map { it.label } }.distinct()).containsExactly(listOf("alpha", "Bravo"))
        assertThat(apps.last().map { app -> app.rows.map { it.enabled } }).containsExactly(listOf(true), listOf(false)).inOrder()
    }

    @Test
    fun givenAppsShown_whenAnotherUserIsSelectedWhileAway_thenLoadingShowsUntilItsOwnApps() = runTest {
        showThenLeave()
        fixture.selectedUsers.select(WORK)

        val shown = showAgain()

        assertThat(shown).contains(MatchedAppsUiState.Loading)
        val apps = shown.dropWhile { it != MatchedAppsUiState.Loading }.filterIsInstance<MatchedAppsUiState.Loaded>()
        assertThat(apps.flatMap { it.apps }.map { it.app }.distinct()).containsExactly(AppKey("com.w", WORK))
    }

    private fun TestScope.showThenLeave() {
        val screen = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect() }
        settle()
        screen.cancel()
        advanceTimeBy(30_000)
        runCurrent()
    }

    private fun TestScope.showAgain(): List<MatchedAppsUiState> {
        val shown = mutableListOf<MatchedAppsUiState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { shown += (it.ruleInfo as RuleInfoUiState.Success).matchedAppsUiState }
        }
        settle()
        return shown
    }

    @Test
    fun givenDescriptionTab_whenSwitched_thenTheAppBarHasNoActions() = runTest {
        show()
        assertThat(viewModel.uiState.value.appBarUiState.actions).containsExactly(AppBarAction.SORT, AppBarAction.MORE)

        viewModel.switchTab(RuleDetailTabs.Description)
        settle()

        assertThat(viewModel.uiState.value.tabState.selectedItem).isEqualTo(RuleDetailTabs.Description)
        assertThat(viewModel.uiState.value.appBarUiState.actions).isEmpty()
    }

    @Test
    fun givenMatchedApps_whenTheirActivityOrServiceIsUsed_thenTheSelectedUserIsAsked() = runTest {
        show()
        fixture.selectedUsers.select(WORK)
        settle()

        viewModel.launchActivity(ComponentKey(id("com.w", "Work"), WORK))
        settle()

        assertThat(fixture.appControl.calls.single()).contains("UserId(value=10)")
        assertThat(viewModel.uiState.value.actionFailure).isNull()
    }

    @Test
    fun givenNoAccess_whenAnActivityCannotBeLaunched_thenTellsItWithTheAccessHint() = runTest {
        fixture.appControl.failures["startActivity"] = CallFailure.ChannelUnavailable
        show()

        viewModel.launchActivity(ComponentKey(id("com.a", "Pm"), OWNER))
        settle()

        val shown = checkNotNull(viewModel.uiState.value.actionFailure)
        assertThat(shown).isEqualTo(ActivityLaunchFailed("Pm", needsAccess = true))
        viewModel.onActionFailureShown(shown)
        settle()
        assertThat(viewModel.uiState.value.actionFailure).isNull()
    }

    @Test
    fun givenNoRuleMatchedYet_whenOpened_thenOnlyThisRuleIsMatched() = runTest {
        show()

        assertThat(fixture.apps().map { it.label }).containsExactly("alpha", "Bravo")
        assertThat(fixture.rules.catalogReads).isEqualTo(0)
    }

    @Test
    fun givenTheRuleCannotBeRead_whenOpened_thenTheErrorShowsUntilItCanBeReadAgain() = runTest {
        fixture.rules.readFailure = IllegalStateException("The rule file is damaged")
        show()
        assertThat(viewModel.uiState.value.ruleInfo).isInstanceOf(RuleInfoUiState.Error::class.java)

        fixture.rules.readFailure = null
        // Longer than the matcher and the screen wait before they read the rule again.
        advanceTimeBy(20_000)
        settle()

        assertThat(fixture.apps().map { it.label }).containsExactly("alpha", "Bravo")
    }

    @Test
    fun givenHistoricalNumericRuleId_whenOpened_thenNormalizesAndLoadsCanonicalRule() = runTest {
        val legacyVm = fixture.createViewModel(ruleId = "7")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { legacyVm.uiState.collect() }
        settle()

        val info = legacyVm.uiState.value.ruleInfo as RuleInfoUiState.Success
        assertThat(info.ruleInfo.id).isEqualTo(TRACKER.id)
        assertThat((info.matchedAppsUiState as MatchedAppsUiState.Loaded).apps.map { it.label })
            .containsExactly("alpha", "Bravo")
            .inOrder()
    }

    @Test
    fun givenStandaloneDexOnlySdk_whenOpened_thenListsZeroComponentAppsAndDisablesBatchActions() = runTest {
        val posthog = GeneralRule(id = "com.posthog.posthog.android", name = "PostHog Android")
        fixture.rules.sendRuleList(listOf(TRACKER, posthog))
        fixture.sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/3:rev1", fresh = true))
        fixture.sdkCode.cachedDexMatches[AppKey("com.a", OWNER)] = setOf(posthog.id)
        val sdkVm = fixture.createViewModel(ruleId = posthog.id)

        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sdkVm.uiState.collect() }
        settle()

        val info = sdkVm.uiState.value.ruleInfo as RuleInfoUiState.Success
        val apps = (info.matchedAppsUiState as MatchedAppsUiState.Loaded).apps
        assertThat(info.ruleInfo.name).isEqualTo("PostHog Android")
        assertThat(apps.map { it.label }).containsExactly("alpha")
        assertThat(apps.single().rows).isEmpty()
        assertThat(info.batchActionsEnabled).isFalse()
        assertThat(sdkVm.uiState.value.appBarUiState.actions).containsExactly(AppBarAction.SORT)
    }

    @Test
    fun givenInitControlRule_whenOpened_thenObservesHookStateWithoutEagerScanAndExcludesWorkProfile() = runTest {
        val hookRule = GeneralRule(
            id = "com.example.analytics",
            name = "Example Analytics",
            hasInitControl = true,
        )
        fixture.rules.sendRuleList(listOf(TRACKER, hookRule))
        fixture.sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/3:rev1", fresh = true))
        val ownApp = AppKey("com.a", OWNER)
        val workApp = AppKey("com.w", WORK)
        fixture.sdkCode.cachedDexMatches[ownApp] = setOf(hookRule.id)
        fixture.sdkCode.cachedDexMatches[workApp] = setOf(hookRule.id)
        fixture.sdkHook.setAppState(
            ownApp,
            SdkHookAppState(status = SdkHookExtensionStatus.Ready, blockedSdkIds = setOf(hookRule.id)),
        )
        val sdkVm = fixture.createViewModel(ruleId = hookRule.id)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sdkVm.uiState.collect() }
        settle()

        // No eager full DEX scan when merely opening RuleDetail.
        assertThat(fixture.sdkCode.scanRequests).isEmpty()
        val ownMatched = ((sdkVm.uiState.value.ruleInfo as RuleInfoUiState.Success).matchedAppsUiState as MatchedAppsUiState.Loaded).apps.single()
        assertThat(ownMatched.hookSupported).isTrue()
        assertThat(ownMatched.initBlocked).isTrue()

        // Work profile apps are not controllable via SDK init hook.
        fixture.selectedUsers.select(WORK)
        settle()
        val workMatched = ((sdkVm.uiState.value.ruleInfo as RuleInfoUiState.Success).matchedAppsUiState as MatchedAppsUiState.Loaded).apps.single()
        assertThat(workMatched.hookSupported).isFalse()
        assertThat(workMatched.initBlocked).isFalse()
    }

    @Test
    fun givenInitControlRule_whenToggledOnDemand_thenScansAppliesUpdatesStateAndForceStops() = runTest {
        val hookRule = GeneralRule(
            id = "com.example.analytics",
            name = "Example Analytics",
            hasInitControl = true,
        )
        val ownApp = AppKey("com.a", OWNER)
        fixture.appControl.running[OWNER] = mutableSetOf("com.a")
        fixture.rules.sendRuleList(listOf(TRACKER, hookRule))
        fixture.sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/3:rev1", fresh = true))
        fixture.sdkCode.cachedDexMatches[ownApp] = setOf(hookRule.id)
        fixture.sdkCode.result = fullScan(ownApp, hookRule.id)
        fixture.sdkHook.defaultStatus = SdkHookExtensionStatus.Ready
        fixture.sdkHook.setAppState(ownApp, SdkHookAppState(status = SdkHookExtensionStatus.Ready))

        val sdkVm = fixture.createViewModel(ruleId = hookRule.id)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sdkVm.uiState.collect() }
        settle()

        assertThat(fixture.sdkCode.scanRequests).isEmpty()

        sdkVm.toggleSdkInit(ownApp, allow = false)
        settle()

        assertThat(fixture.sdkCode.scanRequests).containsExactly(ownApp to true)
        assertThat(fixture.sdkHook.toggleCalls).containsExactly(Triple(ownApp, hookRule.id, true))
        val matched = ((sdkVm.uiState.value.ruleInfo as RuleInfoUiState.Success).matchedAppsUiState as MatchedAppsUiState.Loaded).apps.single()
        assertThat(matched.initBlocked).isTrue()
        assertThat(sdkVm.uiState.value.sdkHookMessages.map { it.message }).containsExactly(
            RuleSdkHookMessage.RestartRequired(app = ownApp, appLabel = "alpha", canForceStop = true),
        )

        val restartId = sdkVm.uiState.value.sdkHookMessages.single().id
        sdkVm.onSdkHookMessageShown(restartId)
        settle()
        assertThat(sdkVm.uiState.value.sdkHookMessages).isEmpty()

        sdkVm.forceStopApp(ownApp)
        settle()
        assertThat(fixture.appControl.calls).contains("forceStop $ownApp")
        assertThat(sdkVm.uiState.value.sdkHookMessages.map { it.message }).containsExactly(RuleSdkHookMessage.ForceStopped)
    }

    @Test
    fun givenTwoAppsToggledConcurrently_whenFinishedOutOfOrder_thenMessagesQueueWithAppLabelsAndDismissById() = runTest {
        val hookRule = GeneralRule(
            id = "com.example.analytics",
            name = "Example Analytics",
            hasInitControl = true,
        )
        val appA = AppKey("com.a", OWNER)
        val appB = AppKey("com.b", OWNER)
        fixture.appControl.running[OWNER] = mutableSetOf("com.a", "com.b")
        fixture.rules.sendRuleList(listOf(TRACKER, hookRule))
        fixture.sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/3:rev1", fresh = true))
        fixture.sdkCode.cachedDexMatches[appA] = setOf(hookRule.id)
        fixture.sdkCode.cachedDexMatches[appB] = setOf(hookRule.id)
        val gateA = CompletableDeferred<SdkCodeResult>()
        fixture.sdkCode.handler = { app ->
            if (app.key == appA) gateA.await() else fullScan(appB, hookRule.id)
        }
        fixture.sdkHook.defaultStatus = SdkHookExtensionStatus.Ready
        fixture.sdkHook.setAppState(appA, SdkHookAppState(status = SdkHookExtensionStatus.Ready))
        fixture.sdkHook.setAppState(appB, SdkHookAppState(status = SdkHookExtensionStatus.Ready))

        val sdkVm = fixture.createViewModel(ruleId = hookRule.id)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sdkVm.uiState.collect() }
        settle()

        // Start app A (suspended on gateA), then app B (completes immediately).
        sdkVm.toggleSdkInit(appA, allow = false)
        sdkVm.toggleSdkInit(appB, allow = false)
        settle()
        gateA.complete(fullScan(appA, hookRule.id))
        settle()

        val queued = sdkVm.uiState.value.sdkHookMessages
        assertThat(queued.map { it.message }).containsExactly(
            RuleSdkHookMessage.RestartRequired(app = appB, appLabel = "Bravo", canForceStop = true),
            RuleSdkHookMessage.RestartRequired(app = appA, appLabel = "alpha", canForceStop = true),
        ).inOrder()

        // Dismissing the first message leaves the second intact.
        sdkVm.onSdkHookMessageShown(queued.first().id)
        settle()
        assertThat(sdkVm.uiState.value.sdkHookMessages.map { it.message }).containsExactly(
            RuleSdkHookMessage.RestartRequired(app = appA, appLabel = "alpha", canForceStop = true),
        )
    }

    @Test
    fun givenUnsupportedMatchOrScanFailure_whenToggled_thenUpdatesEligibilityAndReportsSafely() = runTest {
        val hookRule = GeneralRule(
            id = "com.example.analytics",
            name = "Example Analytics",
            hasInitControl = true,
        )
        val appA = AppKey("com.a", OWNER)
        val appB = AppKey("com.b", OWNER)
        fixture.rules.sendRuleList(listOf(TRACKER, hookRule))
        fixture.sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/3:rev1", fresh = true))
        fixture.sdkCode.cachedDexMatches[appA] = setOf(hookRule.id)
        fixture.sdkCode.cachedDexMatches[appB] = setOf(hookRule.id)
        fixture.sdkCode.handler = { app ->
            if (app.key == appA) fullScan(appA, hookRule.id) else throw IllegalStateException("scan exploded")
        }
        fixture.sdkHook.toggleHandler = { _, _, _, _ -> SdkHookToggleResult.UnsupportedSdk }

        val sdkVm = fixture.createViewModel(ruleId = hookRule.id)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sdkVm.uiState.collect() }
        settle()

        sdkVm.toggleSdkInit(appA, allow = false)
        settle()
        val matchedA = ((sdkVm.uiState.value.ruleInfo as RuleInfoUiState.Success).matchedAppsUiState as MatchedAppsUiState.Loaded)
            .apps.single { it.app == appA }
        assertThat(matchedA.hookSupported).isFalse()
        assertThat(sdkVm.uiState.value.sdkHookMessages.map { it.message }).containsExactly(RuleSdkHookMessage.UnsupportedForApp)

        // Exception during scan is caught without crashing and reports Failed.
        sdkVm.toggleSdkInit(appB, allow = false)
        settle()
        assertThat(sdkVm.uiState.value.sdkHookMessages.map { it.message }).containsExactly(
            RuleSdkHookMessage.UnsupportedForApp,
            RuleSdkHookMessage.Failed,
        ).inOrder()
    }

    @Test
    fun givenOutOfScopeExtension_whenToggledAndRechecked_thenResurfacesIfStillOutOfScopeAndDismissesOnceReady() = runTest {
        val hookRule = GeneralRule(
            id = "com.example.analytics",
            name = "Example Analytics",
            hasInitControl = true,
        )
        val ownApp = AppKey("com.a", OWNER)
        fixture.rules.sendRuleList(listOf(TRACKER, hookRule))
        fixture.sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/3:rev1", fresh = true))
        fixture.sdkCode.cachedDexMatches[ownApp] = setOf(hookRule.id)
        fixture.sdkCode.result = fullScan(ownApp, hookRule.id)
        fixture.sdkHook.defaultStatus = SdkHookExtensionStatus.OutOfScope
        fixture.sdkHook.setAppState(ownApp, SdkHookAppState(status = SdkHookExtensionStatus.OutOfScope))

        val sdkVm = fixture.createViewModel(ruleId = hookRule.id)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sdkVm.uiState.collect() }
        settle()

        sdkVm.toggleSdkInit(ownApp, allow = false)
        settle()
        assertThat(sdkVm.uiState.value.sdkHookDialog).isEqualTo(
            RuleSdkHookDialogState(dialog = SdkHookDialog.OutOfScope, app = ownApp, appLabel = "alpha"),
        )

        // Dialog dismissed before recheck while still out of scope -> recheck resurfaces dialog.
        sdkVm.dismissSdkHookDialog()
        sdkVm.recheckHookExtension(ownApp)
        settle()
        assertThat(fixture.sdkHook.refreshCalls).containsExactly(ownApp)
        assertThat(sdkVm.uiState.value.sdkHookDialog).isEqualTo(
            RuleSdkHookDialogState(dialog = SdkHookDialog.OutOfScope, app = ownApp, appLabel = "alpha"),
        )

        // Once extension reports Ready on recheck, dialog clears cleanly.
        fixture.sdkHook.refreshHandler = { _, _ -> SdkHookExtensionStatus.Ready }
        sdkVm.recheckHookExtension(ownApp)
        settle()
        assertThat(sdkVm.uiState.value.sdkHookDialog).isNull()
    }

    @Test
    fun givenAppOutOfScope_whenScopeIsGrantedOrWaitDismissed_thenFinishesOrDropsTheChange() = runTest {
        val hookRule = GeneralRule(
            id = "com.example.analytics",
            name = "Example Analytics",
            hasInitControl = true,
        )
        val ownApp = AppKey("com.a", OWNER)
        fixture.appControl.running[OWNER] = mutableSetOf("com.a")
        fixture.rules.sendRuleList(listOf(TRACKER, hookRule))
        fixture.sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/3:rev1", fresh = true))
        fixture.sdkCode.cachedDexMatches[ownApp] = setOf(hookRule.id)
        fixture.sdkCode.result = fullScan(ownApp, hookRule.id)
        fixture.sdkHook.setAppState(ownApp, SdkHookAppState(status = SdkHookExtensionStatus.OutOfScope))
        var answer = CompletableDeferred<SdkHookExtensionStatus>()
        fixture.sdkHook.scopeHandler = { answer.await() }

        val sdkVm = fixture.createViewModel(ruleId = hookRule.id)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sdkVm.uiState.collect() }
        settle()

        // Cancelling the wait drops the change and lets the app be toggled again.
        sdkVm.toggleSdkInit(ownApp, allow = false)
        settle()
        assertThat(sdkVm.uiState.value.sdkHookDialog).isEqualTo(
            RuleSdkHookDialogState(dialog = SdkHookDialog.AwaitingScope, app = ownApp, appLabel = "alpha"),
        )
        sdkVm.dismissSdkHookDialog()
        settle()
        assertThat(sdkVm.uiState.value.sdkHookDialog).isNull()
        assertThat(sdkVm.uiState.value.sdkHookMessages).isEmpty()
        assertThat(fixture.sdkHook.toggleCalls).hasSize(1)

        answer = CompletableDeferred()
        sdkVm.toggleSdkInit(ownApp, allow = false)
        settle()
        answer.complete(SdkHookExtensionStatus.Ready)
        settle()
        assertThat(sdkVm.uiState.value.sdkHookDialog).isNull()
        assertThat(sdkVm.uiState.value.sdkHookMessages.map { it.message }).containsExactly(
            RuleSdkHookMessage.RestartRequired(app = ownApp, appLabel = "alpha", canForceStop = true),
        )
    }

    @Test
    fun givenTwoAppsOutOfScope_whenToggledTogether_thenAsksForOneAppAtATime() = runTest {
        val hookRule = GeneralRule(
            id = "com.example.analytics",
            name = "Example Analytics",
            hasInitControl = true,
        )
        val appA = AppKey("com.a", OWNER)
        val appB = AppKey("com.b", OWNER)
        fixture.rules.sendRuleList(listOf(TRACKER, hookRule))
        fixture.sdkCode.handler = { app -> fullScan(app.key, hookRule.id) }
        fixture.sdkHook.setAppState(appA, SdkHookAppState(status = SdkHookExtensionStatus.OutOfScope))
        fixture.sdkHook.setAppState(appB, SdkHookAppState(status = SdkHookExtensionStatus.OutOfScope))
        val answerA = CompletableDeferred<SdkHookExtensionStatus>()
        fixture.sdkHook.scopeHandler = { app -> if (app == appA) answerA.await() else awaitCancellation() }

        val sdkVm = fixture.createViewModel(ruleId = hookRule.id)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sdkVm.uiState.collect() }
        settle()
        sdkVm.toggleSdkInit(appA, allow = false)
        sdkVm.toggleSdkInit(appB, allow = false)
        settle()
        assertThat(sdkVm.uiState.value.sdkHookDialog)
            .isEqualTo(RuleSdkHookDialogState(dialog = SdkHookDialog.AwaitingScope, app = appA, appLabel = "alpha"))
        assertThat(fixture.sdkHook.scopeRequests).containsExactly(appA)

        // The refusal of the first app stays on screen until the user closes it.
        answerA.complete(SdkHookExtensionStatus.OutOfScope)
        settle()
        assertThat(sdkVm.uiState.value.sdkHookDialog)
            .isEqualTo(RuleSdkHookDialogState(dialog = SdkHookDialog.OutOfScope, app = appA, appLabel = "alpha"))

        sdkVm.dismissSdkHookDialog()
        settle()
        assertThat(sdkVm.uiState.value.sdkHookDialog)
            .isEqualTo(RuleSdkHookDialogState(dialog = SdkHookDialog.AwaitingScope, app = appB, appLabel = "Bravo"))
        assertThat(fixture.sdkHook.scopeRequests).containsExactly(appA, appB).inOrder()
    }

    @Test
    fun givenAnotherAppWaitsForItsTurn_whenRecheckingFromTheOpenDialog_thenRechecksAtOnce() = runTest {
        val hookRule = GeneralRule(
            id = "com.example.analytics",
            name = "Example Analytics",
            hasInitControl = true,
        )
        val appA = AppKey("com.a", OWNER)
        val appB = AppKey("com.b", OWNER)
        fixture.rules.sendRuleList(listOf(TRACKER, hookRule))
        fixture.sdkCode.handler = { app -> fullScan(app.key, hookRule.id) }
        fixture.sdkHook.setAppState(appA, SdkHookAppState(status = SdkHookExtensionStatus.BridgeUnavailable))
        fixture.sdkHook.setAppState(appB, SdkHookAppState(status = SdkHookExtensionStatus.Ready))

        val sdkVm = fixture.createViewModel(ruleId = hookRule.id)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sdkVm.uiState.collect() }
        settle()
        sdkVm.toggleSdkInit(appA, allow = false)
        sdkVm.toggleSdkInit(appB, allow = false)
        settle()
        assertThat(fixture.sdkHook.toggleCalls).containsExactly(Triple(appA, hookRule.id, true))

        fixture.sdkHook.refreshHandler = { _, _ -> SdkHookExtensionStatus.Ready }
        sdkVm.recheckHookExtension(appA)
        settle()
        assertThat(fixture.sdkHook.refreshCalls).containsExactly(appA)
        assertThat(sdkVm.uiState.value.sdkHookDialog).isNull()
        assertThat(fixture.sdkHook.toggleCalls)
            .containsExactly(Triple(appA, hookRule.id, true), Triple(appB, hookRule.id, true)).inOrder()
    }

    @Test
    fun givenAppNotRunning_whenToggled_thenSaysItAppliesOnNextStart() = runTest {
        val hookRule = GeneralRule(
            id = "com.example.analytics",
            name = "Example Analytics",
            hasInitControl = true,
        )
        val ownApp = AppKey("com.a", OWNER)
        fixture.rules.sendRuleList(listOf(TRACKER, hookRule))
        fixture.sdkCode.result = fullScan(ownApp, hookRule.id)
        fixture.sdkHook.setAppState(ownApp, SdkHookAppState(status = SdkHookExtensionStatus.Ready))

        val sdkVm = fixture.createViewModel(ruleId = hookRule.id)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sdkVm.uiState.collect() }
        settle()
        sdkVm.toggleSdkInit(ownApp, allow = false)
        settle()

        assertThat(sdkVm.uiState.value.sdkHookMessages.map { it.message })
            .containsExactly(RuleSdkHookMessage.AppliesOnNextStart("alpha"))
    }

    private fun fullScan(app: AppKey, sdkId: String) = SdkCodeResult.Scanned(
        matches = listOf(
            SdkMatch(
                app = app,
                rule = SdkRule(
                    id = sdkId,
                    name = "Example Analytics",
                    match = listOf(SdkMatchClause(listOf("class:com.example.analytics.Sdk"))),
                ),
                initialization = listOf(
                    SdkInitialization(
                        route = SdkStartup.EXPLICIT,
                        entryPoint = SdkEntryPoint.StaticMethod("Lcom/example/analytics/Sdk;->init()V"),
                        concrete = true,
                    ),
                ),
                metadataReadable = true,
                startupMetadataReadable = true,
                callers = emptyList(),
                callersTruncated = false,
                apkSetRevision = "apk-rev-1",
                recognitionRevision = "rec-rev-1",
            ),
        ),
        supportedCount = 1,
        sequence = 1L,
        fresh = true,
        startupScanned = true,
        runtimeTargetIdentity = "a".repeat(64),
        targetSigners = "signer-a",
        firstInstallTimeMs = 1_000L,
    )
}
