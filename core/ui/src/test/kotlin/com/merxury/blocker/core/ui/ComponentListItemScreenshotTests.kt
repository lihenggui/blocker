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

package com.merxury.blocker.core.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import com.merxury.blocker.core.designsystem.component.segmentPadding
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.testing.util.DefaultRoborazziOptions
import com.merxury.blocker.core.testing.util.captureMultiTheme
import com.merxury.blocker.core.ui.component.ComponentListItem
import com.merxury.blocker.core.ui.component.ComponentRow
import com.merxury.blocker.core.ui.component.ComponentRowActions
import com.merxury.blocker.core.ui.component.SwitchRequest
import com.merxury.blocker.core.ui.previewparameter.previewComponentRows
import dagger.hilt.android.testing.HiltTestApplication
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import kotlin.test.Test

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = HiltTestApplication::class, qualifiers = "480dpi")
@LooperMode(LooperMode.Mode.PAUSED)
class ComponentListItemScreenshotTests {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val components = previewComponentRows()

    // A row with notes and a running service, a row whose switch was turned on and moved at once,
    // and a row a batch changes.
    @Test
    fun componentListItem_multipleThemes() {
        composeTestRule.captureMultiTheme("ComponentListItem") {
            Surface {
                ComponentListExample(
                    requests = mapOf(components[1] to SwitchRequest(target = true)),
                    inBatch = setOf(components[2]),
                )
            }
        }
    }

    @Test
    fun componentListItem_selected_multipleThemes() {
        composeTestRule.captureMultiTheme("ComponentListItem", "ComponentListItemSelected") {
            Surface {
                ComponentListExample(isSelectionMode = true, selected = setOf(components[1]))
            }
        }
    }

    @Test
    fun givenRowWithNotes_whenTapped_thenShowsTheNotesInFull() {
        captureOpen(darkTheme = false, fileName = "ComponentListItemOpen_light")
    }

    @Test
    fun givenRowWithNotesInDarkTheme_whenTapped_thenShowsTheNotesInFull() {
        captureOpen(darkTheme = true, fileName = "ComponentListItemOpen_dark")
    }

    @Test
    fun componentListItem_hugeFont() {
        composeTestRule.setContent {
            CompositionLocalProvider(
                LocalInspectionMode provides true,
            ) {
                DeviceConfigurationOverride(
                    DeviceConfigurationOverride.FontScale(2f),
                ) {
                    BlockerTheme {
                        Surface {
                            ComponentListExample()
                        }
                    }
                }
            }
        }
        composeTestRule.onRoot()
            .captureRoboImage(
                "src/test/screenshots/ComponentListItem" +
                    "/ComponentListItem_fontScale2.png",
                roborazziOptions = DefaultRoborazziOptions,
            )
    }

    // The notes of the first row opened by a tap: its whole description and its blocking effect.
    private fun captureOpen(darkTheme: Boolean, fileName: String) {
        composeTestRule.setContent {
            BlockerTheme(darkTheme = darkTheme) {
                Surface {
                    ComponentListExample()
                }
            }
        }
        composeTestRule.onNodeWithText(components[0].id.simpleName).performClick()
        composeTestRule.mainClock.advanceTimeBy(OPEN_ANIMATION_MILLIS)
        composeTestRule.onRoot()
            .captureRoboImage(
                "src/test/screenshots/ComponentListItem/$fileName.png",
                roborazziOptions = DefaultRoborazziOptions,
            )
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Composable
    private fun ComponentListExample(
        requests: Map<ComponentRow, SwitchRequest> = emptyMap(),
        inBatch: Set<ComponentRow> = emptySet(),
        isSelectionMode: Boolean = false,
        selected: Set<ComponentRow> = emptySet(),
    ) {
        Column {
            components.forEachIndexed { index, row ->
                ComponentListItem(
                    row = row,
                    shapes = ListItemDefaults.segmentedShapes(index, components.size),
                    actions = ComponentRowActions(),
                    modifier = Modifier.segmentPadding(index, components.size),
                    request = requests[row],
                    inBatch = row in inBatch,
                    isSelectionMode = isSelectionMode,
                    isSelected = row in selected,
                )
            }
        }
    }

    private companion object {
        // Long enough for the spatial and effects springs of the expressive motion scheme to settle.
        const val OPEN_ANIMATION_MILLIS = 2_000L
    }
}
