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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.legacyGeneralRuleId
import com.merxury.blocker.feature.ruledetail.impl.component.RuleDescription
import com.merxury.blocker.feature.ruledetail.impl.component.isSafeHttpUrl
import dagger.hilt.android.testing.HiltTestApplication
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.merxury.blocker.feature.ruledetail.api.R.string as ruledetailString

@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class)
class RuleDescriptionTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private fun text(id: Int) = composeTestRule.activity.getString(id)

    @Test
    fun givenWebsiteAndUnknownMetadata_whenDisplayed_thenOpensUrlAndHidesUnknownAndRedundantFields() {
        val openedUrls = mutableListOf<String>()
        val fakeUriHandler = object : UriHandler {
            override fun openUri(uri: String) {
                openedUrls += uri
            }
        }
        val rule = GeneralRule(
            id = legacyGeneralRuleId(10),
            legacyRuleId = 10,
            name = "Firebase Analytics",
            company = null,
            category = "analytics",
            capabilities = listOf("behavior-analytics"),
            description = "Analytics SDK.",
            website = "https://firebase.google.com/products/analytics",
            safeToBlock = null,
            sideEffect = null,
            hasInitControl = true,
            declaredComponentCount = 42,
            searchKeyword = listOf("com.google.firebase.analytics"),
            contributors = listOf("Blocker"),
        )

        composeTestRule.setContent {
            CompositionLocalProvider(LocalUriHandler provides fakeUriHandler) {
                BlockerTheme {
                    RuleDescription(rule = rule)
                }
            }
        }

        // Website card opens HTTPS URL cleanly.
        composeTestRule.onNodeWithTag("ruleDetail:websiteCard").assertIsDisplayed().performClick()
        assertThat(openedUrls).containsExactly("https://firebase.google.com/products/analytics")

        // Initialization control is shown; unknown safeToBlock / sideEffect and Hero-redundant category are omitted.
        composeTestRule.onNodeWithText(text(ruledetailString.feature_ruledetail_api_init_control)).assertIsDisplayed()
        composeTestRule.onNodeWithText(text(ruledetailString.feature_ruledetail_api_safe_to_block)).assertDoesNotExist()
        composeTestRule.onNodeWithText(text(ruledetailString.feature_ruledetail_api_side_effect)).assertDoesNotExist()
        composeTestRule.onNodeWithText(text(ruledetailString.feature_ruledetail_api_category)).assertDoesNotExist()
        composeTestRule.onNodeWithText("42").assertDoesNotExist()

        // Technical info starts collapsed and expands on tap to reveal keywords and contributors.
        composeTestRule.onNodeWithText("com.google.firebase.analytics").assertDoesNotExist()
        composeTestRule.onNodeWithTag("ruleDetail:technicalInfoToggle").performScrollTo().assertIsDisplayed().performClick()
        composeTestRule.onNodeWithText("com.google.firebase.analytics").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("Blocker").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun givenCompanyWithKnownSafetyAndNonHttpWebsite_whenDisplayed_thenShowsCategoryAndIgnoresUnsafeScheme() {
        val openedUrls = mutableListOf<String>()
        val fakeUriHandler = object : UriHandler {
            override fun openUri(uri: String) {
                openedUrls += uri
            }
        }
        val rule = GeneralRule(
            id = legacyGeneralRuleId(11),
            legacyRuleId = 11,
            name = "Example SDK",
            company = "Example Corp",
            category = "advertising",
            website = "javascript:alert(1)",
            safeToBlock = true,
            sideEffect = "No ads shown",
        )

        composeTestRule.setContent {
            CompositionLocalProvider(LocalUriHandler provides fakeUriHandler) {
                BlockerTheme {
                    RuleDescription(rule = rule)
                }
            }
        }

        // Unsafe URL scheme is not clickable.
        composeTestRule.onNodeWithTag("ruleDetail:websiteCard").performClick()
        assertThat(openedUrls).isEmpty()

        // Because Hero displays company instead of category, category is shown in the metadata card.
        composeTestRule.onNodeWithText(text(ruledetailString.feature_ruledetail_api_category)).assertIsDisplayed()
        composeTestRule.onNodeWithText(text(ruledetailString.feature_ruledetail_api_safe_to_block)).assertIsDisplayed()
        composeTestRule.onNodeWithText(text(ruledetailString.feature_ruledetail_api_yes)).assertIsDisplayed()
        composeTestRule.onNodeWithText("No ads shown").assertIsDisplayed()
        composeTestRule.onNodeWithTag("ruleDetail:technicalInfoToggle").assertDoesNotExist()
    }

    @Test
    fun givenMalformedOrSpoofedUrls_whenValidated_thenRejectedBySafeHttpCheck() {
        assertThat(isSafeHttpUrl("https://firebase.google.com/products/analytics")).isTrue()
        assertThat(isSafeHttpUrl("http://example.org")).isTrue()
        assertThat(isSafeHttpUrl("https://")).isFalse()
        assertThat(isSafeHttpUrl("https://user:pass@example.com")).isFalse()
        assertThat(isSafeHttpUrl("javascript:alert(1)")).isFalse()
    }
}
