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

package com.merxury.blocker.feature.navigation.impl

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.data.device.RefreshProgress
import com.merxury.blocker.core.data.repository.catalog.SdkCatalogVersion
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.legacyGeneralRuleId
import com.merxury.blocker.core.testing.util.MainDispatcherRule
import com.merxury.blocker.feature.generalrule.impl.GeneralRuleUiState
import kotlinx.coroutines.flow.MutableSharedFlow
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
import org.junit.runner.RunWith

/** The rules list counts the apps of the selected user each rule matches, from the component cache. */
@RunWith(AndroidJUnit4::class)
class GeneralRuleViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var fixture: GeneralRuleFixture
    private val viewModel get() = fixture.viewModel

    @Before
    fun setUp() {
        fixture = GeneralRuleFixture(mainDispatcherRule.testDispatcher)
        fixture.rules.sendRuleList(listOf(rule(1, "com.tracker."), rule(2, "com.ads."), rule(3, "com.absent.")))
        fixture.installedApps.sendApps(
            listOf(
                installedApp("com.a"),
                installedApp("com.b"),
                installedApp(SELF_PACKAGE),
                installedApp("com.w", WORK),
            ),
        )
        fixture.components.sendComponents(
            OWNER,
            listOf(
                component("com.a", "com.tracker.A"),
                component("com.a", "com.ads.A"),
                component("com.b", "com.tracker.B"),
                component(SELF_PACKAGE, "com.ads.Self"),
            ),
        )
        fixture.components.sendComponents(WORK, listOf(component("com.w", "com.absent.W")))
        fixture.selectedUsers.sendUsers(listOf(ownerUser, workUser))
    }

    private fun TestScope.show(keepFresh: Boolean = true) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect() }
        if (keepFresh) backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.keepFresh() }
        settle()
    }

    private fun success() = viewModel.uiState.value.rules as GeneralRuleUiState.Success

    @Test
    fun givenInitialState_whenObserved_thenLoading() = runTest {
        assertThat(viewModel.uiState.value.rules).isEqualTo(GeneralRuleUiState.Loading)
    }

    @Test
    fun givenNoCatalog_whenInstalled_thenTheRulesReplaceLoading() = runTest {
        fixture.catalog.clear()
        show(keepFresh = false)
        assertThat(viewModel.uiState.value.rules).isEqualTo(GeneralRuleUiState.Loading)

        fixture.catalog.installBundled()
        settle()

        assertThat(success().matchedRules.map { it.id }).containsExactly(legacyGeneralRuleId(1), legacyGeneralRuleId(2)).inOrder()
    }

    @Test
    fun givenCachedComponents_whenShown_thenCountsTheMatchedAppsOfTheOwnUserMostFirst() = runTest {
        show()

        val state = success()
        assertThat(state.matchedRules.map { it.id to it.matchedAppCount })
            .containsExactly(legacyGeneralRuleId(1) to 2, legacyGeneralRuleId(2) to 1)
            .inOrder()
        assertThat(state.unmatchedRules.map { it.id }).containsExactly(legacyGeneralRuleId(3))
    }

    @Test
    fun givenBlockerMatchesARule_whenShown_thenItIsNotCounted() = runTest {
        show()

        // com.ads.Self of Blocker itself matches rule 2 too, but only com.a counts.
        assertThat(success().matchedRules.single { it.id == legacyGeneralRuleId(2) }.matchedAppCount).isEqualTo(1)
    }

    @Test
    fun givenWorkProfileSelected_whenShown_thenCountsItsAppsAndIndexesIt() = runTest {
        show()

        fixture.selectedUsers.select(WORK)
        settle()

        val state = success()
        assertThat(state.matchedRules.map { it.id to it.matchedAppCount }).containsExactly(legacyGeneralRuleId(3) to 1)
        assertThat(state.unmatchedRules.map { it.id }).containsExactly(legacyGeneralRuleId(1), legacyGeneralRuleId(2))
        assertThat(fixture.components.refreshedUsers).containsExactly(OWNER, WORK).inOrder()
    }

    @Test
    fun givenIndexingRuns_whenShown_thenTheProgressFollowsItAndTheCountsTheCache() = runTest {
        val progress = MutableSharedFlow<RefreshProgress>()
        fixture.components.refreshAllProgress = { progress }
        show()
        assertThat(success().matchProgress).isEqualTo(0F)

        progress.emit(RefreshProgress.Refreshing(done = 1, total = 4, current = "com.a"))
        assertThat(success().matchProgress).isEqualTo(0.25F)
        fixture.components.sendComponents(OWNER, listOf(component("com.a", "com.absent.A")))
        settle()
        assertThat(success().matchedRules.map { it.id }).containsExactly(legacyGeneralRuleId(3))

        progress.emit(RefreshProgress.Finished(total = 4, failed = 0, appListFailure = null))
        assertThat(success().matchProgress).isEqualTo(1F)
    }

    @Test
    fun givenIndexedOnce_whenShownAgain_thenNotIndexedAgain() = runTest {
        show()
        fixture.selectedUsers.select(WORK)
        settle()
        fixture.selectedUsers.select(OWNER)
        settle()

        assertThat(fixture.components.refreshedUsers).containsExactly(OWNER, WORK).inOrder()
        assertThat(success().matchProgress).isEqualTo(1F)
    }

    @Test
    fun givenARuleClicked_whenShown_thenItIsSelected() = runTest {
        show()

        viewModel.onRuleClick("2")
        settle()

        assertThat(success().selectedRuleId).isEqualTo(legacyGeneralRuleId(2))
    }

    @Test
    fun givenDexOnlyStandaloneSdk_whenKeepFreshRuns_thenAppearsInMatchedRulesWithAppCount() = runTest {
        val posthog = GeneralRule(id = "com.posthog.posthog.android", name = "PostHog Android")
        fixture.rules.sendRuleList(listOf(rule(1, "com.tracker."), posthog))
        fixture.sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/3:rev1", fresh = true))
        fixture.sdkCode.dexIdsHandler = { app ->
            if (app.key.packageName == "com.a") setOf(posthog.id) else emptySet()
        }

        show()

        assertThat(success().matchedRules.map { it.id to it.matchedAppCount })
            .containsExactly(legacyGeneralRuleId(1) to 2, posthog.id to 1)
            .inOrder()
    }

    @Test
    fun givenSummaryOffersAccess_whenAccessIsAskedFor_thenTheChannelConnects() = runTest {
        viewModel.grantAccess()
        settle()

        assertThat(fixture.channel.connectCount).isEqualTo(1)
    }

    @Test
    fun givenOwnCountsShown_whenTheWorkProfileIsSelected_thenLoadingShowsUntilItsOwnCounts() = runTest {
        val shown = mutableListOf<GeneralRuleUiState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect { shown += it.rules } }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.keepFresh() }
        settle()
        shown.clear()

        fixture.selectedUsers.select(WORK)
        settle()

        assertThat(shown.first()).isEqualTo(GeneralRuleUiState.Loading)
        // The owner's counts never show once the work profile is selected.
        val counts = shown.filterIsInstance<GeneralRuleUiState.Success>().map { state -> state.matchedRules.map { it.id } }
        assertThat(counts.distinct()).containsExactly(listOf(legacyGeneralRuleId(3)))
    }

    @Test
    fun givenRulesShown_whenShownAgainMuchLater_thenTheyStayUntilTheNewCounts() = runTest {
        showThenLeave()
        fixture.components.sendComponents(OWNER, listOf(component("com.a", "com.tracker.A")))

        val shown = showAgain()

        assertThat(shown).doesNotContain(GeneralRuleUiState.Loading)
        val counts = shown.map { state -> (state as GeneralRuleUiState.Success).matchedRules.map { it.id to it.matchedAppCount } }
        assertThat(counts.first()).containsExactly(legacyGeneralRuleId(1) to 2, legacyGeneralRuleId(2) to 1).inOrder()
        assertThat(counts.last()).containsExactly(legacyGeneralRuleId(1) to 1)
    }

    @Test
    fun givenRulesShown_whenAnotherUserIsSelectedWhileAway_thenLoadingShowsUntilItsOwnCounts() = runTest {
        showThenLeave()
        fixture.selectedUsers.select(WORK)

        val shown = showAgain()

        assertThat(shown).contains(GeneralRuleUiState.Loading)
        val counts = shown.dropWhile { it != GeneralRuleUiState.Loading }
            .filterIsInstance<GeneralRuleUiState.Success>()
            .map { state -> state.matchedRules.map { it.id } }
        assertThat(counts.distinct()).containsExactly(listOf(legacyGeneralRuleId(3)))
    }

    private fun TestScope.showThenLeave() {
        val screen = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect() }
        settle()
        screen.cancel()
        advanceTimeBy(30_000)
        runCurrent()
    }

    private fun TestScope.showAgain(): List<GeneralRuleUiState> {
        val shown = mutableListOf<GeneralRuleUiState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect { shown += it.rules } }
        settle()
        return shown
    }

    @Test
    fun givenRulesThatCannotBeRead_whenShown_thenTheErrorShowsUntilTheyCanBeReadAgain() = runTest {
        fixture.rules.readFailure = IllegalStateException("The rule file is damaged")
        show()
        assertThat(viewModel.uiState.value.rules).isInstanceOf(GeneralRuleUiState.Error::class.java)

        fixture.rules.readFailure = null
        // Longer than the matcher and the screen wait before they read the rules again.
        advanceTimeBy(20_000)
        settle()

        assertThat(success().matchedRules.map { it.id }).containsExactly(legacyGeneralRuleId(1), legacyGeneralRuleId(2))
    }
}
