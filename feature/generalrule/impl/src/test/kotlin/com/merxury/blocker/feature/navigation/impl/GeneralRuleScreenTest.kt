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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.legacyGeneralRuleId
import com.merxury.blocker.feature.generalrule.impl.GeneralRuleUiState
import com.merxury.blocker.feature.generalrule.impl.GeneralRulesScreen
import dagger.hilt.android.testing.HiltTestApplication
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.merxury.blocker.core.ui.R.string as uiString
import com.merxury.blocker.feature.generalrule.api.R.string as generalruleString

@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class)
class GeneralRuleScreenTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private fun text(id: Int, vararg args: Any) = composeTestRule.activity.getString(id, *args)

    @Test
    fun givenSelectedCategory_whenOpeningBatchMenuAndDialog_thenShowsCategoryScopedCopy() {
        val blockedCategories = mutableListOf<String?>()
        val advertisingLabel = text(uiString.core_ui_sdk_category_advertising)
        val matched = listOf(
            GeneralRule(
                id = legacyGeneralRuleId(1),
                legacyRuleId = 1,
                name = "AdMob",
                category = "advertising",
                matchedAppCount = 2,
            ),
        )

        composeTestRule.setContent {
            BlockerTheme {
                GeneralRulesScreen(
                    uiState = GeneralRuleUiState.Success(
                        matchedRules = matched,
                        unmatchedRules = emptyList(),
                        matchProgress = 1F,
                        selectedCategory = "advertising",
                        availableCategories = listOf("advertising", "analytics"),
                        batchActionsEnabled = true,
                    ),
                    onBlockAllClick = { blockedCategories += it },
                )
            }
        }

        composeTestRule.onNodeWithContentDescription(text(uiString.core_ui_more_menu)).performClick()
        val blockInCategory = text(generalruleString.feature_generalrule_api_block_all_in_category, advertisingLabel)
        composeTestRule.onNodeWithText(blockInCategory).assertIsDisplayed().performClick()
        composeTestRule.onNodeWithText(
            text(generalruleString.feature_generalrule_api_block_all_in_category_confirmation, advertisingLabel),
        ).assertIsDisplayed()
        composeTestRule.onNodeWithText(text(android.R.string.ok)).performClick()

        assertThat(blockedCategories).containsExactly("advertising")
    }

    @Test
    fun givenCategoryBatchDialogOpen_whenActiveCategoryChanges_thenDialogDismissesWithoutRunning() {
        val blockedCategories = mutableListOf<String?>()
        val advertisingLabel = text(uiString.core_ui_sdk_category_advertising)
        val adRule = GeneralRule(
            id = legacyGeneralRuleId(1),
            legacyRuleId = 1,
            name = "AdMob",
            category = "advertising",
            matchedAppCount = 2,
        )
        var state by mutableStateOf(
            GeneralRuleUiState.Success(
                matchedRules = listOf(adRule),
                unmatchedRules = emptyList(),
                matchProgress = 1F,
                selectedCategory = "advertising",
                availableCategories = listOf("advertising"),
                batchActionsEnabled = true,
            ),
        )

        composeTestRule.setContent {
            BlockerTheme {
                GeneralRulesScreen(
                    uiState = state,
                    onBlockAllClick = { blockedCategories += it },
                )
            }
        }

        composeTestRule.onNodeWithContentDescription(text(uiString.core_ui_more_menu)).performClick()
        composeTestRule.onNodeWithText(
            text(generalruleString.feature_generalrule_api_block_all_in_category, advertisingLabel),
        ).performClick()
        composeTestRule.onNodeWithText(
            text(generalruleString.feature_generalrule_api_block_all_in_category_confirmation, advertisingLabel),
        ).assertIsDisplayed()

        // Active category resets to null (e.g. refresh removed category) -> dialog auto-dismisses.
        state = state.copy(selectedCategory = null, availableCategories = emptyList())
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText(
            text(generalruleString.feature_generalrule_api_block_all_in_category_confirmation, advertisingLabel),
        ).assertDoesNotExist()
        assertThat(blockedCategories).isEmpty()
    }
}
