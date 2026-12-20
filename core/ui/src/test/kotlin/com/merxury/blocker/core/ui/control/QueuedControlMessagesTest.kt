// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.ui.control

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.ui.R
import dagger.hilt.android.testing.HiltTestApplication
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

class QueuedControlMessagesTest {
    private val firstComponent = ComponentId("com.example", "com.example.First")
    private val secondComponent = ComponentId("com.example", "com.example.Second")

    @Test
    fun givenAComponentMessageIsShowing_whenEnqueuingAnotherForIt_thenPreservesTheHead() {
        val shown = componentMessage(1, firstComponent)
        val new = componentMessage(2, firstComponent)

        assertThat(listOf(shown).enqueue(new)).containsExactly(shown, new).inOrder()
    }

    @Test
    fun givenWaitingMessagesForDistinctComponents_whenEnqueuingAnUpdate_thenOnlyReplacesTheMatchingMessage() {
        val shown = batchMessage(1)
        val waiting = componentMessage(2, firstComponent)
        val other = componentMessage(3, secondComponent)
        val new = componentMessage(4, firstComponent)

        assertThat(listOf(shown, waiting, other).enqueue(new)).containsExactly(shown, other, new).inOrder()
    }

    @Test
    fun givenBatchSummariesAreWaiting_whenEnqueuingABatchSummary_thenKeepsAllSummaries() {
        val shown = componentMessage(1, firstComponent)
        val waiting = batchMessage(2)
        val new = batchMessage(3)

        assertThat(listOf(shown, waiting).enqueue(new)).containsExactly(shown, waiting, new).inOrder()
    }

    private fun componentMessage(id: Long, component: ComponentId) = QueuedControlMessage(
        id,
        ControlMessage.ComponentNotChanged(component.simpleName, ControlGoal.BLOCK),
        component,
    )

    private fun batchMessage(id: Long) = QueuedControlMessage(id, ControlMessage.BatchDone(notChanged = 1))
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HiltTestApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ControlMessageSnackbarTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>(effectContext = StandardTestDispatcher())

    @Test
    fun givenAQueuedMessage_whenDismissingTheSnackbar_thenReportsTheDisplayedMessageId() {
        val hostState = SnackbarHostState()
        val shownIds = mutableListOf<Long>()
        val message = QueuedControlMessage(42, ControlMessage.NoComponents)
        composeTestRule.setContent {
            MaterialTheme {
                SnackbarHost(hostState)
                ControlMessageSnackbar(listOf(message), hostState, onShow = { shownIds += it }, onGrantAccess = {})
            }
        }

        composeTestRule.onNodeWithText(text(R.string.core_ui_no_components)).assertIsDisplayed()
        composeTestRule.onNodeWithText(text(R.string.core_ui_grant_access)).assertDoesNotExist()
        composeTestRule.runOnIdle { assertThat(shownIds).isEmpty() }

        composeTestRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)

