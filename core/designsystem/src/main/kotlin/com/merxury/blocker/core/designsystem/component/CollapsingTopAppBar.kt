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

package com.merxury.blocker.core.designsystem.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.error
import coil3.request.placeholder
import com.merxury.blocker.core.designsystem.R
import com.merxury.blocker.core.designsystem.icon.BlockerActionIcon
import com.merxury.blocker.core.designsystem.icon.BlockerIcons
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import kotlin.math.roundToInt

private val ContentHorizontalPadding = 16.dp
private val AppIconSize = 80.dp
private val CollapsedTitleGlideDistance = 8.dp
private const val ICON_MIN_SCALE = 0.88f
internal val HeroPreferredTopPadding = 4.dp
internal val HeroPreferredBottomPadding = 16.dp
internal val HeroMinPaddedContentHeight = 24.dp

internal fun heroVerticalPadding(
    maxHeightPx: Int,
    preferredTopPx: Int,
    preferredBottomPx: Int,
    minContentPx: Int,
): Pair<Int, Int> {
    val verticalPadBudget = (maxHeightPx - minContentPx).coerceAtLeast(0)
    val topPadPx = minOf(preferredTopPx, verticalPadBudget / 5)
    val bottomPadPx = minOf(preferredBottomPx, verticalPadBudget - topPadPx)
    return topPadPx to bottomPadPx
}

val MinToolbarHeight = 64.dp

/** The test tag of the app icon in [BlockerCollapsingTopAppBar] and [BlockerCollapsingHeaderHero]. */
const val COLLAPSING_TOP_APP_BAR_ICON_TAG = "collapsingTopAppBar:icon"

/**
 * Pinned top row of a collapsing header.
 *
 * When [titleContent] is supplied (for example, an active search field), it takes the full
 * remaining width between the navigation button and [actions] so it never collides with the
 * collapsed title. Otherwise, [title] fades and glides in during the draw phase as
 * [collapsedFraction] approaches `1f`.
 */
