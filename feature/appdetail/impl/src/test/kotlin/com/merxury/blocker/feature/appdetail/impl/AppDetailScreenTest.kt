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

import androidx.activity.ComponentActivity
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.designsystem.component.COLLAPSING_TOP_APP_BAR_ICON_TAG
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.model.component.ControlLayer
import com.merxury.blocker.core.model.control.ControlFailure
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.ui.TabState
import com.merxury.blocker.core.ui.component.ComponentRowActions
import com.merxury.blocker.core.ui.component.SwitchRequest
import com.merxury.blocker.core.ui.control.ControlMessage
import com.merxury.blocker.core.ui.control.text
import com.merxury.blocker.core.ui.profile.ProfileLabel
import com.merxury.blocker.feature.appdetail.api.navigation.AppDetailTabs
import com.merxury.blocker.feature.appdetail.impl.ui.ComponentRowItem
import com.merxury.blocker.feature.appdetail.impl.ui.TopBarActions
import com.merxury.blocker.feature.appdetail.impl.ui.text
import dagger.hilt.android.testing.HiltTestApplication
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.merxury.blocker.core.ui.R.plurals as uiPlurals
import com.merxury.blocker.core.ui.R.string as uiString
import com.merxury.blocker.feature.appdetail.api.R.plurals as plurals
import com.merxury.blocker.feature.appdetail.api.R.string as string
import com.merxury.blocker.feature.wake.api.R.string as wakeString

