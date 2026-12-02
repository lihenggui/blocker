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

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.designsystem.component.BlockerCollapsingHeaderHero
import com.merxury.blocker.core.designsystem.component.BlockerCollapsingHeaderLayout
import com.merxury.blocker.core.designsystem.component.BlockerCollapsingTopBarPinnedRow
import com.merxury.blocker.core.designsystem.component.BlockerPullToRefreshBox
import com.merxury.blocker.core.designsystem.component.COLLAPSING_TOP_APP_BAR_ICON_TAG
import com.merxury.blocker.core.designsystem.component.CollapsingHeaderState
import com.merxury.blocker.core.designsystem.component.rememberCollapsingHeaderState
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import dagger.hilt.android.testing.HiltTestApplication
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class)
class CollapsingHeaderLayoutTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun givenScrolledList_whenDraggingDownMidList_thenScrollsListBeforeExpandingHeader() {
        lateinit var headerState: CollapsingHeaderState
        lateinit var listState: LazyListState
        lateinit var density: Density
        composeTestRule.setContent {
            BlockerTheme {
                density = LocalDensity.current
                headerState = rememberCollapsingHeaderState(initialCollapsedFraction = 1f)
                listState = rememberLazyListState(initialFirstVisibleItemIndex = 12, initialFirstVisibleItemScrollOffset = 0)
                BlockerCollapsingHeaderLayout(
                    state = headerState,
                    pinnedTopBar = {
                        BlockerCollapsingTopBarPinnedRow(
                            title = "Blocker",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                    collapsibleHero = {
                        BlockerCollapsingHeaderHero(
                            title = "Blocker",
                            subtitle = "com.merxury.blocker",
                            summary = "2.0.0",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("list"),
                    ) {
                        items((0 until 60).toList()) { index ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(56.dp),
                            ) {
                                Text("Row $index")
                            }
                        }
                    }
                }
            }
        }

        composeTestRule.waitForIdle()
        assertThat(headerState.isCollapsed).isTrue()
        val indexBeforePullDown = listState.firstVisibleItemIndex
        val offsetBeforePullDown = listState.firstVisibleItemScrollOffset
        assertThat(indexBeforePullDown).isEqualTo(12)

        // A downward drag mid-list should scroll the list upward without expanding the hero.
        // Assert while the pointer is still down so a transient header expansion cannot snap back.
        val dragPx = with(density) { 120.dp.toPx() }
        composeTestRule.onNodeWithTag("list").performTouchInput {
            down(Offset(centerX, centerY))
            moveBy(Offset(0f, dragPx), delayMillis = 300L)
        }
        composeTestRule.waitForIdle()

        val scrolledUp = listState.firstVisibleItemIndex < indexBeforePullDown ||
            (listState.firstVisibleItemIndex == indexBeforePullDown && listState.firstVisibleItemScrollOffset < offsetBeforePullDown)
        assertThat(scrolledUp).isTrue()
        assertThat(headerState.collapsedFraction).isEqualTo(1f)

        composeTestRule.onNodeWithTag("list").performTouchInput {
            advanceEventTime(200L)
            up()
        }
        composeTestRule.waitForIdle()
        assertThat(headerState.isCollapsed).isTrue()
    }

    @Test
    fun givenNonScrollableBody_whenDraggingHeaderDirectly_thenCollapsesAndExpands() {
        lateinit var headerState: CollapsingHeaderState
        composeTestRule.setContent {
            BlockerTheme {
                headerState = rememberCollapsingHeaderState()
                BlockerCollapsingHeaderLayout(
                    state = headerState,
                    pinnedTopBar = {
                        BlockerCollapsingTopBarPinnedRow(
                            title = "Blocker",
                            collapsedFraction = { headerState.collapsedFraction },
                            modifier = Modifier.testTag("pinned"),
                        )
                    },
                    collapsibleHero = {
                        BlockerCollapsingHeaderHero(
                            title = "Blocker",
                            subtitle = "com.merxury.blocker",
                            summary = "2.0.0",
                            collapsedFraction = { headerState.collapsedFraction },
                            modifier = Modifier.testTag("hero"),
                        )
                    },
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        Text("Empty")
                    }
                }
            }
        }

        composeTestRule.onNodeWithTag("hero").performTouchInput {
            swipeUp()
        }
        composeTestRule.waitForIdle()
        assertThat(headerState.isCollapsed).isTrue()

        composeTestRule.onNodeWithTag("pinned").performTouchInput {
            swipeDown()
        }
        composeTestRule.waitForIdle()
        assertThat(headerState.isExpanded).isTrue()
    }

