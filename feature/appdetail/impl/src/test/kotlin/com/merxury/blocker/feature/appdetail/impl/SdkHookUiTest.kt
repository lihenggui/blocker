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
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.model.sdk.SdkHookAppState
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.ui.TabState
import com.merxury.blocker.core.ui.component.ComponentRowActions
import com.merxury.blocker.core.ui.sdkhook.SdkHookDialog
import com.merxury.blocker.core.ui.sdkhook.SdkHookStatusDialog
import com.merxury.blocker.feature.appdetail.api.R.string
import com.merxury.blocker.feature.appdetail.api.navigation.AppDetailTabs
import com.merxury.blocker.feature.appdetail.impl.sdk.SdkContent
import dagger.hilt.android.testing.HiltTestApplication
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.merxury.blocker.core.ui.R.string as uiString

@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class)
class SdkHookUiTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private fun text(id: Int, vararg args: Any) = composeTestRule.activity.getString(id, *args)

    @Test
    fun givenHookableAndNonHookableSdks_whenExpanded_thenInitSwitchAndComponentsShowOnlyWhereSupported() {
        val rules = listOf(
            MatchedRule(
                key = "sdk:com.example.firebase",
                ruleId = null,
                title = "Firebase Analytics",
                icon = null,
                rows = previewServiceRows.take(1),
                sdkId = "com.example.firebase",
                hookSupported = true,
            ),
            MatchedRule(
                key = "sdk:com.example.ads",
                ruleId = null,
                title = "Example Ads",
                icon = null,
                rows = emptyList(),
                sdkId = "com.example.ads",
                hookSupported = true,
            ),
            MatchedRule(
                key = "sdk:com.example.plain",
                ruleId = null,
                title = "Plain SDK",
                icon = null,
                rows = emptyList(),
                sdkId = "com.example.plain",
                hookSupported = false,
            ),
        )
        var hookState by mutableStateOf(
            SdkHookAppState(status = SdkHookExtensionStatus.NotInstalled, blockedSdkIds = emptySet()),
        )
        val toggles = mutableListOf<Pair<String, Boolean>>()
        var scopeRequests = 0

        composeTestRule.setContent {
            BlockerTheme {
                SdkContent(
                    data = MatchedRulesUiState.Loaded(rules),
                    inBatch = emptySet(),
                    switches = emptyMap(),
                    actions = ComponentRowActions(),
                    sdkHook = hookState,
                    onToggleSdkInit = { id, allow -> toggles += id to allow },
                    onRequestSdkHookScope = { scopeRequests++ },
                )
            }
        }

        // Collapsed rows show compact ratio + initialization state and never show switches.
        composeTestRule.onNodeWithTag("app:sdkScopeBanner").assertDoesNotExist()
        composeTestRule.onNodeWithTag("sdk:hookSwitch:com.example.firebase").assertDoesNotExist()
        composeTestRule.onNodeWithTag("sdk:hookSwitch:com.example.ads").assertDoesNotExist()
        composeTestRule.onNodeWithTag("sdk:hookSwitch:com.example.plain").assertDoesNotExist()
        composeTestRule.onNodeWithText(
            "${text(uiString.core_ui_sdk_blocked_ratio, 0, 1)} · ${text(uiString.core_ui_sdk_hook_init_control)}",
        ).assertIsDisplayed()
        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_hook_init_control)).assertIsDisplayed()

        // Expanding a component+hook SDK reveals Allow initialization + Components (1) + component row.
        composeTestRule.onNodeWithText("Firebase Analytics").performClick()
        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_hook_allow_init)).assertIsDisplayed()
        composeTestRule.onNodeWithTag("sdk:hookSwitch:com.example.firebase").assertIsDisplayed().assertIsOn()
        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_components_section, 1)).assertIsDisplayed()
        composeTestRule.onNodeWithText(previewServiceRows.first().id.simpleName).assertIsDisplayed()

        // Collapse Firebase so we can assert a 0-component hookable SDK shows only Allow initialization.
        composeTestRule.onNodeWithText("Firebase Analytics").performClick()
        composeTestRule.onNodeWithText("Example Ads").performClick()
        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_hook_allow_init)).assertIsDisplayed()
        composeTestRule.onNodeWithTag("sdk:hookSwitch:com.example.ads").assertIsDisplayed().assertIsOn()
        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_components_section, 0)).assertDoesNotExist()

        // Non-hookable 0-component SDK lives behind the collapsed Detected only toggle and renders no switch.
        composeTestRule.onNodeWithText("Plain SDK").assertDoesNotExist()
        composeTestRule.onNodeWithTag("sdk:detectedOnlyToggle").assertIsDisplayed().performClick()
        composeTestRule.onNodeWithText("Plain SDK").assertIsDisplayed().performClick()
        composeTestRule.onNodeWithTag("sdk:hookSwitch:com.example.plain").assertDoesNotExist()

        // Tapping anywhere on the Allow initialization row toggles once.
        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_hook_allow_init)).performClick()
        assertThat(toggles).containsExactly("com.example.ads" to false)

        // Pending row rejects taps.
        hookState = hookState.copy(pendingSdkIds = setOf("com.example.ads"))
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("sdk:hookSwitch:com.example.ads").performClick()
        assertThat(toggles).containsExactly("com.example.ads" to false)

        // OutOfScope without a blocked SDK needs no banner: blocking one asks for the scope by itself.
        hookState = SdkHookAppState(status = SdkHookExtensionStatus.OutOfScope, blockedSdkIds = emptySet())
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("app:sdkScopeBanner").assertDoesNotExist()

        // OutOfScope with a blocked SDK -> dismissible tonal banner appears; add to scope & dismiss work.
        hookState = SdkHookAppState(
            status = SdkHookExtensionStatus.OutOfScope,
            blockedSdkIds = setOf("com.example.ads"),
        )
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("app:sdkScopeBanner").assertIsDisplayed()
        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_hook_init_blocked)).assertIsDisplayed()
        composeTestRule.onNodeWithTag("sdk:hookSwitch:com.example.ads").assertIsOff()
        composeTestRule.onNodeWithText(text(string.feature_appdetail_api_sdk_hook_add_to_scope)).performClick()
        assertThat(scopeRequests).isEqualTo(1)
        composeTestRule.onNodeWithTag("app:sdkScopeBannerDismiss").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("app:sdkScopeBanner").assertDoesNotExist()
    }

    @Test
    fun givenAwaitingScopeDialog_whenCancelTapped_thenDismisses() {
        var dismissed = 0
        composeTestRule.setContent {
            BlockerTheme {
                SdkHookStatusDialog(
                    dialog = SdkHookDialog.AwaitingScope,
                    appLabel = "Sample App",
                    onDismiss = { dismissed++ },
                    onOpenDownload = {},
                    onRecheck = {},
                )
            }
        }

        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_hook_awaiting_scope_title)).assertIsDisplayed()
        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_hook_awaiting_scope_message, "Sample App")).assertIsDisplayed()
        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_hook_recheck)).assertDoesNotExist()
        composeTestRule.onNodeWithText(text(android.R.string.cancel)).performClick()
        assertThat(dismissed).isEqualTo(1)
    }

    @Test
    fun givenInstallDialog_whenDownloadTapped_thenInvokesDownloadAndDismiss() {
        var downloads = 0
        var dismissed = 0
        composeTestRule.setContent {
            BlockerTheme {
                SdkHookStatusDialog(
                    dialog = SdkHookDialog.NotInstalled,
                    appLabel = "Sample App",
                    onDismiss = { dismissed++ },
                    onOpenDownload = { downloads++ },
                    onRecheck = {},
                )
            }
        }

        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_hook_install_title)).assertIsDisplayed()
        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_hook_download)).performClick()
        assertThat(downloads).isEqualTo(1)
        assertThat(dismissed).isEqualTo(1)
    }

    @Test
    fun givenBridgeUnavailableDialog_whenOpenAppInfoOrRecheckTapped_thenOpensSettingsOrKeepsDialogForRecheck() {
        var settingsOpened = 0
        var rechecks = 0
        var dismissed = 0
        composeTestRule.setContent {
            BlockerTheme {
                SdkHookStatusDialog(
                    dialog = SdkHookDialog.BridgeUnavailable,
                    appLabel = "Sample App",
                    onDismiss = { dismissed++ },
                    onOpenDownload = {},
                    onRecheck = { rechecks++ },
                    onOpenExtensionSettings = { settingsOpened++ },
                )
            }
        }

        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_hook_bridge_unavailable_title)).assertIsDisplayed()
        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_hook_open_app_info)).performClick()
        assertThat(settingsOpened).isEqualTo(1)
        assertThat(dismissed).isEqualTo(1)

        // Recheck keeps the dialog visible until the ViewModel observes a status change.
        composeTestRule.onNodeWithText(text(uiString.core_ui_sdk_hook_recheck)).performClick()
        assertThat(rechecks).isEqualTo(1)
        assertThat(dismissed).isEqualTo(1)
    }

    @Test
    fun givenRestartSnackbarWithForceStop_whenActionPerformed_thenTriggersForceStop() {
        val snackbar = SnackbarHostState()
        var forceStopped = 0
        var consumed = 0
        val listState = ComponentListUiState(
            tabs = TabState(listOf(AppDetailTabs.Sdk, AppDetailTabs.Info), AppDetailTabs.Sdk),
            message = ListMessage.SdkHookRestartRequired(id = 1L, canForceStop = true),
        )
        composeTestRule.setContent {
            ScreenMessages(
                header = AppHeaderUiState(),
                list = listState,
                control = ControlUiState(),
                snackbarHostState = snackbar,
                onListMessageConsume = { consumed++ },
                onControlMessageConsume = {},
                onGrantAccess = {},
                onForceStopApp = { forceStopped++ },
                onRuleWorkConsume = {},
            )
        }

        val current = composeTestRule.runOnIdle { snackbar.currentSnackbarData }
        assertThat(current?.visuals?.message).isEqualTo(text(uiString.core_ui_sdk_hook_restart_required))
        assertThat(current?.visuals?.actionLabel).isEqualTo(text(uiString.core_ui_force_stop))

        composeTestRule.runOnIdle { current?.performAction() }
        composeTestRule.waitForIdle()
        assertThat(consumed).isEqualTo(1)
        assertThat(forceStopped).isEqualTo(1)
    }

    @Test
    fun givenTwoConsecutiveRestartPrompts_whenSecondReplacesFirst_thenPreservesSecondPrompt() {
        val snackbar = SnackbarHostState()
        val first = ListMessage.SdkHookRestartRequired(id = 1L, canForceStop = true)
        val second = ListMessage.SdkHookRestartRequired(id = 2L, canForceStop = true)
        var listState by mutableStateOf(
            ComponentListUiState(
                tabs = TabState(listOf(AppDetailTabs.Sdk, AppDetailTabs.Info), AppDetailTabs.Sdk),
                message = first,
            ),
        )
        val consumed = mutableListOf<ListMessage>()
        composeTestRule.setContent {
            ScreenMessages(
                header = AppHeaderUiState(),
                list = listState,
                control = ControlUiState(),
                snackbarHostState = snackbar,
                onListMessageConsume = { shown ->
                    consumed += shown
                    if (listState.message == shown) listState = listState.copy(message = null)
                },
                onControlMessageConsume = {},
                onGrantAccess = {},
                onForceStopApp = {},
                onRuleWorkConsume = {},
            )
        }

        composeTestRule.waitForIdle()
        listState = listState.copy(message = second)
        composeTestRule.waitForIdle()

        assertThat(listState.message).isEqualTo(second)
        assertThat(consumed).containsExactly(first)
        val current = composeTestRule.runOnIdle { snackbar.currentSnackbarData }
        assertThat(current?.visuals?.message).isEqualTo(text(uiString.core_ui_sdk_hook_restart_required))
        assertThat(current?.visuals?.actionLabel).isEqualTo(text(uiString.core_ui_force_stop))
    }

    @Test
    fun givenSdkTabDisappearsAtIndexZero_whenViewingReceiver_thenSelectedTabDoesNotShift() {
        var tabState by mutableStateOf(
            TabState(
                items = listOf(AppDetailTabs.Sdk, AppDetailTabs.Receiver, AppDetailTabs.Service, AppDetailTabs.Info),
                selectedItem = AppDetailTabs.Receiver,
            ),
        )
        val selectedEvents = mutableListOf<AppDetailTabs>()
        val header = AppHeaderUiState(app = previewHeaderApp)

        composeTestRule.setContent {
            BlockerTheme {
                AppDetailContent(
                    header = header,
                    list = ComponentListUiState(
                        tabs = tabState,
                        components = ComponentsUiState.Loaded(
                            AppComponents(
                                receivers = previewActivityRows,
                                services = previewServiceRows,
                            ),
                        ),
                        matchedRules = MatchedRulesUiState.Loaded(emptyList()),
                    ),
                    control = ControlUiState(),
                    actions = AppDetailActions(onSelectTab = { selectedEvents += it }),
                )
            }
        }
        composeTestRule.waitForIdle()

        // Sdk tab removed at index 0 -> Receiver moves from index 1 to index 0 and stays displayed.
        tabState = TabState(
            items = listOf(AppDetailTabs.Receiver, AppDetailTabs.Service, AppDetailTabs.Info),
            selectedItem = AppDetailTabs.Receiver,
        )
        composeTestRule.waitForIdle()

        assertThat(selectedEvents).isEmpty()
        composeTestRule.onNodeWithText(previewActivityRows.first().id.simpleName).assertIsDisplayed()

        // Sdk tab reinserted at index 0 -> Receiver shifts back to index 1 and stays displayed.
        tabState = TabState(
            items = listOf(AppDetailTabs.Sdk, AppDetailTabs.Receiver, AppDetailTabs.Service, AppDetailTabs.Info),
            selectedItem = AppDetailTabs.Receiver,
        )
        composeTestRule.waitForIdle()

        assertThat(selectedEvents).isEmpty()
        composeTestRule.onNodeWithText(previewActivityRows.first().id.simpleName).assertIsDisplayed()
    }
}
