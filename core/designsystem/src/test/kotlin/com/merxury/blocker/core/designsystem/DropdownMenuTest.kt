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

package com.merxury.blocker.core.designsystem

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.merxury.blocker.core.designsystem.component.BlockerAppTopBarMenu
import com.merxury.blocker.core.designsystem.component.DropDownMenuItem
import com.merxury.blocker.core.designsystem.icon.BlockerIcons
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DropdownMenuTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun givenExpandedOverflowMenu_whenStateIsRestored_thenMenuRemainsDisplayed() {
        val restorationTester = StateRestorationTester(composeTestRule)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val menuDesc = context.getString(R.string.core_designsystem_back)
        val itemLabel = context.getString(R.string.core_designsystem_search_icon)

        restorationTester.setContent {
            BlockerTheme {
                BlockerAppTopBarMenu(
                    menuIcon = BlockerIcons.MoreVert,
                    menuIconDesc = R.string.core_designsystem_back,
                    menuList = listOf(
                        DropDownMenuItem(
                            textRes = R.string.core_designsystem_search_icon,
                            onClick = {},
                        ),
                    ),
                )
            }
        }

        composeTestRule.onNodeWithContentDescription(menuDesc).performClick()
        composeTestRule.onNodeWithText(itemLabel).assertIsDisplayed()

        restorationTester.emulateSavedInstanceStateRestore()

        composeTestRule.onNodeWithText(itemLabel).assertIsDisplayed()
    }
}