@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class)
class AppDetailScreenTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val switched = mutableListOf<Pair<String, Boolean>>()
    private val settled = mutableListOf<Pair<String, SwitchRequest>>()
    private val opened = mutableListOf<String>()
    private val edited = mutableListOf<String>()
    private val toggled = mutableListOf<String>()
    private val actions = ComponentRowActions(
        onSwitch = { row, enabled -> switched += row.id.simpleName to enabled },
        onSwitchSettled = { row, request -> settled += row.id.simpleName to request },
        onClick = { opened += it.id.simpleName },
        onEditDescription = { edited += it.id.simpleName },
        onToggleSelected = { toggled += it.id.simpleName },
    )

    private fun text(id: Int, vararg args: Any) = composeTestRule.activity.getString(id, *args)

    private fun row(name: String) = (previewActivityRows + previewServiceRows).single { it.id.simpleName == name }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    private fun show(
        name: String,
        inBatch: Boolean = false,
        request: SwitchRequest? = null,
        isSelectionMode: Boolean = false,
    ) {
        composeTestRule.setContent {
            BlockerTheme {
                ComponentRowItem(
                    row = row(name),
                    shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
                    request = request,
                    inBatch = inBatch,
                    actions = actions,
                    isSelectionMode = isSelectionMode,
                )
            }
        }
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    private fun showChanging(cached: () -> Boolean, request: () -> SwitchRequest) {
        composeTestRule.setContent {
            BlockerTheme {
                ComponentRowItem(
                    row = row("MainActivity").copy(enabled = cached()),
                    shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
                    request = request(),
                    inBatch = false,
                    actions = actions,
                )
            }
        }
    }

    @Test
    fun givenRunnableComponent_whenSwitchTapped_thenAsksToTurnItOff() {
        show("MainActivity")

        composeTestRule.onNode(isToggleable()).assertIsOn().performClick()

        assertThat(switched).containsExactly("MainActivity" to false)
    }

    @Test
    fun givenBlockedComponent_whenShown_thenItsSwitchIsOffWithoutReasons() {
        show("TrackerActivity")

        composeTestRule.onNode(isToggleable()).assertIsOff().performClick()

        assertThat(switched).containsExactly("TrackerActivity" to true)
    }

    @Test
    fun givenBatchChangeInFlight_whenSwitchTapped_thenTheSwitchIsDisabled() {
        show("MainActivity", inBatch = true)

        composeTestRule.onNode(isToggleable()).assertIsOn().assertIsNotEnabled().performClick()

        assertThat(switched).isEmpty()
    }

    @Test
    fun givenSwitchTurned_whenItsChangeRuns_thenTheSwitchShowsTheTargetAndIgnoresTaps() {
        show("MainActivity", request = SwitchRequest(target = false))

        composeTestRule.onNode(isToggleable()).assertIsOff().assertIsEnabled().assert(hasClickAction().not()).performClick()

        assertThat(switched).isEmpty()
        // The tap does not reach the row behind the switch either.
        composeTestRule.onNodeWithText(text(uiString.core_ui_blocking_effect)).assertDoesNotExist()
    }

    @Test
    fun givenRequestEndingOnScreen_whenTheCacheLagsBehind_thenTheSwitchShowsTheReadBackUntilTheCacheShowsIt() {
        var cached by mutableStateOf(true)
        var request by mutableStateOf(SwitchRequest(target = false))
        showChanging({ cached }, { request })

        request = SwitchRequest(target = false, ended = true)
        composeTestRule.onNode(isToggleable()).assertIsOff()
        composeTestRule.runOnIdle { assertThat(settled).isEmpty() }

        cached = false
        composeTestRule.runOnIdle { assertThat(settled).containsExactly("MainActivity" to SwitchRequest(target = false, ended = true)) }
    }

    @Test
    fun givenEndedRequest_whenTheRowAppearsBeforeTheCacheCatchesUp_thenTheSwitchShowsTheReadBack() {
        show("MainActivity", request = SwitchRequest(target = false, ended = true))

        composeTestRule.onNode(isToggleable()).assertIsOff()

        composeTestRule.runOnIdle { assertThat(settled).isEmpty() }
    }

    @Test
    fun givenRowBehindAnEarlierChange_whenANewRequestEndsOnTheSameState_thenItWaitsForTheCacheToMove() {
        // The row still shows on from before an earlier block; the new request reads back on.
        var cached by mutableStateOf(true)
        var request by mutableStateOf(SwitchRequest(target = true))
        val ended = SwitchRequest(target = true, ended = true)
        showChanging({ cached }, { request })
        request = ended
        composeTestRule.runOnIdle { assertThat(settled).isEmpty() }

        cached = false
        composeTestRule.onNode(isToggleable()).assertIsOn()
        composeTestRule.runOnIdle { assertThat(settled).isEmpty() }

        cached = true
        composeTestRule.runOnIdle { assertThat(settled).containsExactly("MainActivity" to ended) }
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Test
    fun givenNormalRow_whenSelectionStartsMidFade_thenTheOldSwitchTakesNoTapsAndKeepsItsPlace() {
        var selecting by mutableStateOf(false)
        composeTestRule.setContent {
            BlockerTheme {
                ComponentRowItem(
                    row = row("MainActivity"),
                    shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
                    request = null,
                    inBatch = false,
                    actions = actions,
                    isSelectionMode = selecting,
                )
            }
        }
        val switchBounds = composeTestRule.onNode(isToggleable()).getBoundsInRoot()
        val rowBounds = composeTestRule.onNodeWithText("MainActivity").getBoundsInRoot()

        composeTestRule.mainClock.autoAdvance = false
        composeTestRule.runOnUiThread {
            selecting = true
            Snapshot.sendApplyNotifications()
        }
        composeTestRule.mainClock.advanceTimeByFrame()
        composeTestRule.mainClock.advanceTimeByFrame()
        composeTestRule.onAllNodes(isToggleable(), useUnmergedTree = true).assertCountEquals(0)
        composeTestRule.onRoot().performTouchInput {
            click(Offset((switchBounds.left + switchBounds.right).toPx() / 2, (switchBounds.top + switchBounds.bottom).toPx() / 2))
        }
        composeTestRule.mainClock.autoAdvance = true

        assertThat(switched).isEmpty()
        assertThat(toggled).containsExactly("MainActivity")
        assertThat(composeTestRule.onNodeWithText("MainActivity").getBoundsInRoot()).isEqualTo(rowBounds)
    }

    @Test
    fun givenSelectionMode_whenShown_thenOnlyTheRowSelectsAndTheSwitchIsHidden() {
        show("MainActivity", isSelectionMode = true)

        composeTestRule.onAllNodes(isToggleable()).assertCountEquals(0)
        composeTestRule.onNodeWithText("MainActivity").performClick()

        assertThat(toggled).containsExactly("MainActivity")
        assertThat(switched).isEmpty()
    }

    @Test
    fun givenComponentWithNotes_whenTapped_thenTheNotesOpenInPlace() {
        show("MainActivity")
        composeTestRule.onNodeWithText(text(uiString.core_ui_blocking_effect)).assertDoesNotExist()

        composeTestRule.onNodeWithText("MainActivity").performClick()

        composeTestRule.onNodeWithText(text(uiString.core_ui_blocking_effect)).assertIsDisplayed()
        composeTestRule.onNodeWithText("The app can no longer be opened from the launcher.").assertIsDisplayed()
        assertThat(opened).isEmpty()
    }

    @Test
    fun givenComponentWithoutNotes_whenTapped_thenItsEditorOpens() {
        show("AdActivity")

        composeTestRule.onNodeWithText("AdActivity").performClick()

        assertThat(opened).containsExactly("AdActivity")
    }

    @Test
    fun givenComponent_whenEditDescriptionChosen_thenItsEditorOpens() {
        show("MainActivity")

        composeTestRule.onNodeWithText("MainActivity").performTouchInput { longClick() }
        composeTestRule.onNodeWithText(text(uiString.core_ui_edit_description)).performClick()

        assertThat(edited).containsExactly("MainActivity")
        assertThat(opened).isEmpty()
    }

    @Test
    fun givenSelectionMode_whenRowTapped_thenItIsSelectedInsteadOfOpened() {
        show("MainActivity", isSelectionMode = true)

        composeTestRule.onNodeWithText("MainActivity").performClick()

        assertThat(toggled).containsExactly("MainActivity")
        assertThat(opened).isEmpty()
    }

    @Test
    fun givenWorkProfileApp_whenShown_thenTheHeaderNamesTheProfile() {
        composeTestRule.setContent {
            BlockerTheme {
                AppDetailContent(
                    header = AppHeaderUiState(app = previewHeaderApp, profile = ProfileLabel.Work),
                    list = componentTab(),
                    control = ControlUiState(),
                )
            }
        }

        composeTestRule.onNodeWithText("2.0.4 (2004) · ${text(string.feature_appdetail_api_profile_work)}").assertExists()
    }

    @Test
    fun givenAppOfAnotherUserOutsideTheProfileGroup_whenShown_thenNoLaunchAction() {
        showHeader(LaunchMode.NONE)

        composeTestRule.onNodeWithTag(COLLAPSING_TOP_APP_BAR_ICON_TAG).assertExists().assert(hasClickAction().not())
    }

    @Test
    fun givenLaunchableApp_whenIconTapped_thenLaunched() {
        var launched = 0
        showHeader(LaunchMode.PROFILE) { launched++ }

        composeTestRule.onNodeWithTag(COLLAPSING_TOP_APP_BAR_ICON_TAG).assert(hasClickAction()).performClick()

        assertThat(launched).isEqualTo(1)
    }

    @Test
    fun givenSearchMode_whenShown_thenSearchFieldAppearsAndHeroIconIsHidden() {
        composeTestRule.setContent {
            BlockerTheme {
                AppDetailContent(
                    header = AppHeaderUiState(app = previewHeaderApp, launch = LaunchMode.OWN_USER),
                    list = componentTab(),
                    control = ControlUiState(),
                    searchQuery = "Main",
                )
            }
        }

        composeTestRule.onNodeWithTag("BlockerSearchTextField").assertIsDisplayed()
        composeTestRule.onNodeWithTag(COLLAPSING_TOP_APP_BAR_ICON_TAG).assertIsNotDisplayed()
    }

    @Test
    fun givenSelectionMode_whenShown_thenSelectionTopBarReplacesHero() {
        composeTestRule.setContent {
            BlockerTheme {
                AppDetailContent(
                    header = AppHeaderUiState(app = previewHeaderApp, launch = LaunchMode.OWN_USER),
                    list = componentTab().copy(
                        isSelectionMode = true,
                        selected = setOf(previewActivityRows.first().id),
                    ),
                    control = ControlUiState(),
                )
            }
        }

        composeTestRule.onNodeWithTag(COLLAPSING_TOP_APP_BAR_ICON_TAG).assertDoesNotExist()
        composeTestRule.onNodeWithText(plural(plurals.feature_appdetail_api_selected_component_count, 1)).assertIsDisplayed()
    }

    @Test
    fun givenLoadingAppWithPlaceholderTabs_whenShown_thenDoesNotReportTabSelection() {
        val selectedTabs = mutableListOf<AppDetailTabs>()
        composeTestRule.setContent {
            BlockerTheme {
                AppDetailContent(
                    header = AppHeaderUiState(app = null),
                    list = ComponentListUiState(
                        tabs = TabState(listOf(AppDetailTabs.Info, AppDetailTabs.Receiver), AppDetailTabs.Receiver),
                        components = ComponentsUiState.Loading,
                    ),
                    control = ControlUiState(),
                    actions = AppDetailActions(onSelectTab = { selectedTabs += it }),
                )
            }
        }

        composeTestRule.waitForIdle()
        assertThat(selectedTabs).isEmpty()
    }

    @Test
    fun givenRetainedSearchOnAppInfoTab_whenBackTapped_thenClosesSearchInsteadOfLeavingScreen() {
        var backClicks = 0
        val searchModeChanges = mutableListOf<Boolean>()
        composeTestRule.setContent {
            BlockerTheme {
                AppDetailContent(
                    header = AppHeaderUiState(app = previewHeaderApp),
                    list = componentTab().copy(
                        tabs = TabState(listOf(AppDetailTabs.Info, AppDetailTabs.Activity), AppDetailTabs.Info),
                    ),
                    control = ControlUiState(),
                    searchQuery = "Main",
                    topBarActions = TopBarActions(
                        onBack = { backClicks++ },
                        onSearchModeChange = { searchModeChanges += it },
                    ),
                )
            }
        }

        composeTestRule.onNodeWithContentDescription(
            text(com.merxury.blocker.core.designsystem.R.string.core_designsystem_back),
        ).performClick()

        assertThat(searchModeChanges).containsExactly(false)
        assertThat(backClicks).isEqualTo(0)
    }

    @Test
    fun givenSearchOnComponentTab_whenFilteredToZeroMatches_thenSearchFieldStaysDisplayedAndNoTabChangeReported() {
        val selectedTabs = mutableListOf<AppDetailTabs>()
        var searchQuery by mutableStateOf("")
        var listState by mutableStateOf(
            ComponentListUiState(
                tabs = TabState(
                    items = listOf(AppDetailTabs.Info, AppDetailTabs.Service, AppDetailTabs.Activity, AppDetailTabs.Sdk),
                    selectedItem = AppDetailTabs.Service,
                    itemCount = mapOf(
                        AppDetailTabs.Info to 1,
                        AppDetailTabs.Service to previewServiceRows.size,
                        AppDetailTabs.Activity to previewActivityRows.size,
                        AppDetailTabs.Sdk to 1,
                    ),
                ),
                components = ComponentsUiState.Loaded(previewComponents),
                matchedRules = MatchedRulesUiState.Loaded(previewMatchedRules),
            ),
        )
        composeTestRule.setContent {
            BlockerTheme {
                AppDetailContent(
                    header = AppHeaderUiState(app = previewHeaderApp),
                    list = listState,
                    control = ControlUiState(),
                    searchQuery = searchQuery,
                    actions = AppDetailActions(onSelectTab = { selectedTabs += it }),
                )
            }
        }

        composeTestRule.runOnIdle {
            searchQuery = "p'u's'h"
            listState = listState.copy(
                tabs = listState.tabs.copy(
                    itemCount = mapOf(
                        AppDetailTabs.Info to 1,
                        AppDetailTabs.Service to 0,
                        AppDetailTabs.Activity to 0,
                        AppDetailTabs.Sdk to 1,
                    ),
                ),
                components = ComponentsUiState.Loaded(AppComponents()),
            )
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("BlockerSearchTextField").assertIsDisplayed()
        assertThat(selectedTabs).isEmpty()
    }

    @Test
    fun givenComponentTab_whenTabsShrinkToInfoAndSdk_thenDoesNotReportSpuriousSdkSelection() {
        val selectedTabs = mutableListOf<AppDetailTabs>()
        var listState by mutableStateOf(
            ComponentListUiState(
                tabs = TabState(
                    items = listOf(AppDetailTabs.Info, AppDetailTabs.Service, AppDetailTabs.Activity, AppDetailTabs.Sdk),
                    selectedItem = AppDetailTabs.Activity,
                    itemCount = mapOf(
                        AppDetailTabs.Info to 1,
                        AppDetailTabs.Service to previewServiceRows.size,
                        AppDetailTabs.Activity to previewActivityRows.size,
                        AppDetailTabs.Sdk to 1,
                    ),
                ),
                components = ComponentsUiState.Loaded(previewComponents),
                matchedRules = MatchedRulesUiState.Loaded(previewMatchedRules),
            ),
        )
        composeTestRule.setContent {
            BlockerTheme {
                AppDetailContent(
                    header = AppHeaderUiState(app = previewHeaderApp),
                    list = listState,
                    control = ControlUiState(),
                    actions = AppDetailActions(onSelectTab = { selectedTabs += it }),
                )
            }
        }

        composeTestRule.runOnIdle {
            listState = listState.copy(
                tabs = TabState(
                    items = listOf(AppDetailTabs.Info, AppDetailTabs.Sdk),
                    selectedItem = AppDetailTabs.Info,
                    itemCount = mapOf(AppDetailTabs.Info to 1, AppDetailTabs.Sdk to 1),
                ),
                components = ComponentsUiState.Loaded(AppComponents()),
            )
        }
        composeTestRule.waitForIdle()

        assertThat(selectedTabs).isEmpty()
    }

    @Test
    fun givenDataDirectory_whenAppInfoShown_thenItIsListed() {
        composeTestRule.setContent {
            BlockerTheme {
                AppDetailContent(
                    header = AppHeaderUiState(app = previewHeaderApp.copy(dataDir = "/data/user/10/com.merxury.blocker")),
                    list = componentTab().copy(tabs = TabState(listOf(AppDetailTabs.Info), AppDetailTabs.Info)),
                    control = ControlUiState(),
                )
            }
        }

        composeTestRule.onNodeWithText(text(string.feature_appdetail_api_data_dir)).assertExists()
        composeTestRule.onNodeWithText("/data/user/10/com.merxury.blocker").assertExists()
    }

    @Test
    fun givenNoDataDirectory_whenAppInfoShown_thenNoRow() {
        composeTestRule.setContent {
            BlockerTheme {
                AppDetailContent(
                    header = AppHeaderUiState(app = previewHeaderApp.copy(dataDir = null)),
                    list = componentTab().copy(tabs = TabState(listOf(AppDetailTabs.Info), AppDetailTabs.Info)),
                    control = ControlUiState(),
                )
            }
        }

        composeTestRule.onNodeWithText(text(string.feature_appdetail_api_data_dir)).assertDoesNotExist()
    }

    @Test
    fun givenReadyOwnUserApp_whenBackgroundActivityTapped_thenOpensTheAppActivity() {
        var openedBackground = false
        showInfo(
            header = AppHeaderUiState(launch = LaunchMode.OWN_USER, backgroundActivityAvailable = true),
            openBackground = { openedBackground = true },
        )

        val row = composeTestRule.onNodeWithText(text(wakeString.feature_wake_api_title))
        row.performScrollTo()
        composeTestRule.onNodeWithText(text(wakeString.feature_wake_api_app_detail_summary)).assertIsDisplayed()
        row.performClick()

        composeTestRule.runOnIdle { assertThat(openedBackground).isTrue() }
    }

    @Test
    fun givenAnotherUsersApp_whenViewingInfo_thenBackgroundActivityIsHidden() {
        showInfo(AppHeaderUiState(launch = LaunchMode.PROFILE, backgroundActivityAvailable = true))

        composeTestRule.onNodeWithTag("appDetail:summaryContent").assertExists()
        composeTestRule.onNodeWithText(text(wakeString.feature_wake_api_title)).assertDoesNotExist()
    }

    @Test
    fun givenOwnUserAppWithUnavailableWake_whenViewingInfo_thenBackgroundActivityIsHidden() {
        showInfo(AppHeaderUiState(launch = LaunchMode.OWN_USER))

        composeTestRule.onNodeWithTag("appDetail:summaryContent").assertExists()
        composeTestRule.onNodeWithText(text(wakeString.feature_wake_api_title)).assertDoesNotExist()
    }

    @Test
    fun givenAppInfoTab_whenResetIfwTappedAndCancelled_thenConfirmationClosesWithoutResetting() {
        var resetCount = 0
        showInfo(AppHeaderUiState(launch = LaunchMode.OWN_USER), onResetIfw = { resetCount++ })

        val resetRow = composeTestRule.onNodeWithText(text(string.feature_appdetail_api_reset_ifw))
        resetRow.performScrollTo()
        resetRow.performClick()

        composeTestRule.onNodeWithText(text(string.feature_appdetail_api_reset_ifw_dialog_title)).assertIsDisplayed()
        composeTestRule.onNodeWithText(text(string.feature_appdetail_api_reset_ifw_dialog_message)).assertIsDisplayed()
        assertThat(resetCount).isEqualTo(0)

        composeTestRule.onNodeWithText(text(android.R.string.cancel)).performClick()

        composeTestRule.onNodeWithText(text(string.feature_appdetail_api_reset_ifw_dialog_title)).assertDoesNotExist()
        assertThat(resetCount).isEqualTo(0)
    }

    @Test
    fun givenAppInfoTab_whenResetIfwConfirmed_thenInvokesOnResetIfw() {
        var resetCount = 0
        showInfo(AppHeaderUiState(launch = LaunchMode.OWN_USER), onResetIfw = { resetCount++ })

        val resetRow = composeTestRule.onNodeWithText(text(string.feature_appdetail_api_reset_ifw))
        resetRow.performScrollTo()
        resetRow.performClick()

        composeTestRule.onNodeWithText(text(string.feature_appdetail_api_reset_ifw_dialog_title)).assertIsDisplayed()
        assertThat(resetCount).isEqualTo(0)

        composeTestRule.onNodeWithText(text(android.R.string.ok)).performClick()

        composeTestRule.onNodeWithText(text(string.feature_appdetail_api_reset_ifw_dialog_title)).assertDoesNotExist()
        assertThat(resetCount).isEqualTo(1)
    }

    private fun showInfo(
        header: AppHeaderUiState,
        openBackground: () -> Unit = {},
        onResetIfw: () -> Unit = {},
    ) {
        composeTestRule.setContent {
            BlockerTheme {
                AppDetailContent(
                    header = header.copy(app = previewHeaderApp),
                    list = componentTab().copy(tabs = TabState(listOf(AppDetailTabs.Info), AppDetailTabs.Info)),
                    control = ControlUiState(),
                    actions = AppDetailActions(
                        onShowBackgroundActivity = openBackground,
                        onResetIfw = onResetIfw,
                    ),
                )
            }
        }
    }

    private fun showHeader(launch: LaunchMode, onLaunch: () -> Unit = {}) {
        composeTestRule.setContent {
            BlockerTheme {
                AppDetailContent(
                    header = AppHeaderUiState(app = previewHeaderApp, launch = launch),
                    list = componentTab(),
                    control = ControlUiState(),
                    topBarActions = TopBarActions(onLaunchApp = onLaunch),
                )
            }
        }
    }

    @Test
    fun givenAppNotInstalled_whenShown_thenSaysSo() {
        composeTestRule.setContent {
            BlockerTheme {
                AppDetailContent(
                    header = AppHeaderUiState(),
                    list = componentTab().copy(components = ComponentsUiState.Loaded(AppComponents()), refreshFailure = ReadFailure.PackageNotFound(OWN_APP)),
                    control = ControlUiState(),
                )
            }
        }

        composeTestRule.onNodeWithText(text(string.feature_appdetail_api_not_installed)).assertIsDisplayed()
    }

    @Test
    fun givenPartialBlock_whenTold_thenOnlySaysItCouldNotBeBlocked() {
        showText { ControlMessage.ComponentNotChanged("AdActivity", ControlGoal.BLOCK).text() }

        composeTestRule.onNodeWithText(text(uiString.core_ui_block_component_failed, "AdActivity")).assertIsDisplayed()
    }

    @Test
    fun givenEnableWithoutAccess_whenTold_thenSaysHowToGetAccess() {
        showText { ControlMessage.ComponentNotChanged("AdActivity", ControlGoal.ENABLE, needsAccess = true).text() }

        composeTestRule.onNodeWithText(
            text(uiString.core_ui_enable_component_failed, "AdActivity") + "\n" + text(uiString.core_ui_reason_no_access),
        ).assertIsDisplayed()
    }

    @Test
    fun givenBatchWithoutFailures_whenTold_thenSaysTheOperationCompleted() {
        showText { ControlMessage.BatchDone(notChanged = 0).text() }

        composeTestRule.onNodeWithText(text(uiString.core_ui_operation_completed)).assertIsDisplayed()
    }

    @Test
    fun givenBatchWithFailures_whenTold_thenCountsTheComponentsNotChanged() {
        showText { ControlMessage.BatchDone(notChanged = 2).text() }

        composeTestRule.onNodeWithText(plural(uiPlurals.core_ui_operation_completed_with_failures, 2)).assertIsDisplayed()
    }

    @Test
    fun givenDynamicSdksWithSharedAndCodeOnlyEntries_whenExpanded_thenShowsSharedSectionAndBlocksExclusiveOnly() {
        val blocked = mutableListOf<MatchedRule>()
        val sdkWithShared = MatchedRule(
            key = "sdk:example.ads",
            ruleId = null,
            title = "Example Ads SDK",
            icon = null,
            rows = listOf(row("AdActivity")),
            sharedRows = listOf(row("PushService")),
        )
        val codeOnlySdk = MatchedRule(
            key = "sdk:example.analytics",
            ruleId = null,
            title = "Example Analytics",
            icon = null,
            rows = emptyList(),
        )
        composeTestRule.setContent {
            BlockerTheme {
                com.merxury.blocker.feature.appdetail.impl.sdk.SdkContent(
                    data = MatchedRulesUiState.Loaded(listOf(sdkWithShared, codeOnlySdk)),
                    inBatch = emptySet(),
                    switches = emptyMap(),
                    actions = actions,
                    onBlockAll = { blocked += it },
                )
            }
        }

        composeTestRule.onNodeWithText("Example Ads SDK").assertIsDisplayed()
        composeTestRule.onNodeWithText(
            "${text(uiString.core_ui_matched, 1, 1, 0)} · ${plural(plurals.feature_appdetail_api_sdk_shared_components_count, 1)}",
        ).assertIsDisplayed()
        composeTestRule.onNodeWithText("Example Analytics").assertIsDisplayed()
        composeTestRule.onNodeWithText(text(string.feature_appdetail_api_sdk_metadata_unreadable)).assertDoesNotExist()

        composeTestRule.onNodeWithText("Example Ads SDK").performClick()
        composeTestRule.onNodeWithText("AdActivity").assertIsDisplayed()
        composeTestRule.onNodeWithText(text(string.feature_appdetail_api_sdk_shared_components)).assertIsDisplayed()
        composeTestRule.onNodeWithText("PushService").assertIsDisplayed()

        composeTestRule.onNodeWithContentDescription(text(uiString.core_ui_more_menu)).performClick()
        composeTestRule.onNodeWithText(text(uiString.core_ui_open_rule_detail)).assertDoesNotExist()
        composeTestRule.onNodeWithText(text(uiString.core_ui_block_all_components)).performClick()

        assertThat(blocked).containsExactly(sdkWithShared)
        assertThat(blocked.single().rows.map { it.id.simpleName }).containsExactly("AdActivity")
    }

    @Test
    fun givenUnreadableSdkMetadata_whenShown_thenExplainsComponentListIsUnreadable() {
        val unreadableSdk = MatchedRule(
            key = "sdk:example.unreadable",
            ruleId = null,
            title = "Unreadable SDK",
            icon = null,
            rows = emptyList(),
            metadataReadable = false,
        )
        composeTestRule.setContent {
            BlockerTheme {
                com.merxury.blocker.feature.appdetail.impl.sdk.SdkContent(
                    data = MatchedRulesUiState.Loaded(listOf(unreadableSdk)),
                    inBatch = emptySet(),
                    switches = emptyMap(),
                    actions = actions,
                )
            }
        }

        composeTestRule.onNodeWithText("Unreadable SDK").assertIsDisplayed()
        composeTestRule.onNodeWithText(text(string.feature_appdetail_api_sdk_metadata_unreadable)).assertIsDisplayed()
    }

    private fun plural(id: Int, count: Int) = composeTestRule.activity.resources.getQuantityString(id, count, count)

    private fun showText(message: @Composable () -> String) {
        composeTestRule.setContent {
            BlockerTheme { Text(text = message()) }
        }
    }

    private fun componentTab() = ComponentListUiState(
        tabs = TabState(listOf(AppDetailTabs.Info, AppDetailTabs.Activity), AppDetailTabs.Activity, mapOf(AppDetailTabs.Activity to previewActivityRows.size)),
        components = ComponentsUiState.Loaded(previewComponents),
    )
}