@Composable
fun BlockerCollapsingTopBarPinnedRow(
    title: String,
    modifier: Modifier = Modifier,
    collapsedFraction: () -> Float = { 1f },
    showBackButton: Boolean = true,
    onNavigationClick: () -> Unit = {},
    titleContent: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val headerState = LocalCollapsingHeaderState.current
    val effectiveFraction: () -> Float = remember(headerState, collapsedFraction) {
        {
            val provided = collapsedFraction()
            val override = headerState?.pinnedTitleFraction ?: 0f
            maxOf(provided, override)
        }
    }
    val exposeCollapsedTitleSemantics by remember(effectiveFraction) {
        derivedStateOf { effectiveFraction() >= 0.45f }
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .heightIn(min = MinToolbarHeight)
            .padding(
                start = if (showBackButton) 4.dp else ContentHorizontalPadding,
                end = 4.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showBackButton) {
            IconButton(onClick = onNavigationClick) {
                Icon(
                    imageVector = BlockerIcons.Back,
                    contentDescription = stringResource(id = R.string.core_designsystem_back),
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(modifier = Modifier.width(4.dp))
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .padding(end = 4.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (titleContent != null) {
                titleContent()
            } else {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer {
                            val titleAlpha = collapsedTitleAlpha(effectiveFraction())
                            alpha = titleAlpha
                            translationY = (1f - titleAlpha) * CollapsedTitleGlideDistance.toPx()
                        }
                        .then(
                            if (title.isBlank() || !exposeCollapsedTitleSemantics) {
                                Modifier.clearAndSetSemantics {}
                            } else {
                                Modifier
                            },
                        ),
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            content = actions,
        )
    }
}

/**
 * Self-sizing hero header displaying [title], optional [subtitle] and [summary], and a trailing
 * 80dp icon. Adapts naturally to multi-line text and accessibility font scaling.
 */
@Composable
fun BlockerCollapsingHeaderHero(
    title: String,
    subtitle: String,
    summary: String,
    modifier: Modifier = Modifier,
    iconModifier: Modifier = Modifier,
    collapsedFraction: () -> Float = { 0f },
    iconSource: Any? = null,
    onIconClick: (() -> Unit)? = null,
    iconContent: (@Composable () -> Unit)? = null,
) {
    val headerState = LocalCollapsingHeaderState.current
    val exposeHeroTitleSemantics by remember(headerState, collapsedFraction) {
        derivedStateOf {
            collapsedFraction() < 0.45f && (headerState == null || headerState.pinnedTitleFraction < 1f)
        }
    }
    val heroVisible by remember(collapsedFraction) {
        derivedStateOf { heroContentAlpha(collapsedFraction()) > 0.05f }
    }
    val hideClippedHeroText by remember(headerState) {
        derivedStateOf { headerState != null && headerState.pinnedTitleFraction >= 1f && headerState.collapsedFraction < 1f }
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val horizontalPadPx = ContentHorizontalPadding.roundToPx()
                val preferredTopPx = HeroPreferredTopPadding.roundToPx()
                val preferredBottomPx = HeroPreferredBottomPadding.roundToPx()
                val (topPadPx, bottomPadPx) = if (constraints.hasBoundedHeight) {
                    heroVerticalPadding(
                        maxHeightPx = constraints.maxHeight,
                        preferredTopPx = preferredTopPx,
                        preferredBottomPx = preferredBottomPx,
                        minContentPx = HeroMinPaddedContentHeight.roundToPx(),
                    )
                } else {
                    preferredTopPx to preferredBottomPx
                }
                val childMaxWidth = (constraints.maxWidth - horizontalPadPx * 2).coerceAtLeast(0)
                val childMaxHeight = if (constraints.hasBoundedHeight) {
                    (constraints.maxHeight - topPadPx - bottomPadPx).coerceAtLeast(0)
                } else {
                    Constraints.Infinity
                }
                val placeable = measurable.measure(
                    constraints.copy(
                        minWidth = 0,
                        maxWidth = childMaxWidth,
                        minHeight = 0,
                        maxHeight = childMaxHeight,
                    ),
                )
                val totalHeight = (placeable.height + topPadPx + bottomPadPx).let { measured ->
                    if (constraints.hasBoundedHeight) minOf(measured, constraints.maxHeight) else measured
                }
                layout(constraints.maxWidth, totalHeight) {
                    placeable.placeRelative(horizontalPadPx, topPadPx)
                }
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = ContentHorizontalPadding),
        ) {
            if (!hideClippedHeroText && title.isNotBlank()) {
                Text(
                    text = title,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = if (!exposeHeroTitleSemantics) {
                        Modifier.clearAndSetSemantics {}
                    } else {
                        Modifier
                    },
                )
            }
            if (!hideClippedHeroText && subtitle.isNotBlank()) {
                if (title.isNotBlank()) Spacer(modifier = Modifier.height(4.dp))
                BlockerBodySmallText(
                    text = subtitle,
                    maxLines = 2,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = if (!heroVisible) {
                        Modifier.clearAndSetSemantics {}
                    } else {
                        Modifier
                    },
                )
            }
            if (!hideClippedHeroText && summary.isNotBlank()) {
                if (title.isNotBlank() || subtitle.isNotBlank()) Spacer(modifier = Modifier.height(2.dp))
                BlockerBodySmallText(
                    text = summary,
                    maxLines = 2,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = if (!heroVisible) {
                        Modifier.clearAndSetSemantics {}
                    } else {
                        Modifier
                    },
                )
            }
        }
        if (iconContent != null) {
            iconContent()
        } else {
            CollapsingToolbarIcon(
                iconSource = iconSource,
                title = title,
                collapsedFraction = collapsedFraction,
                isInteractive = heroVisible,
                onClick = onIconClick,
                modifier = iconModifier,
            )
        }
    }
}

/**
 * Standalone collapsing top app bar composing [BlockerCollapsingTopBarPinnedRow] and
 * [BlockerCollapsingHeaderHero] for previews and screens that manage [collapsedFraction] directly.
 */
@Composable
fun BlockerCollapsingTopAppBar(
    title: String,
    subtitle: String,
    summary: String,
    modifier: Modifier = Modifier,
    iconModifier: Modifier = Modifier,
    collapsedFraction: () -> Float = { 0f },
    showBackButton: Boolean = true,
    onNavigationClick: () -> Unit = {},
    titleContent: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    iconSource: Any? = null,
    onIconClick: (() -> Unit)? = null,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            BlockerCollapsingTopBarPinnedRow(
                title = title,
                collapsedFraction = collapsedFraction,
                showBackButton = showBackButton,
                onNavigationClick = onNavigationClick,
                titleContent = titleContent,
                actions = actions,
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clipToBounds()
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(
                            constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity),
                        )
                        val fraction = collapsedFraction().coerceIn(0f, 1f)
                        val visibleHeight = (placeable.height * (1f - fraction))
                            .roundToInt()
                            .coerceIn(0, placeable.height)
                        layout(placeable.width, visibleHeight) {
                            if (visibleHeight > 0) {
                                val offset = -placeable.height * fraction
                                val parallaxY = (offset * HERO_PARALLAX_FACTOR).roundToInt()
                                placeable.placeRelativeWithLayer(0, parallaxY) {
                                    alpha = heroContentAlpha(fraction)
                                }
                            }
                        }
                    },
            ) {
                BlockerCollapsingHeaderHero(
                    title = title,
                    subtitle = subtitle,
                    summary = summary,
                    collapsedFraction = collapsedFraction,
                    iconModifier = iconModifier,
                    iconSource = iconSource,
                    onIconClick = onIconClick,
                )
            }
        }
    }
}