    @Test
    fun givenCollapsedHeaderWithPullToRefresh_whenPullingDownAtTop_thenExpandsHeaderWithoutTriggeringRefresh() {
        lateinit var headerState: CollapsingHeaderState
        var refreshCount = 0
        composeTestRule.setContent {
            BlockerTheme {
                headerState = rememberCollapsingHeaderState(initialCollapsedFraction = 1f)
                BlockerCollapsingHeaderLayout(
                    state = headerState,
                    pinnedTopBar = {
                        BlockerCollapsingTopBarPinnedRow(
                            title = "Blocker",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                    collapsibleHero = {
                        BlockerCollapsingHeaderHero(
                            title = "Blocker",
                            subtitle = "com.merxury.blocker",
                            summary = "2.0.0",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                ) {
                    BlockerPullToRefreshBox(
                        isRefreshing = false,
                        onRefresh = { refreshCount++ },
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("list"),
                        ) {
                            items((0 until 30).toList()) { index ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(56.dp),
                                ) {
                                    Text("Row $index")
                                }
                            }
                        }
                    }
                }
            }
        }

        composeTestRule.waitForIdle()
        assertThat(headerState.isCollapsed).isTrue()

        // Pulling down by roughly the hero height expands the header without firing onRefresh.
        composeTestRule.onNodeWithTag("list").performTouchInput {
            down(Offset(centerX, top + 80f))
            moveBy(Offset(0f, 260f))
            up()
        }
        composeTestRule.waitForIdle()

        assertThat(headerState.isExpanded).isTrue()
        assertThat(refreshCount).isEqualTo(0)
    }

    @Test
    fun givenScrolledListWithPullToRefresh_whenCollapseDisabledToggled_thenPreservesListPosition() {
        var collapseEnabled by mutableStateOf(true)
        lateinit var listState: LazyListState
        composeTestRule.setContent {
            BlockerTheme {
                val headerState = rememberCollapsingHeaderState()
                listState = rememberLazyListState()
                BlockerCollapsingHeaderLayout(
                    state = headerState,
                    collapseEnabled = collapseEnabled,
                    pinnedTopBar = {
                        BlockerCollapsingTopBarPinnedRow(
                            title = "Blocker",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                    collapsibleHero = {
                        BlockerCollapsingHeaderHero(
                            title = "Blocker",
                            subtitle = "com.merxury.blocker",
                            summary = "2.0.0",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                ) {
                    BlockerPullToRefreshBox(
                        isRefreshing = false,
                        onRefresh = {},
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("list"),
                        ) {
                            items((0 until 60).toList()) { index ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(56.dp),
                                ) {
                                    Text("Row $index")
                                }
                            }
                        }
                    }
                }
            }
        }

        composeTestRule.onNodeWithTag("list").performTouchInput {
            swipeUp(startY = bottom * 0.8f, endY = top + 50f)
        }
        composeTestRule.onNodeWithTag("list").performTouchInput {
            swipeUp(startY = bottom * 0.8f, endY = top + 50f)
        }
        composeTestRule.waitForIdle()
        val indexBeforeToggle = listState.firstVisibleItemIndex
        assertThat(indexBeforeToggle).isGreaterThan(3)

        // Simulates entering selection mode: list must keep its scroll position.
        collapseEnabled = false
        composeTestRule.waitForIdle()
        assertThat(listState.firstVisibleItemIndex).isEqualTo(indexBeforeToggle)
    }

    @Test
    fun givenFadedOutHeroAtSeventyPercentCollapse_whenIconTapped_thenClickActionIsDisabled() {
        var launches = 0
        composeTestRule.setContent {
            BlockerTheme {
                BlockerCollapsingHeaderHero(
                    title = "Blocker",
                    subtitle = "com.merxury.blocker",
                    summary = "2.0.0",
                    collapsedFraction = { 0.70f },
                    onIconClick = { launches++ },
                )
            }
        }

        composeTestRule.onNodeWithTag(COLLAPSING_TOP_APP_BAR_ICON_TAG)
            .assert(hasClickAction().not())
            .performClick()

        assertThat(launches).isEqualTo(0)
    }

    @Test
    fun givenActiveRefresh_whenSwipingUp_thenCollapsesHeader() {
        lateinit var headerState: CollapsingHeaderState
        composeTestRule.setContent {
            BlockerTheme {
                headerState = rememberCollapsingHeaderState()
                BlockerCollapsingHeaderLayout(
                    state = headerState,
                    pinnedTopBar = {
                        BlockerCollapsingTopBarPinnedRow(
                            title = "Blocker",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                    collapsibleHero = {
                        BlockerCollapsingHeaderHero(
                            title = "Blocker",
                            subtitle = "com.merxury.blocker",
                            summary = "2.0.0",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                ) {
                    BlockerPullToRefreshBox(
                        isRefreshing = true,
                        onRefresh = {},
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("list"),
                        ) {
                            items((0 until 40).toList()) { index ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(56.dp),
                                ) {
                                    Text("Row $index")
                                }
                            }
                        }
                    }
                }
            }
        }

        composeTestRule.waitForIdle()
        assertThat(headerState.isExpanded).isTrue()

        composeTestRule.onNodeWithTag("list").performTouchInput {
            swipeUp(startY = bottom * 0.8f, endY = top + 50f)
        }
        composeTestRule.waitForIdle()

        assertThat(headerState.isCollapsed).isTrue()
    }

    @Test
    fun givenShortWindowWithHugeFont_whenRendered_thenReservesSpaceForDetailBody() {
        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 2f),
            ) {
                BlockerTheme {
                    val headerState = rememberCollapsingHeaderState()
                    BlockerCollapsingHeaderLayout(
                        state = headerState,
                        modifier = Modifier.size(width = 320.dp, height = 300.dp),
                        pinnedTopBar = {
                            BlockerCollapsingTopBarPinnedRow(
                                title = "Very Long Application Name That Wraps",
                                collapsedFraction = { headerState.collapsedFraction },
                            )
                        },
                        collapsibleHero = {
                            BlockerCollapsingHeaderHero(
                                title = "Very Long Application Name That Wraps Two Lines",
                                subtitle = "com.example.very.long.package.name.wrapping.across.lines",
                                summary = "2.4.1 (2410) · Work profile long label",
                                collapsedFraction = { headerState.collapsedFraction },
                            )
                        },
                        stickyHeader = {
                            Box(modifier = Modifier.fillMaxWidth().height(48.dp)) {
                                Text("Tabs")
                            }
                        },
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("body"),
                        ) {
                            Text("Detail content")
                        }
                    }
                }
            }
        }

        val bodyBounds = composeTestRule.onNodeWithTag("body").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertThat(bodyBounds.height.value).isAtLeast(90f)
    }

    @Test
    fun givenUltraShortWindow_whenRendered_thenStickyTabsDoNotOverlapBody() {
        composeTestRule.setContent {
            BlockerTheme {
                val headerState = rememberCollapsingHeaderState()
                BlockerCollapsingHeaderLayout(
                    state = headerState,
                    modifier = Modifier.size(width = 320.dp, height = 150.dp),
                    pinnedTopBar = {
                        BlockerCollapsingTopBarPinnedRow(
                            title = "Blocker",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                    collapsibleHero = {
                        BlockerCollapsingHeaderHero(
                            title = "Blocker",
                            subtitle = "com.merxury.blocker",
                            summary = "2.0.0",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                    stickyHeader = {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("tabs"),
                        ) {
                            Text("Tabs")
                        }
                    },
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("body"),
                    ) {
                        Text("Detail content")
                    }
                }
            }
        }

        val tabsBounds = composeTestRule.onNodeWithTag("tabs").getUnclippedBoundsInRoot()
        val bodyBounds = composeTestRule.onNodeWithTag("body").getUnclippedBoundsInRoot()
        assertThat(bodyBounds.top.value).isAtLeast(tabsBounds.bottom.value)
    }

    @Test
    fun givenHeaderWithNoRoomForHero_whenRendered_thenStillShowsPinnedTitle() {
        composeTestRule.setContent {
            BlockerTheme {
                val headerState = rememberCollapsingHeaderState()
                BlockerCollapsingHeaderLayout(
                    state = headerState,
                    modifier = Modifier.size(width = 320.dp, height = 112.dp),
                    pinnedTopBar = {
                        BlockerCollapsingTopBarPinnedRow(
                            title = "Blocker",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                    collapsibleHero = {
                        BlockerCollapsingHeaderHero(
                            title = "Blocker",
                            subtitle = "com.merxury.blocker",
                            summary = "2.0.0",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                    stickyHeader = {
                        Box(modifier = Modifier.fillMaxWidth().height(48.dp)) {
                            Text("Tabs")
                        }
                    },
                ) {
                    Box(modifier = Modifier.fillMaxSize())
                }
            }
        }

        composeTestRule.onNodeWithText("Blocker").assertIsDisplayed()
    }

    @Test
    fun givenShortWindowWithHugeFont_whenHeroIsExpanded_thenLaunchIconIsDisplayedAndClickable() {
        var launches = 0
        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 2f),
            ) {
                BlockerTheme {
                    val headerState = rememberCollapsingHeaderState()
                    BlockerCollapsingHeaderLayout(
                        state = headerState,
                        modifier = Modifier.size(width = 320.dp, height = 150.dp),
                        pinnedTopBar = {
                            BlockerCollapsingTopBarPinnedRow(
                                title = "Blocker",
                                collapsedFraction = { headerState.collapsedFraction },
                            )
                        },
                        collapsibleHero = {
                            BlockerCollapsingHeaderHero(
                                title = "Very Long App Name Wrapping Across Two Lines",
                                subtitle = "com.merxury.blocker.very.long.package",
                                summary = "2.0.0 (200)",
                                collapsedFraction = { headerState.collapsedFraction },
                                onIconClick = { launches++ },
                            )
                        },
                        stickyHeader = {
                            Box(modifier = Modifier.fillMaxWidth().height(48.dp)) {
                                Text("Tabs")
                            }
                        },
                    ) {
                        Box(modifier = Modifier.fillMaxSize())
                    }
                }
            }
        }

        composeTestRule.onNodeWithText("Blocker").assertIsDisplayed()
        composeTestRule.onNodeWithTag(COLLAPSING_TOP_APP_BAR_ICON_TAG)
            .assertIsDisplayed()
            .performClick()
        assertThat(launches).isEqualTo(1)
    }

    @Test
    fun givenActivePullToRefreshGesture_whenReversingWithLargerUpwardMove_thenCollapsesHeaderBeforeScrollingList() {
        lateinit var headerState: CollapsingHeaderState
        lateinit var listState: LazyListState
        composeTestRule.setContent {
            BlockerTheme {
                headerState = rememberCollapsingHeaderState()
                listState = rememberLazyListState()
                BlockerCollapsingHeaderLayout(
                    state = headerState,
                    pinnedTopBar = {
                        BlockerCollapsingTopBarPinnedRow(
                            title = "Blocker",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                    collapsibleHero = {
                        BlockerCollapsingHeaderHero(
                            title = "Blocker",
                            subtitle = "com.merxury.blocker",
                            summary = "2.0.0",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                ) {
                    BlockerPullToRefreshBox(
                        isRefreshing = false,
                        onRefresh = {},
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("list"),
                        ) {
                            items((0 until 60).toList()) { index ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(56.dp),
                                ) {
                                    Text("Row $index")
                                }
                            }
                        }
                    }
                }
            }
        }

        composeTestRule.waitForIdle()
        assertThat(headerState.isExpanded).isTrue()

        // Pull down slightly to engage pull-to-refresh, then reverse upward by more than the pull
        // distance (but less than pull + full hero height) and assert BEFORE releasing so fling
        // cannot mask list scrolling ahead of header collapse.
        composeTestRule.onNodeWithTag("list").performTouchInput {
            down(Offset(centerX, centerY))
            moveBy(Offset(0f, 60f))
            moveBy(Offset(0f, -120f))
        }
        composeTestRule.waitForIdle()

        assertThat(headerState.collapsedFraction).isGreaterThan(0.2f)
        assertThat(headerState.isCollapsed).isFalse()
        assertThat(listState.firstVisibleItemIndex).isEqualTo(0)
        assertThat(listState.firstVisibleItemScrollOffset).isEqualTo(0)

        composeTestRule.onNodeWithTag("list").performTouchInput { up() }
        composeTestRule.waitForIdle()
    }

    @Test
    fun givenPaddedHeroTooShortForTitleLine_whenRendered_thenRevealsPinnedTitle() {
        lateinit var headerState: CollapsingHeaderState
        composeTestRule.setContent {
            BlockerTheme {
                headerState = rememberCollapsingHeaderState()
                BlockerCollapsingHeaderLayout(
                    state = headerState,
                    modifier = Modifier.size(width = 320.dp, height = 188.dp),
                    pinnedTopBar = {
                        BlockerCollapsingTopBarPinnedRow(
                            title = "Blocker",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                    collapsibleHero = {
                        BlockerCollapsingHeaderHero(
                            title = "Blocker",
                            subtitle = "com.merxury.blocker",
                            summary = "2.0.0",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                    stickyHeader = {
                        Box(modifier = Modifier.fillMaxWidth().height(48.dp)) {
                            Text("Tabs")
                        }
                    },
                ) {
                    Box(modifier = Modifier.fillMaxSize())
                }
            }
        }

        composeTestRule.waitForIdle()
        assertThat(headerState.pinnedTitleFraction).isEqualTo(1f)
        composeTestRule.onNodeWithText("Blocker").assertIsDisplayed()
    }

    @Test
    fun givenPartiallyCollapsedHeader_whenSwipingPagerHorizontally_thenDoesNotSnapHeader() {
        lateinit var headerState: CollapsingHeaderState
        composeTestRule.setContent {
            BlockerTheme {
                headerState = rememberCollapsingHeaderState(initialCollapsedFraction = 0.4f)
                BlockerCollapsingHeaderLayout(
                    state = headerState,
                    pinnedTopBar = {
                        BlockerCollapsingTopBarPinnedRow(
                            title = "Blocker",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                    collapsibleHero = {
                        BlockerCollapsingHeaderHero(
                            title = "Blocker",
                            subtitle = "com.merxury.blocker",
                            summary = "2.0.0",
                            collapsedFraction = { headerState.collapsedFraction },
                        )
                    },
                ) {
                    val pagerState = rememberPagerState(initialPage = 0) { 2 }
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("pager"),
                    ) { page ->
                        Box(modifier = Modifier.fillMaxSize()) {
                            Text("Page $page")
                        }
                    }
                }
            }
        }

        composeTestRule.waitForIdle()
        assertThat(headerState.collapsedFraction).isWithin(0.02f).of(0.4f)

        composeTestRule.onNodeWithTag("pager").performTouchInput { swipeLeft() }
        composeTestRule.waitForIdle()

        assertThat(headerState.collapsedFraction).isWithin(0.02f).of(0.4f)
    }
}
