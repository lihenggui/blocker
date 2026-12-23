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

import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.appcontrol.ServiceControl
import com.merxury.blocker.core.data.device.SdkCodeResult
import com.merxury.blocker.core.data.repository.catalog.SdkCatalogVersion
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.data.ControllerType
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.preference.ComponentShowPriority
import com.merxury.blocker.core.model.preference.ComponentSorting
import com.merxury.blocker.core.model.preference.SortingOrder
import com.merxury.blocker.core.model.privileged.CallFailure
import com.merxury.blocker.core.model.privileged.CallResult
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.privileged.UnavailableReason
import com.merxury.blocker.core.model.sdk.SdkComponent
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.model.sdk.SdkMatchClause
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.testing.repository.defaultUserData
import com.merxury.blocker.core.testing.util.MainDispatcherRule
import com.merxury.blocker.core.ui.component.ComponentRow
import com.merxury.blocker.feature.appdetail.api.navigation.AppDetailTabs
import com.merxury.blocker.feature.appdetail.api.navigation.FIRST_COMPONENT_TAB
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class ComponentListViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private var fixture = AppDetailFixture(mainDispatcherRule.testDispatcher)
    private val viewModel get() = fixture.list

    private fun TestScope.collectState() {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect() }
    }

    private fun TestScope.keepFresh(): Job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.keepFresh() }

    private fun TestScope.show() {
        collectState()
        keepFresh()
    }

    private fun row(name: String) = fixture.loaded().run { receivers + services + activities + providers }.single { it.id == id(name) }

    @Test
    fun givenNewViewModel_whenNothingCollects_thenNoWorkStarts() = runTest {
        fixture.sendComponents(component("Main"))

        assertThat(viewModel.uiState.value.components).isEqualTo(ComponentsUiState.Loading)
        assertThat(fixture.components.refreshedApps).isEmpty()
        assertThat(fixture.serviceControl.runningRequests).isEmpty()
        assertThat(fixture.channel.connectCount).isEqualTo(0)
    }

    @Test
    fun givenEveryState_whenShown_thenEachSwitchIsOffExactlyWhenSomethingKnownBlocks() = runTest {
        fixture.sendComponents(
            component("Runnable"),
            component("ByPm", pm = PmSetting.DISABLED),
            component("ByIfw", ifw = IfwBlock.BLOCKED),
            component("ByManifest", enabledInManifest = false),
            component("EnabledOverManifest", pm = PmSetting.ENABLED, enabledInManifest = false),
            component("Conditional", ifw = IfwBlock.CONDITIONAL),
            component("IfwUnknown", ifw = IfwBlock.UNKNOWN),
            component("PmUnknown", pm = PmSetting.UNKNOWN),
        )

        show()

        assertThat(row("Runnable")).isEqualTo(ComponentRow(id("Runnable"), ComponentType.ACTIVITY, enabled = true))
        val enabled = listOf("ByPm", "ByIfw", "ByManifest", "EnabledOverManifest", "Conditional", "IfwUnknown", "PmUnknown").associateWith { row(it).enabled }
        assertThat(enabled).containsExactly(
            "ByPm", false,
            "ByIfw", false,
            "ByManifest", false,
            "EnabledOverManifest", true,
            "Conditional", true,
            "IfwUnknown", true,
            "PmUnknown", true,
        )
    }

    @Test
    fun givenFirewallNotReadable_whenShown_thenThePackageManagerStateDecides() = runTest {
        fixture.components.setFirewallReadable(false)
        fixture.sendComponents(component("Main", ifw = IfwBlock.UNKNOWN), component("Off", pm = PmSetting.DISABLED, ifw = IfwBlock.UNKNOWN))

        show()

        assertThat(row("Main").enabled).isTrue()
        assertThat(row("Off").enabled).isFalse()
    }

    @Test
    fun givenProviderWithUnreadableRules_whenShown_thenOnlyItsSettingCounts() = runTest {
        fixture.sendComponents(component("Files", type = ComponentType.PROVIDER, ifw = IfwBlock.UNKNOWN))

        show()

        assertThat(fixture.loaded().providers.single().enabled).isTrue()
    }

    @Test
    fun givenScreenShown_whenShownAgainAfterRotation_thenRefreshedOnce() = runTest {
        fixture.sendComponents(component("Main"))
        collectState()

        keepFresh().cancel()
        keepFresh()

        assertThat(fixture.components.refreshedApps).containsExactly(OWN_APP)
        assertThat(viewModel.uiState.value.isRefreshing).isFalse()
    }

    @Test
    fun givenCachedRows_whenRefreshFails_thenRowsStayAndTheReasonIsTold() = runTest {
        fixture.components.refreshFailure = ReadFailure.RulesUnreadable(PACKAGE)
        fixture.sendComponents(component("Main", pm = PmSetting.DISABLED))

        show()

        val state = viewModel.uiState.value
        assertThat(row("Main").enabled).isFalse()
        assertThat(state.message).isEqualTo(ListMessage.RefreshFailed(ReadFailure.RulesUnreadable(PACKAGE)))
        assertThat(state.isRefreshing).isFalse()

        val shown = checkNotNull(state.message)
        viewModel.onMessageShown(shown)
        assertThat(viewModel.uiState.value.message).isNull()
    }

    @Test
    fun givenNothingCached_whenRefreshFails_thenEmptyListsInsteadOfLoading() = runTest {
        fixture.components.refreshFailure = ReadFailure.PackageNotFound(OWN_APP)

        show()

        assertThat(fixture.loaded()).isEqualTo(AppComponents())
        assertThat(viewModel.uiState.value.tabs.items).containsExactly(AppDetailTabs.Info)
        assertThat(viewModel.uiState.value.refreshFailure).isEqualTo(ReadFailure.PackageNotFound(OWN_APP))
    }

    @Test
    fun givenFailedRefresh_whenRefreshedAgainSuccessfully_thenNoFailureIsKept() = runTest {
        fixture.components.refreshFailure = ReadFailure.UserNotReachable(OWNER)
        show()
        assertThat(viewModel.uiState.value.refreshFailure).isEqualTo(ReadFailure.UserNotReachable(OWNER))

        fixture.components.refreshFailure = null
        viewModel.refresh()

        assertThat(viewModel.uiState.value.refreshFailure).isNull()
    }

    @Test
    fun givenRulesNotReadYet_whenTheCacheEmits_thenRowsAreShownAndOnlyTheMatchedRulesLoad() = runTest {
        fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, rulesRead = false)
        fixture.sendComponents(component("firebase.Messaging", type = ComponentType.SERVICE), component("Main"))

        show()

        assertThat(fixture.loaded().services.map { it.id }).containsExactly(id("firebase.Messaging"))
        assertThat(viewModel.uiState.value.matchedRules).isEqualTo(MatchedRulesUiState.Loading)
        assertThat(viewModel.uiState.value.tabs.items).contains(AppDetailTabs.Sdk)

        fixture.rules.sendRuleList(listOf(GeneralRule(id = "rule-7", legacyRuleId = 7, name = "Firebase", searchKeyword = listOf("firebase"))))

        val rule = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules.single()
        assertThat(rule.rows.map { it.id }).containsExactly(id("firebase.Messaging"))
    }

    @Test
    fun givenDescriptionsNotReadYet_whenTheCacheEmits_thenRowsAreShownWithoutThem() = runTest {
        fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, descriptionsRead = false)
        fixture.sendComponents(component("Main"))

        show()

        assertThat(row("Main").description).isNull()

        fixture.sendDescriptions("Main" to "The first screen")

        assertThat(row("Main").description).isEqualTo("The first screen")
    }

    @Test
    fun givenShownRows_whenSearchingOrRefreshing_thenNeitherSortedNorMatchedAgain() = runTest {
        fixture.rules.sendRuleList(listOf(GeneralRule(id = "rule-7", legacyRuleId = 7, name = "Firebase", searchKeyword = listOf("firebase"))))
        fixture.sendComponents(component("firebase.Messaging", type = ComponentType.SERVICE), component("Main"))
        show()
        val sorted = fixture.loaded()
        val matched = viewModel.uiState.value.matchedRules

        viewModel.refresh()
        assertThat(fixture.loaded()).isSameInstanceAs(sorted)
        assertThat(viewModel.uiState.value.matchedRules).isSameInstanceAs(matched)

        viewModel.setSearchMode(true)
        viewModel.search("main")
        advanceTimeBy(300)
        runCurrent()
        assertThat(viewModel.uiState.value.matchedRules).isSameInstanceAs(matched)

        fixture.userData.sendUserData(defaultUserData.copy(useDynamicColor = !defaultUserData.useDynamicColor))
        viewModel.search("")
        assertThat(fixture.loaded()).isSameInstanceAs(sorted)
    }

    @Test
    fun givenAccessUnchecked_whenShownOrPulled_thenNothingIsReadAndNoFailureIsTold() = runTest {
        fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, userId = WORK.value)
        fixture.channel.setState(ChannelState.Unavailable(UnavailableReason.NOT_CHECKED))
        fixture.channel.firstCheckPending = true
        fixture.components.refreshFailure = ReadFailure.UserNotReachable(WORK)
        fixture.sendComponents(component("Main"))
        show()

        viewModel.refresh()

        assertThat(fixture.components.refreshedApps).isEmpty()
        assertThat(viewModel.uiState.value.message).isNull()
        assertThat(viewModel.uiState.value.isRefreshing).isFalse()
    }

    @Test
    fun givenAccessUnchecked_whenTheCheckSettlesReady_thenRefreshedOnceWithoutAFailure() = runTest {
        fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, userId = WORK.value)
        fixture.channel.setState(ChannelState.Unavailable(UnavailableReason.NOT_CHECKED))
        fixture.channel.firstCheckPending = true
        show()

        fixture.channel.setState(ChannelState.Ready(PrivilegedIdentity.ROOT))

        assertThat(fixture.components.refreshedApps).containsExactly(WORK_APP)
        assertThat(viewModel.uiState.value.message).isNull()
    }

    @Test
    fun givenAccessUnchecked_whenTheCheckSettlesWithoutAccess_thenRefreshedOnce() = runTest {
        fixture.channel.setState(ChannelState.Unavailable(UnavailableReason.NOT_CHECKED))
        fixture.channel.firstCheckPending = true
        show()

        fixture.channel.setState(ChannelState.Unavailable(UnavailableReason.DENIED))

        assertThat(fixture.components.refreshedApps).containsExactly(OWN_APP)
    }

    @Test
    fun givenAccessCheckPending_whenPulled_thenRefreshedOnceTheCheckSettles() = runTest {
        fixture.channel.setState(ChannelState.Unavailable(UnavailableReason.NOT_CHECKED))
        fixture.channel.firstCheckPending = true
        fixture.sendComponents(component("Main"))
        show()

        viewModel.refresh()
        assertThat(fixture.components.refreshedApps).isEmpty()

        fixture.channel.setState(ChannelState.Ready(PrivilegedIdentity.ROOT))

        assertThat(fixture.components.refreshedApps).containsExactly(OWN_APP)
        assertThat(viewModel.uiState.value.message).isNull()
    }

    @Test
    fun givenAccessCheckThatNeverSettles_whenShown_thenToldInsteadOfLoadingForever() = runTest {
        fixture.channel.setState(ChannelState.Unavailable(UnavailableReason.NOT_CHECKED))
        fixture.channel.firstCheckPending = true
        show()
        assertThat(viewModel.uiState.value.components).isEqualTo(ComponentsUiState.Loading)

        advanceTimeBy(10_001)

        val state = viewModel.uiState.value
        assertThat(state.message).isEqualTo(ListMessage.AccessCheckFailed)
        assertThat(state.accessCheckFailed).isTrue()
        assertThat(state.components).isEqualTo(ComponentsUiState.Loaded(AppComponents()))
        assertThat(fixture.components.refreshedApps).isEmpty()
    }

    @Test
    fun givenAccessCheckThatFailed_whenAccessIsGrantedLater_thenRefreshed() = runTest {
        fixture.channel.setState(ChannelState.Unavailable(UnavailableReason.NOT_CHECKED))
        fixture.channel.firstCheckPending = true
        show()
        advanceTimeBy(10_001)

        viewModel.grantAccess()

        assertThat(fixture.components.refreshedApps).containsExactly(OWN_APP)
        assertThat(viewModel.uiState.value.accessCheckFailed).isFalse()
    }

    @Test
    fun givenSearchOnAComponentTab_whenTheMatchedRulesTabIsSelected_thenSearchModeEnds() = runTest {
        fixture.rules.sendRuleList(listOf(GeneralRule(id = "rule-7", legacyRuleId = 7, name = "Firebase", searchKeyword = listOf("firebase"))))
        fixture.sendComponents(component("firebase.Receiver", type = ComponentType.RECEIVER), component("Main"))
        show()
        viewModel.setSearchMode(true)
        viewModel.search("main")
        advanceTimeBy(300)
        runCurrent()

        viewModel.selectTab(AppDetailTabs.Sdk)

        assertThat(viewModel.searchQuery.value).isNull()
        assertThat(fixture.loaded().receivers).hasSize(1)
    }

    @Test
    fun givenAccessReady_whenLostAndRegained_thenRefreshedOnlyWhenReadyAgain() = runTest {
        show()
        assertThat(fixture.components.refreshedApps).hasSize(1)

        fixture.channel.setState(ChannelState.Unavailable(UnavailableReason.FAILED))
        assertThat(fixture.components.refreshedApps).hasSize(1)

        fixture.channel.setState(ChannelState.Ready(PrivilegedIdentity.ROOT))
        assertThat(fixture.components.refreshedApps).hasSize(2)

        fixture.channel.setState(ChannelState.Ready(PrivilegedIdentity.SHELL))
        assertThat(fixture.components.refreshedApps).hasSize(3)
    }

    @Test
    fun givenRunningService_whenShown_thenMarkedAndListedFirst() = runTest {
        fixture.serviceControl.running[OWN_APP] = mutableSetOf(id("Zed"))
        fixture.sendComponents(component("Alpha", type = ComponentType.SERVICE), component("Zed", type = ComponentType.SERVICE))

        show()

        assertThat(fixture.loaded().services.map { it.id.simpleName to it.isRunning }).containsExactly("Zed" to true, "Alpha" to false).inOrder()
    }

    @Test
    fun givenRunningServicesNotPermitted_whenShown_thenNoMarkers() = runTest {
        fixture.serviceControl.running[OWN_APP] = mutableSetOf(id("Sync"))
        fixture.serviceControl.runningFailure = CallFailure.NotPermitted("Root sees running processes of user 0 only")
        fixture.sendComponents(component("Sync", type = ComponentType.SERVICE))

        show()

        assertThat(row("Sync").isRunning).isFalse()
    }

    @Test
    fun givenNoChannel_whenShown_thenRunningServicesAreNotAskedFor() = runTest {
        fixture.channel.setState(ChannelState.Unavailable(UnavailableReason.DENIED))
        fixture.sendComponents(component("Sync", type = ComponentType.SERVICE))

        show()

        assertThat(fixture.serviceControl.runningRequests).isEmpty()
    }

    @Test
    fun givenStateChanges_whenShown_thenRunningServicesReadAgain() = runTest {
        fixture.sendComponents(component("Sync", type = ComponentType.SERVICE))
        show()
        val before = fixture.serviceControl.runningRequests.size

        fixture.sendComponents(component("Sync", type = ComponentType.SERVICE, pm = PmSetting.DISABLED))
        advanceTimeBy(500)

        assertThat(fixture.serviceControl.runningRequests.size).isEqualTo(before + 1)
    }

    @Test
    fun givenRunningService_whenStopped_thenStoppedAndRunningReadAgain() = runTest {
        fixture.serviceControl.running[OWN_APP] = mutableSetOf(id("Sync"))
        fixture.sendComponents(component("Sync", type = ComponentType.SERVICE))
        show()

        viewModel.stopService(id("Sync"))

        assertThat(row("Sync").isRunning).isFalse()
        assertThat(viewModel.uiState.value.message).isNull()
    }

    @Test
    fun givenStopRefused_whenStopped_thenTheReasonIsTold() = runTest {
        fixture.services = object : ServiceControl by fixture.serviceControl {
            override suspend fun stop(service: ComponentKey): CallResult<Unit> = CallResult.Failure(CallFailure.NotPermitted("not exported"))
        }
        fixture.sendComponents(component("Sync", type = ComponentType.SERVICE))
        show()

        viewModel.stopService(id("Sync"))

        assertThat(viewModel.uiState.value.message).isEqualTo(ListMessage.StopFailed("Sync", ActionFailure.NotPermitted))
    }

    @Test
    fun givenRunnableActivity_whenLaunched_thenStartedWithoutAMessage() = runTest {
        fixture.sendComponents(component("Main"))
        show()

        viewModel.launchActivity(id("Main"))

        assertThat(fixture.appControl.calls).contains("startActivity ${ComponentKey(id("Main"), OWNER)}")
        assertThat(viewModel.uiState.value.message).isNull()
    }

    @Test
    fun givenActivityBlockedByIfw_whenLaunchAccepted_thenNothingIsTold() = runTest {
        fixture.sendComponents(component("Ad", ifw = IfwBlock.BLOCKED), component("Share", ifw = IfwBlock.CONDITIONAL))
        show()

        viewModel.launchActivity(id("Ad"))
        viewModel.launchActivity(id("Share"))

        assertThat(viewModel.uiState.value.message).isNull()
    }

    @Test
    fun givenLaunchRefused_whenLaunched_thenTheReasonIsTold() = runTest {
        fixture.appControl.failures["startActivity"] = CallFailure.SystemError("code -92")
        fixture.sendComponents(component("Main"))
        show()

        viewModel.launchActivity(id("Main"))

        assertThat(viewModel.uiState.value.message).isEqualTo(ListMessage.LaunchFailed("Main", ActionFailure.SystemError("code -92")))
    }

    @Test
    fun givenAnotherUsersApp_whenShown_thenEverythingIsForThatUser() = runTest {
        fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, userId = WORK.value)
        fixture.components.sendComponents(OWNER, listOf(component("OwnerOnly")))
        fixture.sendComponents(component("Main"), component("Sync", type = ComponentType.SERVICE))
        show()

        viewModel.launchActivity(id("Main"))

        assertThat(fixture.loaded().activities.map { it.id }).containsExactly(id("Main"))
        assertThat(fixture.components.refreshedApps).containsExactly(WORK_APP)
        assertThat(fixture.serviceControl.runningRequests).contains(WORK_APP)
        assertThat(fixture.appControl.calls).contains("startActivity ${ComponentKey(id("Main"), WORK)}")
    }

    @Test
    fun givenKeywords_whenSearching_thenOnlyMatchingRowsAndCountsShown() = runTest {
        fixture.sendComponents(component("SyncService", type = ComponentType.SERVICE), component("PushService", type = ComponentType.SERVICE), component("Main"))
        show()

        viewModel.setSearchMode(true)
        viewModel.search("sync, main")
        advanceTimeBy(300)
        runCurrent()

        assertThat(fixture.loaded().services.map { it.id.simpleName }).containsExactly("SyncService")
        assertThat(fixture.loaded().activities.map { it.id.simpleName }).containsExactly("Main")
        assertThat(viewModel.uiState.value.tabs.itemCount[AppDetailTabs.Service]).isEqualTo(1)

        viewModel.setSearchMode(false)
        assertThat(fixture.loaded().services).hasSize(2)
        assertThat(viewModel.searchQuery.value).isNull()
    }

    @Test
    fun givenLoadedRows_whenTyping_thenUpdateTheFieldImmediatelyAndFilterAfterThePause() = runTest {
        fixture = AppDetailFixture(StandardTestDispatcher(testScheduler))
        fixture.sendComponents(component("Main"), component("Other"))
        collectState()
        runCurrent()

        viewModel.setSearchMode(true)
        viewModel.search("Ma")
        assertThat(viewModel.searchQuery.value).isEqualTo("Ma")
        advanceTimeBy(200)
        viewModel.search("Main")
        assertThat(viewModel.searchQuery.value).isEqualTo("Main")
        advanceTimeBy(299)
        runCurrent()
        assertThat(fixture.loaded().activities.map { it.id }).containsExactly(id("Main"), id("Other"))

        advanceTimeBy(1)
        runCurrent()
        assertThat(fixture.loaded().activities.map { it.id }).containsExactly(id("Main"))

        viewModel.search("")
        assertThat(viewModel.searchQuery.value).isEmpty()
        runCurrent()
        assertThat(fixture.loaded().activities.map { it.id }).containsExactly(id("Main"), id("Other"))
    }

    @Test
    fun givenSavedSearchQuery_whenRecreated_thenRestoreTheFieldAndFilterTheFirstRows() = runTest {
        val saved = SavedStateHandle()
        AppDetailFixture(mainDispatcherRule.testDispatcher, savedStateHandle = saved).list.search("Main")
        val restored = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })
        fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, savedStateHandle = restored, searchKeyword = listOf("Other"))
        fixture.sendComponents(component("Main"), component("Other"))

        assertThat(viewModel.searchQuery.value).isEqualTo("Main")
        collectState()
        assertThat(fixture.loaded().activities.map { it.id }).containsExactly(id("Main"))
    }

    @Test
    fun givenKeywordsFromNavigation_whenShown_thenSearchModeIsOn() = runTest {
        fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, searchKeyword = listOf(" push ", ""))
        fixture.sendComponents(component("SyncService", type = ComponentType.SERVICE), component("PushService", type = ComponentType.SERVICE))

        show()

        assertThat(viewModel.searchQuery.value).isEqualTo("push")
        assertThat(fixture.loaded().services.map { it.id.simpleName }).containsExactly("PushService")
    }

    @Test
    fun givenSearchOnComponentTab_whenQueryMatchesNothingInCurrentTab_thenTabStaysVisibleAndSelected() = runTest {
        fixture.rules.sendRuleList(listOf(GeneralRule(id = "rule-7", legacyRuleId = 7, name = "Firebase", searchKeyword = listOf("firebase"))))
        fixture.sendComponents(
            component("BootReceiver", type = ComponentType.RECEIVER),
            component("firebase.SyncService", type = ComponentType.SERVICE),
            component("MainActivity", type = ComponentType.ACTIVITY),
        )
        show()
        viewModel.selectTab(AppDetailTabs.Receiver)
        viewModel.setSearchMode(true)

        // Simulates Chinese IME composing text that matches no Java component class name.
        viewModel.search("p'u's'h")
        advanceTimeBy(300)
        runCurrent()

        val emptyMatchTabs = viewModel.uiState.value.tabs
        assertThat(emptyMatchTabs.items).containsExactly(
            AppDetailTabs.Sdk,
            AppDetailTabs.Receiver,
            AppDetailTabs.Service,
            AppDetailTabs.Activity,
            AppDetailTabs.Info,
        ).inOrder()
        assertThat(emptyMatchTabs.selectedItem).isEqualTo(AppDetailTabs.Receiver)
        assertThat(emptyMatchTabs.itemCount[AppDetailTabs.Receiver]).isEqualTo(0)
        assertThat(emptyMatchTabs.itemCount[AppDetailTabs.Service]).isEqualTo(0)
        assertThat(emptyMatchTabs.itemCount[AppDetailTabs.Activity]).isEqualTo(0)
        assertThat(viewModel.searchQuery.value).isEqualTo("p'u's'h")

        // Matching another component tab keeps the current tab selected while showing the match count on the other tab.
        viewModel.search("Main")
        advanceTimeBy(300)
        runCurrent()

        val partialMatchTabs = viewModel.uiState.value.tabs
        assertThat(partialMatchTabs.items).containsExactly(
            AppDetailTabs.Sdk,
            AppDetailTabs.Receiver,
            AppDetailTabs.Service,
            AppDetailTabs.Activity,
            AppDetailTabs.Info,
        ).inOrder()
        assertThat(partialMatchTabs.selectedItem).isEqualTo(AppDetailTabs.Receiver)
        assertThat(partialMatchTabs.itemCount[AppDetailTabs.Receiver]).isEqualTo(0)
        assertThat(partialMatchTabs.itemCount[AppDetailTabs.Activity]).isEqualTo(1)
        assertThat(fixture.loaded().receivers).isEmpty()
        assertThat(fixture.loaded().activities.map { it.id.simpleName }).containsExactly("MainActivity")
    }

    @Test
    fun givenFirstComponentTabWithSearchKeyword_whenShown_thenPrefersTabWithMatches() = runTest {
        fixture = AppDetailFixture(
            mainDispatcherRule.testDispatcher,
            tab = FIRST_COMPONENT_TAB,
            searchKeyword = listOf("Main"),
        )
        fixture.sendComponents(
            component("BootReceiver", type = ComponentType.RECEIVER),
            component("MainActivity", type = ComponentType.ACTIVITY),
        )

        show()

        val tabs = viewModel.uiState.value.tabs
        assertThat(tabs.items).containsExactly(AppDetailTabs.Receiver, AppDetailTabs.Activity, AppDetailTabs.Info).inOrder()
        assertThat(tabs.selectedItem).isEqualTo(AppDetailTabs.Activity)
        assertThat(tabs.itemCount[AppDetailTabs.Receiver]).isEqualTo(0)
        assertThat(tabs.itemCount[AppDetailTabs.Activity]).isEqualTo(1)
    }

    @Test
    fun givenSortPreferences_whenShown_thenRowsFollowThem() = runTest {
        fixture.sendComponents(component("a.Zed"), component("b.Alpha", pm = PmSetting.DISABLED), component("c.Mid"))
        show()

        fixture.userData.sendUserData(defaultUserData.copy(componentSorting = ComponentSorting.COMPONENT_NAME, componentSortingOrder = SortingOrder.DESCENDING))
        assertThat(fixture.loaded().activities.map { it.id.simpleName }).containsExactly("Zed", "Mid", "Alpha").inOrder()

        fixture.userData.sendUserData(defaultUserData.copy(componentSorting = ComponentSorting.PACKAGE_NAME))
        assertThat(fixture.loaded().activities.map { it.id.simpleName }).containsExactly("Zed", "Alpha", "Mid").inOrder()

        fixture.userData.sendUserData(defaultUserData.copy(componentShowPriority = ComponentShowPriority.DISABLED_COMPONENTS_FIRST))
        assertThat(fixture.loaded().activities.map { it.id.simpleName }).containsExactly("Alpha", "Mid", "Zed").inOrder()
    }

    @Test
    fun givenRequestedTab_whenItHasNoRows_thenTheAppInfoIsSelected() = runTest {
        fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, tab = "provider")
        collectState()

        // While loading every component tab is shown, so the requested one stays selected.
        assertThat(viewModel.uiState.value.tabs.selectedItem).isEqualTo(AppDetailTabs.Provider)

        fixture.sendComponents(component("Main"))

        val tabs = viewModel.uiState.value.tabs
        assertThat(tabs.items).containsExactly(AppDetailTabs.Activity, AppDetailTabs.Info).inOrder()
        assertThat(tabs.selectedItem).isEqualTo(AppDetailTabs.Info)
    }

    @Test
    fun givenFirstComponentTabRequested_whenComponentsLoad_thenOpensFirstAvailableComponentTab() = runTest {
        fixture = AppDetailFixture(mainDispatcherRule.testDispatcher, tab = FIRST_COMPONENT_TAB)
        collectState()
        fixture.sendComponents(component("Main"), component("Data", type = ComponentType.PROVIDER))

        assertThat(viewModel.uiState.value.tabs.selectedItem).isEqualTo(AppDetailTabs.Activity)
    }

    @Test
    fun givenMatchingGeneralRule_whenShown_thenItsComponentsAreGrouped() = runTest {
        fixture.rules.sendRuleList(listOf(GeneralRule(id = "rule-7", legacyRuleId = 7, name = "Firebase", iconUrl = "/files/catalog/icon-1/icon/firebase.png", searchKeyword = listOf("firebase"))))
        fixture.sendComponents(component("firebase.Messaging", type = ComponentType.SERVICE, ifw = IfwBlock.BLOCKED), component("Main"))

        show()

        val rule = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules.single()
        assertThat(rule.title).isEqualTo("Firebase")
        assertThat(rule.icon).isEqualTo(File("/files/catalog/icon-1/icon/firebase.png"))
        assertThat(rule.rows.map { it.id to it.enabled }).containsExactly(id("firebase.Messaging") to false)
        assertThat(viewModel.uiState.value.tabs.items).contains(AppDetailTabs.Sdk)
    }

    @Test
    fun givenDescriptions_whenShown_thenRowsCarryThem() = runTest {
        fixture.sendDescriptions("Main" to "The first screen")
        fixture.sendComponents(component("Main"))

        show()

        assertThat(row("Main").description).isEqualTo("The first screen")
    }

    @Test
    fun givenNoAccess_whenGrantIsRefused_thenToldAccessIsStillMissing() = runTest {
        fixture.channel.setState(ChannelState.Unavailable(UnavailableReason.DENIED))
        fixture.channel.connectResult = ChannelState.Unavailable(UnavailableReason.DENIED)
        show()

        viewModel.grantAccess()

        assertThat(fixture.channel.connectCount).isEqualTo(1)
        assertThat(viewModel.uiState.value.message).isEqualTo(ListMessage.GrantFailed)
    }

    @Test
    fun givenNoAccess_whenGranted_thenRefreshedWithAccess() = runTest {
        fixture.channel.setState(ChannelState.Unavailable(UnavailableReason.DENIED))
        show()

        viewModel.grantAccess()

        assertThat(fixture.channel.state.value).isEqualTo(ChannelState.Ready(PrivilegedIdentity.ROOT))
        assertThat(fixture.components.refreshedApps).hasSize(2)
    }

    @Test
    fun givenSelectionMode_whenAllSelectedTwice_thenTheTabIsSelectedThenCleared() = runTest {
        fixture.sendComponents(component("A", type = ComponentType.RECEIVER), component("B", type = ComponentType.RECEIVER), component("Main"))
        show()

        viewModel.setSelectionMode(true)
        viewModel.toggleSelected(id("A"))
        viewModel.toggleSelectAllInTab()
        assertThat(viewModel.uiState.value.selected).containsExactly(id("A"), id("B"))

        viewModel.toggleSelectAllInTab()
        assertThat(viewModel.uiState.value.selected).isEmpty()

        viewModel.toggleSelected(id("B"))
        viewModel.setSelectionMode(false)
        assertThat(viewModel.uiState.value.let { it.isSelectionMode to it.selected }).isEqualTo(false to emptySet<Any>())
    }

    @Test
    fun givenSelectionMode_whenTheMatchedRulesTabIsSelected_thenSelectionModeEnds() = runTest {
        fixture.rules.sendRuleList(listOf(GeneralRule(id = "rule-7", legacyRuleId = 7, name = "Firebase", searchKeyword = listOf("firebase"))))
        fixture.sendComponents(component("firebase.Receiver", type = ComponentType.RECEIVER))
        show()
        viewModel.setSelectionMode(true)
        viewModel.toggleSelected(id("firebase.Receiver"))

        viewModel.selectTab(AppDetailTabs.Sdk)

        assertThat(viewModel.uiState.value.let { it.isSelectionMode to it.selected }).isEqualTo(false to emptySet<Any>())
    }

    @Test
    fun givenSelectionMode_whenActiveComponentTabDisappears_thenSelectionModeEnds() = runTest {
        fixture.sendComponents(component("Main"))
        show()
        viewModel.selectTab(AppDetailTabs.Activity)
        viewModel.setSelectionMode(true)
        viewModel.toggleSelected(id("Main"))
        assertThat(viewModel.uiState.value.isSelectionMode).isTrue()

        // Removing the last component falls back to App info, which must clear selection.
        fixture.sendComponents()

        assertThat(viewModel.uiState.value.tabs.selectedItem).isEqualTo(AppDetailTabs.Info)
        assertThat(viewModel.uiState.value.let { it.isSelectionMode to it.selected }).isEqualTo(false to emptySet<Any>())
    }

    @Test
    fun givenMatchedRulesTab_whenItsPageIsTaken_thenEveryMatchedComponentOnce() = runTest {
        fixture.rules.sendRuleList(
            listOf(
                GeneralRule(id = "rule-1", legacyRuleId = 1, name = "Firebase", searchKeyword = listOf("firebase")),
                GeneralRule(id = "rule-2", legacyRuleId = 2, name = "Messaging", searchKeyword = listOf("messaging")),
            ),
        )
        fixture.sendComponents(
            component("firebase.Messaging", type = ComponentType.SERVICE),
            component("firebase.Init", type = ComponentType.PROVIDER),
            component("other.MessagingReceiver", type = ComponentType.RECEIVER),
            component("Main"),
        )
        show()

        viewModel.selectTab(AppDetailTabs.Sdk)

        assertThat(viewModel.uiState.value.componentsOfSelectedPage())
            .containsExactly(id("firebase.Init"), id("firebase.Messaging"), id("other.MessagingReceiver"))
        viewModel.selectTab(AppDetailTabs.Activity)
        assertThat(viewModel.uiState.value.componentsOfSelectedPage()).containsExactly(id("Main"))
        viewModel.selectTab(AppDetailTabs.Info)
        assertThat(viewModel.uiState.value.componentsOfSelectedPage()).isEmpty()
    }

    @Test
    fun givenDynamicSdkScan_whenShown_thenDisplaysIdentifiedSdksWithMetadataAndSharedComponentsSeparated() = runTest {
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.rules.sendRuleList(
            listOf(
                GeneralRule(id = "rule-24", legacyRuleId = 24, name = "Google Ads (Localized)", iconUrl = "/files/icon/google-ads.svg", searchKeyword = listOf("admob")),
                GeneralRule(id = "rule-99", legacyRuleId = 99, name = "Legacy Tracker", searchKeyword = listOf("legacy")),
            ),
        )
        val adActivity = component("admob.AdActivity", type = ComponentType.ACTIVITY)
        val sharedInit = component("shared.InitProvider", type = ComponentType.PROVIDER)
        val legacyService = component("legacy.SyncService", type = ComponentType.SERVICE)
        fixture.sendComponents(adActivity, sharedInit, legacyService, component("Main"))

        val linkedRule = SdkRule(
            id = "rule-24",
            ruleId = 24,
            match = listOf(SdkMatchClause(listOf("class:com.google.android.gms.ads.MobileAds"))),
        )
        val codeOnlyRule = SdkRule(
            id = "com.example.analytics",
            name = "Example Analytics",
            match = listOf(SdkMatchClause(listOf("class:com.example.Analytics"))),
        )
        fixture.sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(
                SdkMatch(
                    app = OWN_APP,
                    rule = linkedRule,
                    initialization = emptyList(),
                    metadataReadable = true,
                    callers = emptyList(),
                    callersTruncated = false,
                    apkSetRevision = "apk-rev-1",
                    recognitionRevision = "sdk-scanner/2:abc",
                    components = listOf(SdkComponent(ComponentKey(adActivity.declaration.id, OWNER), ComponentType.ACTIVITY)),
                    sharedComponents = listOf(SdkComponent(ComponentKey(sharedInit.declaration.id, OWNER), ComponentType.PROVIDER)),
                ),
                SdkMatch(
                    app = OWN_APP,
                    rule = codeOnlyRule,
                    initialization = emptyList(),
                    metadataReadable = true,
                    callers = emptyList(),
                    callersTruncated = false,
                    apkSetRevision = "apk-rev-1",
                    recognitionRevision = "sdk-scanner/2:abc",
                ),
            ),
            supportedCount = 2,
            sequence = 1L,
            fresh = true,
        )

        show()
        viewModel.selectTab(AppDetailTabs.Sdk)

        val entries = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(entries.map { it.title }).containsExactly(
            "Google Ads (Localized)",
            "Legacy Tracker",
            "Example Analytics",
        ).inOrder()
        assertThat(entries[0].ruleId).isEqualTo("rule-24")
        assertThat(entries[0].icon).isEqualTo(File("/files/icon/google-ads.svg"))
        assertThat(entries[0].rows.map { it.id }).containsExactly(adActivity.declaration.id)
        assertThat(entries[0].sharedRows.map { it.id }).containsExactly(sharedInit.declaration.id)
        assertThat(entries[1].ruleId).isEqualTo("rule-99")
        assertThat(entries[1].rows.map { it.id }).containsExactly(legacyService.declaration.id)
        assertThat(entries[2].ruleId).isNull()
        assertThat(entries[2].rows).isEmpty()
        assertThat(entries[2].sharedRows).isEmpty()
        // Page-level batch actions exclude shared components so blocking one SDK does not affect another.
        assertThat(viewModel.uiState.value.componentsOfSelectedPage())
            .containsExactly(adActivity.declaration.id, legacyService.declaration.id)
    }

    @Test
    fun givenDynamicSdkCatalogUpdate_whenVersionChanges_thenRescansAndShowsNewlyAddedSdk() = runTest {
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.sendComponents(component("Main"))
        fixture.sdkCode.result = SdkCodeResult.Scanned(
            matches = emptyList(),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
        )

        show()

        assertThat((viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules).isEmpty()

        val newSdk = SdkRule(
            id = "com.new.ads.sdk",
            name = "New Ad SDK",
            match = listOf(SdkMatchClause(listOf("class:com.new.ads.Sdk"))),
        )
        fixture.sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(
                SdkMatch(
                    app = OWN_APP,
                    rule = newSdk,
                    initialization = emptyList(),
                    metadataReadable = true,
                    callers = emptyList(),
                    callersTruncated = false,
                    apkSetRevision = "apk-rev-1",
                    recognitionRevision = "sdk-scanner/2:new",
                ),
            ),
            supportedCount = 2,
            sequence = 2L,
            fresh = true,
        )
        fixture.sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/2:new", fresh = true))

        val entries = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(entries.map { it.title }).containsExactly("New Ad SDK")
        assertThat(fixture.sdkCode.scannedApps).hasSize(2)
    }

    @Test
    fun givenNoAccessInitially_whenAccessBecomesReady_thenRetriesSdkScan() = runTest {
        fixture.channel.setState(ChannelState.Unavailable(UnavailableReason.DENIED))
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.sendComponents(component("Main"))
        fixture.sdkCode.result = SdkCodeResult.Unavailable()

        show()

        assertThat(fixture.sdkCode.scannedApps).containsExactly(OWN_APP)

        val sdkRule = SdkRule(
            id = "com.work.ads",
            name = "Work Ads SDK",
            match = listOf(SdkMatchClause(listOf("class:com.work.Ads"))),
        )
        fixture.sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(
                SdkMatch(
                    app = OWN_APP,
                    rule = sdkRule,
                    initialization = emptyList(),
                    metadataReadable = true,
                    callers = emptyList(),
                    callersTruncated = false,
                    apkSetRevision = "apk-rev-1",
                    recognitionRevision = "sdk-scanner/2:abc",
                ),
            ),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
        )
        fixture.channel.setState(ChannelState.Ready(PrivilegedIdentity.ROOT))

        val entries = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(entries.map { it.title }).containsExactly("Work Ads SDK")
        assertThat(fixture.sdkCode.scannedApps).hasSize(2)
    }

    @Test
    fun givenSdksShown_whenShownAgainMuchLater_thenTheyStayWhileTheAppIsScannedAgain() = runTest {
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.sendComponents(component("ad.AdActivity", type = ComponentType.ACTIVITY))
        fixture.sdkCode.result = SdkCodeResult.Scanned(listOf(sdkMatch("com.example.ads")), 1, 1L, true)
        showThenLeave()
        val rescan = CompletableDeferred<SdkCodeResult>()
        fixture.sdkCode.handler = { rescan.await() }

        val shown = showAgain()
        runCurrent()
        assertThat(fixture.sdkCode.scannedApps).hasSize(2)
        assertThat(shown).doesNotContain(MatchedRulesUiState.Loading)
        rescan.complete(SdkCodeResult.Scanned(listOf(sdkMatch("com.example.ads"), sdkMatch("com.example.maps")), 2, 1L, true))
        runCurrent()

        assertThat(shown).doesNotContain(MatchedRulesUiState.Loading)
        assertThat(shown.map { state -> (state as MatchedRulesUiState.Loaded).rules.map { it.sdkId } }.distinct())
            .containsExactly(listOf("com.example.ads"), listOf("com.example.ads", "com.example.maps")).inOrder()
    }

    @Test
    fun givenSdksShown_whenTheCatalogChangesWhileAway_thenLoadingShowsUntilTheNewScan() = runTest {
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.sendComponents(component("ad.AdActivity", type = ComponentType.ACTIVITY))
        fixture.sdkCode.result = SdkCodeResult.Scanned(listOf(sdkMatch("com.example.ads")), 1, 1L, true)
        showThenLeave()
        val rescan = CompletableDeferred<SdkCodeResult>()
        fixture.sdkCode.handler = { rescan.await() }
        fixture.sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/2:new", fresh = true))

        val shown = showAgain()
        runCurrent()

        assertThat(shown.last()).isEqualTo(MatchedRulesUiState.Loading)
    }

    private fun TestScope.showThenLeave() {
        val screen = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect() }
        runCurrent()
        screen.cancel()
        advanceTimeBy(30_000)
        runCurrent()
    }

    private fun TestScope.showAgain(): List<MatchedRulesUiState> {
        val shown = mutableListOf<MatchedRulesUiState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect { shown += it.matchedRules } }
        return shown
    }

    private fun sdkMatch(id: String) = SdkMatch(
        app = OWN_APP,
        rule = SdkRule(id = id, name = id, match = listOf(SdkMatchClause(listOf("class:$id.Sdk")))),
        initialization = emptyList(),
        metadataReadable = true,
        callers = emptyList(),
        callersTruncated = false,
        apkSetRevision = "apk-rev-1",
        recognitionRevision = "sdk-scanner/2:old",
    )

    @Test
    fun givenRescanInProgress_whenCatalogChanges_thenClearsStaleMatchesUntilReplacementFinishes() = runTest {
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        val adActivity = component("ad.AdActivity", type = ComponentType.ACTIVITY)
        fixture.sendComponents(adActivity)
        val sdkRule = SdkRule(
            id = "com.example.ads",
            name = "Example Ads",
            match = listOf(SdkMatchClause(listOf("class:com.example.Ads"))),
        )
        val initialMatch = SdkMatch(
            app = OWN_APP,
            rule = sdkRule,
            initialization = emptyList(),
            metadataReadable = true,
            callers = emptyList(),
            callersTruncated = false,
            apkSetRevision = "apk-rev-1",
            recognitionRevision = "sdk-scanner/2:old",
            components = listOf(SdkComponent(ComponentKey(adActivity.declaration.id, OWNER), ComponentType.ACTIVITY)),
        )
        val pendingRescan = CompletableDeferred<SdkCodeResult>()
        var calls = 0
        fixture.sdkCode.handler = {
            if (++calls == 1) {
                SdkCodeResult.Scanned(listOf(initialMatch), 1, 1L, true)
            } else {
                pendingRescan.await()
            }
        }

        show()
        viewModel.selectTab(AppDetailTabs.Sdk)
        assertThat(viewModel.uiState.value.componentsOfSelectedPage()).containsExactly(adActivity.declaration.id)

        fixture.sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/2:2:new", fresh = true))
        assertThat(viewModel.uiState.value.matchedRules).isEqualTo(MatchedRulesUiState.Loading)
        assertThat(viewModel.uiState.value.componentsOfSelectedPage()).isEmpty()

        pendingRescan.complete(
            SdkCodeResult.Scanned(
                matches = listOf(initialMatch.copy(components = emptyList(), sharedComponents = initialMatch.components)),
                supportedCount = 1,
                sequence = 2L,
                fresh = true,
            ),
        )
        val entries = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(entries.single().rows).isEmpty()
        assertThat(entries.single().sharedRows.map { it.id }).containsExactly(adActivity.declaration.id)
    }

    @Test
    fun givenUnreadableSdkMetadata_whenShown_thenMarksEntryUnreadableAndReservesRuleComponents() = runTest {
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        val sharedInit = component("shared.InitProvider", type = ComponentType.PROVIDER)
        fixture.sendComponents(sharedInit)
        fixture.rules.sendRuleList(listOf(GeneralRule(id = "rule-77", legacyRuleId = 77, name = "Shared Keyword Rule", searchKeyword = listOf("InitProvider"))))
        val sdkRule = SdkRule(
            id = "com.example.ads",
            name = "Example Ads",
            match = listOf(SdkMatchClause(listOf("class:com.example.Ads"))),
            sharedComponents = listOf("component:provider:${sharedInit.declaration.id.className}"),
        )
        fixture.sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(
                SdkMatch(
                    app = OWN_APP,
                    rule = sdkRule,
                    initialization = emptyList(),
                    metadataReadable = false,
                    callers = emptyList(),
                    callersTruncated = false,
                    apkSetRevision = "apk-rev-1",
                    recognitionRevision = "sdk-scanner/2:abc",
                ),
            ),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
        )

        show()
        viewModel.selectTab(AppDetailTabs.Sdk)

        val entries = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(entries.map { it.title }).containsExactly("Example Ads")
        assertThat(entries.single().metadataReadable).isFalse()
        assertThat(viewModel.uiState.value.componentsOfSelectedPage()).isEmpty()
    }

    @Test
    fun givenLinkedSdkWithoutEnumeratedComponent_whenShown_thenMergesUnclaimedGeneralRuleComponentsIntoSingleCard() = runTest {
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        val sentryProvider = component("sentry.SentryInitProvider", type = ComponentType.PROVIDER)
        fixture.sendComponents(sentryProvider)
        fixture.rules.sendRuleList(
            listOf(GeneralRule(id = "rule-473", legacyRuleId = 473, name = "Sentry", iconUrl = "/files/icon/sentry.svg", searchKeyword = listOf("sentry"))),
        )
        val sentryRule = SdkRule(
            id = "rule-473",
            ruleId = 473,
            match = listOf(SdkMatchClause(listOf("class:io.sentry.android.core.SentryAndroid"))),
        )
        fixture.sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(
                SdkMatch(
                    app = OWN_APP,
                    rule = sentryRule,
                    initialization = emptyList(),
                    metadataReadable = true,
                    callers = emptyList(),
                    callersTruncated = false,
                    apkSetRevision = "apk-rev-1",
                    recognitionRevision = "sdk-scanner/2:abc",
                ),
            ),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
        )

        show()
        viewModel.selectTab(AppDetailTabs.Sdk)

        val entries = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(entries.map { it.key }).containsExactly("sdk:rule-473")
        assertThat(entries.map { it.title }).containsExactly("Sentry")
        assertThat(entries.single().ruleId).isEqualTo("rule-473")
        assertThat(entries.single().icon).isEqualTo(File("/files/icon/sentry.svg"))
        assertThat(entries.single().rows.map { it.id }).containsExactly(sentryProvider.declaration.id)
        assertThat(viewModel.uiState.value.componentsOfSelectedPage()).containsExactly(sentryProvider.declaration.id)
    }

    @Test
    fun givenCachedRowWithDifferentComponentType_whenMatchingSdk_thenIgnoresMismatchedTypeAndReservesFromKeywordBatch() = runTest {
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        val cachedService = component("ad.AdEndpoint", type = ComponentType.SERVICE)
        fixture.sendComponents(cachedService)
        fixture.rules.sendRuleList(listOf(GeneralRule(id = "rule-42", legacyRuleId = 42, name = "Example Ads Rule", searchKeyword = listOf("AdEndpoint"))))
        val adRule = SdkRule("com.example.ads", name = "Example Ads", match = listOf(SdkMatchClause(listOf("class:a.A"))))
        val manifestActivity = ComponentKey(cachedService.declaration.id, OWNER)
        fixture.sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(
                SdkMatch(
                    app = OWN_APP,
                    rule = adRule,
                    initialization = emptyList(),
                    metadataReadable = true,
                    callers = emptyList(),
                    callersTruncated = false,
                    apkSetRevision = "apk-rev-1",
                    recognitionRevision = "sdk-scanner/2:abc",
                    components = listOf(SdkComponent(manifestActivity, ComponentType.ACTIVITY)),
                ),
            ),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
        )

        show()
        viewModel.selectTab(AppDetailTabs.Sdk)

        val entries = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(entries.map { it.key }).containsExactly("sdk:com.example.ads")
        assertThat(entries.single().rows).isEmpty()
        assertThat(entries.single().metadataReadable).isFalse()
        assertThat(viewModel.uiState.value.componentsOfSelectedPage()).isEmpty()
    }

    @Test
    fun givenFailedSdkScan_whenRefreshedManually_thenRetriesSdkScan() = runTest {
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.sendComponents(component("Main"))
        fixture.sdkCode.result = SdkCodeResult.Unavailable()

        show()
        assertThat(fixture.sdkCode.scannedApps).hasSize(1)

        val adRule = SdkRule("com.example.ads", name = "Example Ads", match = listOf(SdkMatchClause(listOf("class:a.A"))))
        fixture.sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(
                SdkMatch(
                    app = OWN_APP,
                    rule = adRule,
                    initialization = emptyList(),
                    metadataReadable = true,
                    callers = emptyList(),
                    callersTruncated = false,
                    apkSetRevision = "apk-rev-1",
                    recognitionRevision = "sdk-scanner/2:abc",
                ),
            ),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
        )

        viewModel.refresh()

        assertThat(fixture.sdkCode.scannedApps).hasSize(2)
        val entries = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(entries.map { it.title }).containsExactly("Example Ads")

        // Another manual refresh re-reads live manifest state (backed by the repository DEX cache).
        viewModel.refresh()
        assertThat(fixture.sdkCode.scannedApps).hasSize(3)
    }

    @Test
    fun givenReadableScanWithStaleCachedSharedComponent_whenShown_thenExcludesSharedComponentFromFallbackBatch() = runTest {
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        val sharedInit = component("applovin.AppLovinInitProvider", type = ComponentType.PROVIDER)
        fixture.sendComponents(sharedInit)
        fixture.rules.sendRuleList(listOf(GeneralRule(id = "rule-101", legacyRuleId = 101, name = "AppLovin", searchKeyword = listOf("applovin"))))
        val rule = SdkRule(
            id = "rule-101",
            ruleId = 101,
            match = listOf(SdkMatchClause(listOf("class:com.applovin.sdk.AppLovinSdk"))),
            sharedComponents = listOf("component:provider:${sharedInit.declaration.id.className}"),
        )
        // Manifest read returned no declarations while the component cache retained the shared provider.
        fixture.sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(
                SdkMatch(
                    app = OWN_APP,
                    rule = rule,
                    initialization = emptyList(),
                    metadataReadable = true,
                    callers = emptyList(),
                    callersTruncated = false,
                    apkSetRevision = "apk-rev-1",
                    recognitionRevision = "sdk-scanner/2:abc",
                ),
            ),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
        )

        show()
        viewModel.selectTab(AppDetailTabs.Sdk)

        assertThat(viewModel.uiState.value.componentsOfSelectedPage()).isEmpty()
        assertThat((viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules.map { it.key })
            .containsExactly("sdk:rule-101")
    }

    @Test
    fun givenUnreadableManifestAndOtherProductOwnedComponent_whenShown_thenDoesNotLeakIntoKeywordBatch() = runTest {
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        val hmsService = component("batch.plugin.hms.BatchHmsMessageService", type = ComponentType.SERVICE)
        fixture.sendComponents(hmsService)
        fixture.rules.sendRuleList(listOf(GeneralRule(id = "rule-328", legacyRuleId = 328, name = "Batch", searchKeyword = listOf("batch."))))
        val batchRule = SdkRule(
            id = "rule-328",
            ruleId = 328,
            match = listOf(SdkMatchClause(listOf("class:com.batch.android.Batch"))),
        )
        fixture.sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(
                SdkMatch(
                    app = OWN_APP,
                    rule = batchRule,
                    initialization = emptyList(),
                    metadataReadable = false,
                    callers = emptyList(),
                    callersTruncated = false,
                    apkSetRevision = "apk-rev-1",
                    recognitionRevision = "sdk-scanner/2:abc",
                ),
            ),
            supportedCount = 2,
            sequence = 1L,
            fresh = true,
            reservedComponentClasses = setOf(hmsService.declaration.id.className),
        )

        show()
        viewModel.selectTab(AppDetailTabs.Sdk)

        val entries = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(entries.map { it.key }).containsExactly("sdk:rule-328")
        assertThat(entries.single().rows).isEmpty()
        assertThat(entries.single().metadataReadable).isFalse()
        assertThat(viewModel.uiState.value.componentsOfSelectedPage()).isEmpty()
    }

    @Test
    fun givenUnreadableLinkedProductWithKeywordMatchedComponent_whenShown_thenSuppressesDuplicateFallbackCard() = runTest {
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        val adActivity = component("google.ads.AdActivity", type = ComponentType.ACTIVITY)
        fixture.sendComponents(adActivity)
        fixture.rules.sendRuleList(listOf(GeneralRule(id = "rule-24", legacyRuleId = 24, name = "Google Ads", searchKeyword = listOf("google.ads."))))
        val adsRule = SdkRule(
            id = "rule-24",
            ruleId = 24,
            match = listOf(SdkMatchClause(listOf("class:com.google.android.gms.ads.MobileAds"))),
        )
        fixture.sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(
                SdkMatch(
                    app = OWN_APP,
                    rule = adsRule,
                    initialization = emptyList(),
                    metadataReadable = false,
                    callers = emptyList(),
                    callersTruncated = false,
                    apkSetRevision = "apk-rev-1",
                    recognitionRevision = "sdk-scanner/2:abc",
                ),
            ),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
        )

        show()
        viewModel.selectTab(AppDetailTabs.Sdk)

        val entries = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(entries.map { it.key }).containsExactly("sdk:rule-24")
        assertThat(entries.single().rows).isEmpty()
        assertThat(entries.single().metadataReadable).isFalse()
        assertThat(viewModel.uiState.value.componentsOfSelectedPage()).isEmpty()
    }

    @Test
    fun givenLinkedSdkWithUnresolvedDeclarationsAndKeywordRow_whenShown_thenMarksUnreadableWithoutActionableRows() = runTest {
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        val staleKeywordActivity = component("google.ads.AdActivity", type = ComponentType.ACTIVITY)
        fixture.sendComponents(staleKeywordActivity)
        fixture.rules.sendRuleList(listOf(GeneralRule(id = "rule-24", legacyRuleId = 24, name = "Google Ads", searchKeyword = listOf("google.ads."))))
        val adsRule = SdkRule(
            id = "rule-24",
            ruleId = 24,
            match = listOf(SdkMatchClause(listOf("class:com.google.android.gms.ads.MobileAds"))),
            components = listOf("component:activity:com.google.android.gms.ads.AdActivity"),
        )
        val liveAdActivity = ComponentKey(ComponentId(OWN_APP.packageName, "com.google.android.gms.ads.AdActivity"), OWNER)
        fixture.sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(
                SdkMatch(
                    app = OWN_APP,
                    rule = adsRule,
                    initialization = emptyList(),
                    metadataReadable = true,
                    callers = emptyList(),
                    callersTruncated = false,
                    apkSetRevision = "apk-rev-1",
                    recognitionRevision = "sdk-scanner/2:abc",
                    components = listOf(SdkComponent(liveAdActivity, ComponentType.ACTIVITY)),
                ),
            ),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
            reservedComponentClasses = setOf("com.google.android.gms.ads.AdActivity"),
        )

        show()
        viewModel.selectTab(AppDetailTabs.Sdk)

        val entries = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(entries.map { it.key }).containsExactly("sdk:rule-24")
        assertThat(entries.single().metadataReadable).isFalse()
        assertThat(entries.single().rows).isEmpty()
        assertThat(viewModel.uiState.value.componentsOfSelectedPage()).isEmpty()
    }

    @Test
    fun givenMixedLiveAndStaleCachedRows_whenMatchingSdk_thenDropsStaleSupplementalRowFromCardAndBatch() = runTest {
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        val liveNotificationActivity = component(
            "google.android.gms.ads.NotificationHandlerActivity",
            type = ComponentType.ACTIVITY,
        )
        val staleKeywordActivity = component("google.ads.AdActivity", type = ComponentType.ACTIVITY)
        val liveKeywordActivity = component("google.ads.LiveHelperActivity", type = ComponentType.ACTIVITY)
        fixture.sendComponents(liveNotificationActivity, staleKeywordActivity, liveKeywordActivity)
        fixture.rules.sendRuleList(listOf(GeneralRule(id = "rule-24", legacyRuleId = 24, name = "Google Ads", searchKeyword = listOf("google.ads."))))
        val adsRule = SdkRule(
            id = "rule-24",
            ruleId = 24,
            match = listOf(SdkMatchClause(listOf("class:com.google.android.gms.ads.MobileAds"))),
            components = listOf(
                "component:activity:com.google.android.gms.ads.AdActivity",
                "component:activity:${liveNotificationActivity.declaration.id.className}",
            ),
        )
        val liveAdActivity = ComponentKey(ComponentId(OWN_APP.packageName, "com.google.android.gms.ads.AdActivity"), OWNER)
        val liveNotificationKey = ComponentKey(liveNotificationActivity.declaration.id, OWNER)
        fixture.sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(
                SdkMatch(
                    app = OWN_APP,
                    rule = adsRule,
                    initialization = emptyList(),
                    metadataReadable = true,
                    callers = emptyList(),
                    callersTruncated = false,
                    apkSetRevision = "apk-rev-1",
                    recognitionRevision = "sdk-scanner/2:abc",
                    components = listOf(
                        SdkComponent(liveAdActivity, ComponentType.ACTIVITY),
                        SdkComponent(liveNotificationKey, ComponentType.ACTIVITY),
                    ),
                ),
            ),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
            reservedComponentClasses = setOf(
                "com.google.android.gms.ads.AdActivity",
                liveNotificationActivity.declaration.id.className,
            ),
            declaredComponents = setOf(
                "component:activity:com.google.android.gms.ads.AdActivity",
                "component:activity:${liveNotificationActivity.declaration.id.className}",
                "component:activity:${liveKeywordActivity.declaration.id.className}",
            ),
        )

        show()
        viewModel.selectTab(AppDetailTabs.Sdk)

        val entries = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(entries.map { it.key }).containsExactly("sdk:rule-24")
        assertThat(entries.single().metadataReadable).isTrue()
        assertThat(entries.single().rows.map { it.id })
            .containsExactly(liveNotificationActivity.declaration.id, liveKeywordActivity.declaration.id)
        assertThat(viewModel.uiState.value.componentsOfSelectedPage())
            .containsExactly(liveNotificationActivity.declaration.id, liveKeywordActivity.declaration.id)
    }

    @Test
    fun givenUnavailableScanWithCatalogReservedComponent_whenShown_thenExcludesReservedAndKeepsUnreservedKeywordFallback() = runTest {
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        val hmsPluginService = component("batch.plugin.hms.BatchHmsMessageService", type = ComponentType.SERVICE)
        val customTrackerService = component("custom.tracker.TrackerService", type = ComponentType.SERVICE)
        fixture.sendComponents(hmsPluginService, customTrackerService)
        fixture.rules.sendRuleList(
            listOf(
                GeneralRule(id = "rule-328", legacyRuleId = 328, name = "Batch", searchKeyword = listOf("batch.")),
                GeneralRule(id = "rule-500", legacyRuleId = 500, name = "Custom Tracker", searchKeyword = listOf("custom.tracker.")),
            ),
        )
        fixture.sdkCode.result = SdkCodeResult.Unavailable(
            reservedComponentClasses = setOf(hmsPluginService.declaration.id.className),
        )

        show()
        viewModel.selectTab(AppDetailTabs.Sdk)

        val entries = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(entries.map { it.key }).containsExactly("rule:rule-500")
        assertThat(entries.single().rows.map { it.id }).containsExactly(customTrackerService.declaration.id)
        assertThat(viewModel.uiState.value.componentsOfSelectedPage()).containsExactly(customTrackerService.declaration.id)
    }

    @Test
    fun givenUncheckedAccessTimingOut_whenShown_thenFallsBackWithoutBlockingSdkTab() = runTest {
        val schedulerDispatcher = StandardTestDispatcher(testScheduler)
        fixture = AppDetailFixture(schedulerDispatcher)
        fixture.channel.setState(ChannelState.Unavailable(UnavailableReason.NOT_CHECKED))
        fixture.channel.firstCheckPending = true
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        val firebaseService = component("firebase.Messaging", type = ComponentType.SERVICE)
        fixture.sendComponents(firebaseService)
        fixture.rules.sendRuleList(listOf(GeneralRule(id = "rule-7", legacyRuleId = 7, name = "Firebase", searchKeyword = listOf("firebase"))))

        show()
        runCurrent()
        assertThat(fixture.sdkCode.scannedApps).isEmpty()
        assertThat(viewModel.uiState.value.matchedRules).isEqualTo(MatchedRulesUiState.Loading)

        advanceTimeBy(10_001L)
        runCurrent()

        assertThat(viewModel.uiState.value.accessCheckFailed).isTrue()
        val entries = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules
        assertThat(entries.map { it.title }).containsExactly("Firebase")
        assertThat(fixture.sdkCode.scannedApps).isEmpty()
    }

    @Test
    fun givenStandaloneSdkPresentInCatalog_whenShown_thenExposesCanonicalRuleIdForNavigation() = runTest {
        fixture.installedApps.sendApps(listOf(installedApp(OWN_APP)))
        fixture.sendComponents(component("Main"))
        fixture.rules.sendRuleList(
            listOf(GeneralRule(id = "com.posthog.posthog.android", name = "PostHog Android")),
        )
        val posthogRule = SdkRule(
            id = "com.posthog.posthog.android",
            name = "PostHog Android",
            match = listOf(SdkMatchClause(listOf("class:com.posthog.PostHog"))),
        )
        fixture.sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(
                SdkMatch(
                    app = OWN_APP,
                    rule = posthogRule,
                    initialization = emptyList(),
                    metadataReadable = true,
                    callers = emptyList(),
                    callersTruncated = false,
                    apkSetRevision = "apk-rev-1",
                    recognitionRevision = "sdk-scanner/3:abc",
                ),
            ),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
        )

        show()
        viewModel.selectTab(AppDetailTabs.Sdk)

        val entry = (viewModel.uiState.value.matchedRules as MatchedRulesUiState.Loaded).rules.single()
        assertThat(entry.ruleId).isEqualTo("com.posthog.posthog.android")
        assertThat(entry.title).isEqualTo("PostHog Android")
    }
}