        composeTestRule.runOnIdle { assertThat(shownIds).containsExactly(message.id) }
    }

    @Test
    fun givenAMessageNeedsAccess_whenClickingGrantAccess_thenRequestsAccessAndReportsItShown() {
        val hostState = SnackbarHostState()
        val callbacks = mutableListOf<String>()
        val message = "Access is required"
        composeTestRule.setContent {
            MaterialTheme {
                SnackbarHost(hostState)
                AccessMessageSnackbar(
                    key = 42,
                    text = message,
                    needsAccess = true,
                    snackbarHostState = hostState,
                    onShow = { callbacks += "shown" },
                    onGrantAccess = { callbacks += "grant" },
                )
            }
        }

        composeTestRule.onNodeWithText(message).assertIsDisplayed()
        composeTestRule.onNodeWithText(text(R.string.core_ui_grant_access)).assertIsDisplayed().performClick()

        composeTestRule.runOnIdle { assertThat(callbacks).containsExactly("grant", "shown").inOrder() }
    }

    @Test
    fun givenBatchSuccessSnackbarIsShowing_whenLeavingAndReturningToScreen_thenConsumesMessageAndDoesNotReplay() {
        val hostState = SnackbarHostState()
        val shownIds = mutableListOf<Long>()
        var visible by mutableStateOf(true)
        var messages by mutableStateOf(
            listOf(QueuedControlMessage(7L, ControlMessage.BatchDone(notChanged = 0))),
        )
        composeTestRule.setContent {
            MaterialTheme {
                SnackbarHost(hostState)
                if (visible) {
                    ControlMessageSnackbar(
                        messages = messages,
                        snackbarHostState = hostState,
                        onShow = { id ->
                            shownIds += id
                            messages = messages.filterNot { it.id == id }
                        },
                        onGrantAccess = {},
                    )
                }
            }
        }

        composeTestRule.onNodeWithText(text(R.string.core_ui_operation_completed)).assertIsDisplayed()
        composeTestRule.runOnIdle {
            assertThat(hostState.currentSnackbarData?.visuals?.duration).isEqualTo(SnackbarDuration.Short)
            assertThat(shownIds).isEmpty()
        }

        // Simulate navigating away before the snackbar auto-dismisses.
        visible = false
        composeTestRule.waitForIdle()
        assertThat(shownIds).containsExactly(7L)
        assertThat(messages).isEmpty()

        // Returning to the screen must not replay the consumed message.
        visible = true
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(text(R.string.core_ui_operation_completed)).assertDoesNotExist()
        assertThat(shownIds).containsExactly(7L)
    }

    @Test
    fun givenAMessageIsReplacedWhileShowing_whenRecomposed_thenConsumesOnlyPreviousId() {
        val hostState = SnackbarHostState()
        val shownIds = mutableListOf<Long>()
        var messages by mutableStateOf(
            listOf(QueuedControlMessage(1L, ControlMessage.NoComponents)),
        )
        composeTestRule.setContent {
            MaterialTheme {
                SnackbarHost(hostState)
                ControlMessageSnackbar(
                    messages = messages,
                    snackbarHostState = hostState,
                    onShow = { shownIds += it },
                    onGrantAccess = {},
                )
            }
        }

        composeTestRule.onNodeWithText(text(R.string.core_ui_no_components)).assertIsDisplayed()

        messages = listOf(QueuedControlMessage(2L, ControlMessage.BatchDone(notChanged = 0)))
        composeTestRule.waitForIdle()

        assertThat(shownIds).containsExactly(1L)
        composeTestRule.onNodeWithText(text(R.string.core_ui_operation_completed)).assertIsDisplayed()
    }

    @Test
    fun givenOccupiedSnackbarHost_whenLeavingCompositionWhileWaiting_thenDoesNotConsumeUnseenMessage() {
        val hostState = SnackbarHostState()
        val shownIds = mutableListOf<Long>()
        var visible by mutableStateOf(true)
        val messages = listOf(QueuedControlMessage(10L, ControlMessage.NoComponents))
        composeTestRule.setContent {
            MaterialTheme {
                SnackbarHost(hostState)
                LaunchedEffect(Unit) {
                    hostState.showSnackbar("Unrelated banner", duration = SnackbarDuration.Indefinite)
                }
                if (visible) {
                    ControlMessageSnackbar(
                        messages = messages,
                        snackbarHostState = hostState,
                        onShow = { shownIds += it },
                        onGrantAccess = {},
                    )
                }
            }
        }

        composeTestRule.onNodeWithText("Unrelated banner").assertIsDisplayed()
        assertThat(shownIds).isEmpty()

        // Leaving composition while still waiting behind the unrelated snackbar must keep ID 10 pending.
        visible = false
        composeTestRule.waitForIdle()
        assertThat(shownIds).isEmpty()
        composeTestRule.onNodeWithText("Unrelated banner").assertIsDisplayed()
    }

    private fun text(id: Int) = composeTestRule.activity.getString(id)
}
