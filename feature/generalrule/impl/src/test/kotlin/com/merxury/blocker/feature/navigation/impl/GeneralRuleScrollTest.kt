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

package com.merxury.blocker.feature.navigation.impl

import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.testing.util.MainDispatcherRule
import com.merxury.blocker.core.ui.LocalSnackbarHostState
import com.merxury.blocker.feature.generalrule.impl.GeneralRulesScreen
import dagger.hilt.android.testing.HiltTestApplication
import kotlinx.coroutines.CompletableDeferred
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class)
class GeneralRuleScrollTest {
    @get:Rule(order = 0)
    val mainDispatcherRule = MainDispatcherRule()

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var fixture: GeneralRuleFixture

    @Before
    fun setUp() {
        fixture = GeneralRuleFixture(mainDispatcherRule.testDispatcher)
        fixture.rules.sendRuleList(List(RULES) { rule(it + 1, "com.tracker.") })
        fixture.installedApps.sendApps(listOf(installedApp("com.a")))
        fixture.components.sendComponents(OWNER, listOf(component("com.a", "com.tracker.A")))
        fixture.selectedUsers.sendUsers(listOf(ownerUser))
    }

    @Test
    fun givenAScrolledList_whenReturningMuchLater_thenItKeepsItsPlace() {
        var open by mutableStateOf(true)
        composeTestRule.setContent {
            BlockerTheme {
                CompositionLocalProvider(LocalSnackbarHostState provides SnackbarHostState()) {
                    val states = rememberSaveableStateHolder()
                    if (open) {
                        states.SaveableStateProvider("rules") {
                            GeneralRulesScreen(navigateToRuleDetail = {}, viewModel = fixture.viewModel)
                        }
                    }
                }
            }
        }
        pass(1_000)
        composeTestRule.onNodeWithTag("rule:list").performScrollToIndex(SCROLLED_TO)
        composeTestRule.onNodeWithText("Rule $SCROLLED_TO").assertIsDisplayed()

        open = false
        pass(30_000)
        composeTestRule.onNodeWithTag("rule:list").assertDoesNotExist()
        val reading = CompletableDeferred<Unit>()
        fixture.rules.catalogGate = reading
        open = true
        pass(1_000)
        reading.complete(Unit)
        pass(1_000)

        composeTestRule.onNodeWithText("Rule $SCROLLED_TO").assertIsDisplayed()
    }

    private fun pass(millis: Long) {
        composeTestRule.waitForIdle()
        composeTestRule.runOnIdle { mainDispatcherRule.testDispatcher.scheduler.advanceTimeBy(millis) }
        composeTestRule.waitForIdle()
    }

    private companion object {
        const val RULES = 200
        const val SCROLLED_TO = 150
    }
}
