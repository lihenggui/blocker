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

package com.merxury.blocker.core.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.legacyGeneralRuleId
import com.merxury.blocker.core.ui.rule.GeneralRulesList
import dagger.hilt.android.testing.HiltTestApplication
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class)
class GeneralRulesListTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private fun text(id: Int, vararg args: Any) = composeTestRule.activity.getString(id, *args)

    @Test
    fun givenMatchedAndUnmatchedRules_whenShown_thenNotFoundSectionStartsCollapsedAndExpandsOnClick() {
        val matched = listOf(
            GeneralRule(id = legacyGeneralRuleId(1), legacyRuleId = 1, name = "Matched SDK", matchedAppCount = 3),
        )
        val unmatched = listOf(
            GeneralRule(id = legacyGeneralRuleId(2), legacyRuleId = 2, name = "Unmatched SDK", matchedAppCount = 0),
        )

        composeTestRule.setContent {
            BlockerTheme {
                GeneralRulesList(
                    matchedRules = matched,
                    unmatchedRules = unmatched,
                )
            }
        }

        composeTestRule.onNodeWithText(text(R.string.core_ui_found_with_count, 1)).assertIsDisplayed()
        composeTestRule.onNodeWithText("Matched SDK").assertIsDisplayed()
        composeTestRule.onNodeWithTag("rule:notFoundToggle").assertIsDisplayed()
        composeTestRule.onNodeWithText(text(R.string.core_ui_not_found_with_count, 1)).assertIsDisplayed()
        composeTestRule.onNodeWithText("Unmatched SDK").assertDoesNotExist()

        composeTestRule.onNodeWithTag("rule:notFoundToggle").performClick()
        composeTestRule.onNodeWithText("Unmatched SDK").assertIsDisplayed()
    }

    @Test
    fun givenOnlyUnmatchedRules_whenShown_thenUnmatchedRulesDisplayDirectly() {
        val unmatched = listOf(
            GeneralRule(id = legacyGeneralRuleId(2), legacyRuleId = 2, name = "Unmatched SDK", matchedAppCount = 0),
        )

        composeTestRule.setContent {
            BlockerTheme {
                GeneralRulesList(
                    matchedRules = emptyList(),
                    unmatchedRules = unmatched,
                )
            }
        }

        composeTestRule.onNodeWithTag("rule:notFoundToggle").assertDoesNotExist()
        composeTestRule.onNodeWithText(text(R.string.core_ui_not_found_with_count, 1)).assertIsDisplayed()
        composeTestRule.onNodeWithText("Unmatched SDK").assertIsDisplayed()
    }
}