@Composable
private fun CollapsingToolbarIcon(
    iconSource: Any?,
    title: String,
    collapsedFraction: () -> Float,
    isInteractive: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val iconClick = onClick?.takeIf { isInteractive }
    val iconDescription = if (iconClick != null) {
        title.takeIf { it.isNotBlank() } ?: stringResource(R.string.core_designsystem_app_icon)
    } else {
        null
    }
    val context = LocalContext.current
    val imageRequest = remember(context, iconSource) {
        ImageRequest.Builder(context)
            .data(iconSource)
            .error(BlockerIcons.Android)
            .placeholder(BlockerIcons.Android)
            .build()
    }
    Box(
        modifier = modifier.wrapContentSize(),
        contentAlignment = Alignment.CenterEnd,
    ) {
        AsyncImage(
            modifier = Modifier
                .size(AppIconSize)
                .testTag(COLLAPSING_TOP_APP_BAR_ICON_TAG)
                .then(
                    if (iconClick != null) {
                        Modifier.clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = ripple(bounded = false),
                            onClick = iconClick,
                        )
                    } else {
                        Modifier
                    },
                )
                .graphicsLayer {
                    val scale = lerp(1f, ICON_MIN_SCALE, collapsedFraction().coerceIn(0f, 1f))
                    scaleX = scale
                    scaleY = scale
                },
            model = imageRequest,
            contentDescription = iconDescription,
        )
    }
}

@Preview
@Composable
private fun CollapsingToolbarCollapsedPreview() {
    BlockerTheme {
        BlockerCollapsingTopAppBar(
            collapsedFraction = { 1f },
            title = "Title name",
            actions = {
                IconButton(onClick = {}) {
                    BlockerActionIcon(
                        imageVector = BlockerIcons.Search,
                        contentDescription = stringResource(id = R.string.core_designsystem_search_icon),
                    )
                }
                BlockerAppTopBarMenu(
                    menuIcon = BlockerIcons.MoreVert,
                    menuIconDesc = R.string.core_designsystem_more_icon,
                    menuList = listOf(),
                )
            },
            subtitle = "packageName",
            summary = "versionCode",
            iconSource = R.drawable.core_designsystem_ic_android,
        )
    }
}

@Preview
@Composable
private fun CollapsingToolbarHalfwayPreview() {
    BlockerTheme {
        BlockerCollapsingTopAppBar(
            collapsedFraction = { 0.5f },
            title = "Title with long name 0123456789",
            showBackButton = false,
            actions = {
                IconButton(onClick = {}) {
                    BlockerActionIcon(
                        imageVector = BlockerIcons.Search,
                        contentDescription = stringResource(id = R.string.core_designsystem_search_icon),
                    )
                }
                BlockerAppTopBarMenu(
                    menuIcon = BlockerIcons.MoreVert,
                    menuIconDesc = R.string.core_designsystem_more_icon,
                    menuList = listOf(),
                )
            },
            subtitle = "packageName",
            summary = "versionCode",
            iconSource = R.drawable.core_designsystem_ic_android,
        )
    }
}

@PreviewThemes
@Composable
private fun CollapsingToolbarExpandedPreview() {
    BlockerTheme {
        BlockerCollapsingTopAppBar(
            collapsedFraction = { 0f },
            title = "Title with long name 0123456789",
            titleContent = {
                BlockerSearchTextField(
                    searchQuery = "blocker",
                    onSearchQueryChange = {},
                    onSearchTrigger = {},
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            actions = {
                BlockerAppTopBarMenu(
                    menuIcon = BlockerIcons.MoreVert,
                    menuIconDesc = R.string.core_designsystem_more_icon,
                    menuList = listOf(),
                )
            },
            subtitle = "packageName with long long long name 0123456789",
            summary = "versionCode with long long long name 0123456789",
            iconSource = R.drawable.core_designsystem_ic_android,
        )
    }
}
