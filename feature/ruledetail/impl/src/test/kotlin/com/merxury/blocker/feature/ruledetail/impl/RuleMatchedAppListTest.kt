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

package com.merxury.blocker.feature.ruledetail.impl

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.ui.component.ComponentRow
import com.merxury.blocker.core.ui.component.SwitchRequest
import com.merxury.blocker.feature.ruledetail.impl.component.MatchedAppActions
import com.merxury.blocker.feature.ruledetail.impl.component.RuleMatchedAppList
import dagger.hilt.android.testing.HiltTestApplication
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.merxury.blocker.core.ui.R.string as uiString
import com.merxury.blocker.feature.ruledetail.api.R.string as ruledetailString

/** The matched apps open their detail for their user and their switches ask for the change. */
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class)
class RuleMatchedAppListTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val opened = mutableListOf<AppKey>()
    private val switched = mutableListOf<Pair<ComponentKey, Boolean>>()
    private val blocked = mutableListOf<AppKey>()
    private val toggledInit = mutableListOf<Pair<AppKey, Boolean>>()
    private val component = id("com.w", "Work")
    private val workApp = MatchedApp(
        app = AppKey("com.w", WORK),
        label = "Work app",
        icon = null,
        rows = listOf(ComponentRow(component, ComponentType.RECEIVER, enabled = true)),
    )
    private val settled = mutableListOf<Pair<ComponentKey, SwitchRequest>>()
    private val actions = MatchedAppActions(
        onSwitch = { id, enabled -> switched += id to enabled },
        onSwitchSettled = { id, request -> settled += id to request },
        onBlockAll = { blocked += it.app },
        onOpenApp = { opened += it },
        onToggleSdkInit = { app, allow -> toggledInit += app to allow },
    )

    private val key = ComponentKey(component, WORK)

    private fun show(inBatch: Set<ComponentKey> = emptySet(), switches: Map<ComponentKey, SwitchRequest> = emptyMap()) {
        composeTestRule.setContent {
            BlockerTheme {
                RuleMatchedAppList(
                    ruleMatchedAppListUiState = MatchedAppsUiState.Loaded(listOf(workApp)),
                    inBatch = inBatch,
                    switches = switches,
                    actions = actions,
                )
            }
        }
    }

    private fun text(id: Int, vararg args: Any) = composeTestRule.activity.getString(id, *args)

    @Test
    fun givenWorkApp_whenOpened_thenItsDetailOpensForTheWorkProfile() {
        show()

        composeTestRule.onNodeWithContentDescription(text(uiString.core_ui_more_menu)).performClick()
        composeTestRule.onNodeWithText(text(uiString.core_ui_open_app_detail)).performClick()

        assertThat(opened).containsExactly(AppKey("com.w", WORK))
        assertThat(opened.single().userIdFor(OWNER)).isEqualTo(WORK.value)
        assertThat(AppKey("com.w", OWNER).userIdFor(OWNER)).isNull()
    }

    @Test
    fun givenWorkApp_whenBlockAllIsChosen_thenItsAppIsAsked() {
        show()

        composeTestRule.onNodeWithContentDescription(text(uiString.core_ui_more_menu)).performClick()
        composeTestRule.onNodeWithText(text(uiString.core_ui_block_all_components)).performClick()

        assertThat(blocked).containsExactly(AppKey("com.w", WORK))
    }

    @Test
    fun givenExpandedApp_whenTheSwitchIsTapped_thenItAsksToTurnItOff() {
        show()
        composeTestRule.onNodeWithText("Work app").performClick()

        composeTestRule.onNode(isToggleable()).assertIsOn().performClick()

        // Named with the work profile, the user of the app the row is in.
        assertThat(switched).containsExactly(ComponentKey(component, WORK) to false)
    }

    @Test
    fun givenSwitchTurned_whenItsChangeRuns_thenTheSwitchShowsTheTargetAndIgnoresTaps() {
        show(switches = mapOf(key to SwitchRequest(target = false)))
        composeTestRule.onAllNodesWithContentDescription(text(uiString.core_ui_expand_list))[0].performClick()

        composeTestRule.onNode(isToggleable()).assertIsOff().assertIsEnabled().assert(hasClickAction().not()).performClick()

        assertThat(switched).isEmpty()
    }

    @Test
    fun givenRowWithNotes_whenTappedAndPressedLong_thenTheNotesOpenAndMenuOpens() {
        val row = ComponentRow(component, ComponentType.RECEIVER, enabled = true, description = "Receives pushes", disableEffect = "Pushes stop")
        composeTestRule.setContent {
            BlockerTheme {
                RuleMatchedAppList(ruleMatchedAppListUiState = MatchedAppsUiState.Loaded(listOf(workApp.copy(rows = listOf(row)))), actions = actions)
            }
        }
        composeTestRule.onNodeWithText("Work app").performClick()

        composeTestRule.onNodeWithText(component.simpleName).performClick()
        composeTestRule.onNodeWithText("Pushes stop").assertIsDisplayed()
        composeTestRule.onNodeWithText(component.simpleName).performTouchInput { longClick() }

        composeTestRule.onNodeWithText(text(uiString.core_ui_copy_name)).assertIsDisplayed()
    }

    @Test
    fun givenRequestOfAnotherUser_whenShown_thenTheRowShowsItsOwnCachedState() {
        show(inBatch = setOf(ComponentKey(component, OWNER)), switches = mapOf(ComponentKey(component, OWNER) to SwitchRequest(target = false)))
        composeTestRule.onAllNodesWithContentDescription(text(uiString.core_ui_expand_list))[0].performClick()

        composeTestRule.onNode(isToggleable()).assertIsOn().assertIsEnabled()
    }

    @Test
    fun givenEndedRequest_whenTheCacheReachesTheReadBack_thenItSettlesForTheWorkProfile() {
        val ended = SwitchRequest(target = false, ended = true)
        var rows by mutableStateOf(workApp.rows)
        composeTestRule.setContent {
            BlockerTheme {
                RuleMatchedAppList(
                    ruleMatchedAppListUiState = MatchedAppsUiState.Loaded(listOf(workApp.copy(rows = rows))),
                    switches = mapOf(key to ended),
                    actions = actions,
                )
            }
        }
        composeTestRule.onAllNodesWithContentDescription(text(uiString.core_ui_expand_list))[0].performClick()
        composeTestRule.onNode(isToggleable()).assertIsOff()
        composeTestRule.runOnIdle { assertThat(settled).isEmpty() }

        rows = rows.map { it.copy(enabled = false) }

        composeTestRule.runOnIdle { assertThat(settled).containsExactly(key to ended) }
    }

    @Test
    fun givenBatchChangeInFlight_whenTheSwitchIsTapped_thenTheSwitchIsDisabled() {
        show(inBatch = setOf(key))
        composeTestRule.onAllNodesWithContentDescription(text(uiString.core_ui_expand_list))[0].performClick()

        composeTestRule.onNode(isToggleable()).assertIsOn().assertIsNotEnabled().performClick()

        assertThat(switched).isEmpty()
    }

    @Test
    fun givenBlockedComponent_whenShown_thenItsSwitchIsOff() {
        composeTestRule.setContent {
            BlockerTheme {
                RuleMatchedAppList(
                    ruleMatchedAppListUiState = MatchedAppsUiState.Loaded(listOf(workApp.copy(rows = workApp.rows.map { it.copy(enabled = false) }))),
                    actions = actions,
                )
            }
        }
        composeTestRule.onNodeWithText("Work app").performClick()

        composeTestRule.onNode(isToggleable()).assertIsOff()
    }

    @Test
    fun givenAService_whenItsMenuIsOpened_thenNeitherARunningMarkerNorStopAreOffered() {
        // As before this screen read the cache: it never read which services run.
        composeTestRule.setContent {
            BlockerTheme {
                RuleMatchedAppList(
                    ruleMatchedAppListUiState = MatchedAppsUiState.Loaded(
                        listOf(workApp.copy(rows = listOf(ComponentRow(component, ComponentType.SERVICE, enabled = true)))),
                    ),
                    actions = actions,
                )
            }
        }
        composeTestRule.onNodeWithText("Work app").performClick()

        composeTestRule.onNodeWithText(component.simpleName).performTouchInput { longClick() }

        composeTestRule.onNodeWithText(text(uiString.core_ui_copy_name)).assertIsDisplayed()
        composeTestRule.onNodeWithText(text(uiString.core_ui_stop_service)).assertDoesNotExist()
        composeTestRule.onNodeWithText(text(uiString.core_ui_running)).assertDoesNotExist()
    }

    @Test
    fun givenZeroComponentMatchedApp_whenShown_thenTappingOpensAppDetailAndHidesBatchActions() {
        val dexOnlyApp = workApp.copy(rows = emptyList())
        composeTestRule.setContent {
            BlockerTheme {
                RuleMatchedAppList(
                    ruleMatchedAppListUiState = MatchedAppsUiState.Loaded(listOf(dexOnlyApp)),
                    actions = actions,
                )
            }
        }

        composeTestRule.onNodeWithContentDescription(text(uiString.core_ui_expand_list)).assertDoesNotExist()
        composeTestRule.onNodeWithText(text(ruledetailString.feature_ruledetail_api_code_only_no_components)).assertIsDisplayed()
        composeTestRule.onNodeWithText("Work app").performClick()
        assertThat(opened).containsExactly(AppKey("com.w", WORK))

        composeTestRule.onNodeWithContentDescription(text(uiString.core_ui_more_menu)).performClick()
        composeTestRule.onNodeWithText(text(uiString.core_ui_open_app_detail)).assertIsDisplayed()
        composeTestRule.onNodeWithText(text(uiString.core_ui_block_all_components)).assertDoesNotExist()
        composeTestRule.onNodeWithText(text(uiString.core_ui_enable_all_components)).assertDoesNotExist()
    }

    @Test
    fun givenZeroComponentMatchedAppWithInitControl_whenExpandedAndToggled_thenShowsInitSwitchAndBlockedSubtitle() {
        var hookApp by mutableStateOf(
            MatchedApp(
                app = AppKey("com.a", OWNER),
                label = "Alpha",
                icon = null,
                rows = emptyList(),
                hookSupported = true,
                initBlocked = false,
            ),
        )
        composeTestRule.setContent {
            BlockerTheme {
                RuleMatchedAppList(
                    ruleMatchedAppListUiState = MatchedAppsUiState.Loaded(listOf(hookApp)),
                    ruleName = "Firebase Analytics",
                    actions = actions,
                )
            }
        }

        // Collapsed row shows "Initialization control" and does not navigate to app detail on tap.
        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_hook_init_control)).assertIsDisplayed()
        composeTestRule.onNodeWithTag("rule:hookSwitch:com.a").assertDoesNotExist()

        // Expanding reveals the Allow initialization switch directly inside Rule Detail.
        composeTestRule.onNodeWithText("Alpha").performClick()
        assertThat(opened).isEmpty()
        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_hook_allow_init)).assertIsDisplayed()
        composeTestRule.onNodeWithTag("rule:hookSwitch:com.a").assertIsDisplayed().assertIsOn().performClick()
        assertThat(toggledInit).containsExactly(AppKey("com.a", OWNER) to false)

        // Updating state to blocked updates switch and row subtitle to "Initialization blocked".
        hookApp = hookApp.copy(initBlocked = true)
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("rule:hookSwitch:com.a").assertIsOff()
        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_hook_init_blocked)).assertIsDisplayed()
    }

    @Test
    fun givenHookableAppWithComponents_whenExpanded_thenShowsInitSwitchComponentsHeaderAndCompactSubtitle() {
        val ownApp = MatchedApp(
            app = AppKey("com.a", OWNER),
            label = "Alpha",
            icon = null,
            rows = listOf(ComponentRow(id("com.a", "Main"), ComponentType.SERVICE, enabled = true)),
            hookSupported = true,
            initBlocked = true,
        )
        composeTestRule.setContent {
            BlockerTheme {
                RuleMatchedAppList(
                    ruleMatchedAppListUiState = MatchedAppsUiState.Loaded(listOf(ownApp)),
                    ruleName = "Firebase Analytics",
                    actions = actions,
                )
            }
        }

        composeTestRule.onNodeWithText(
            "${text(uiString.core_ui_sdk_blocked_ratio, 0, 1)} · ${text(uiString.core_ui_sdk_hook_init_blocked)}",
        ).assertIsDisplayed()

        composeTestRule.onNodeWithText("Alpha").performClick()
        composeTestRule.onNodeWithTag("rule:hookSwitch:com.a").assertIsDisplayed().assertIsOff()
        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_components_section, 1)).assertIsDisplayed()
        composeTestRule.onNodeWithText("Main").assertIsDisplayed()
    }
}
