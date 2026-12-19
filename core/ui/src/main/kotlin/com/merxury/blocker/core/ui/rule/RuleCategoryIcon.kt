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

package com.merxury.blocker.core.ui.rule

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest.Builder
import coil3.request.crossfade
import coil3.request.error
import coil3.request.placeholder
import com.merxury.blocker.core.designsystem.icon.BlockerIcons
import com.merxury.blocker.core.ui.R.string

/** Canonical SDK category order used for filter chips and display. */
val SDK_CATEGORY_ORDER: List<String> = listOf(
    "advertising",
    "analytics",
    "push",
    "crash",
    "location",
    "privacy",
)

@StringRes
fun sdkCategoryLabelRes(category: String?): Int? = when (category) {
    "advertising" -> string.core_ui_sdk_category_advertising
    "analytics" -> string.core_ui_sdk_category_analytics
    "push" -> string.core_ui_sdk_category_push
    "crash" -> string.core_ui_sdk_category_crash
    "location" -> string.core_ui_sdk_category_location
    "privacy" -> string.core_ui_sdk_category_privacy
    else -> null
}

@StringRes
fun sdkCapabilityLabelRes(capability: String): Int? = when (capability) {
    "ad-serving" -> string.core_ui_sdk_capability_ad_serving
    "ad-mediation" -> string.core_ui_sdk_capability_ad_mediation
    "ad-measurement" -> string.core_ui_sdk_capability_ad_measurement
    "behavior-analytics" -> string.core_ui_sdk_capability_behavior_analytics
    "attribution" -> string.core_ui_sdk_capability_attribution
    "session-replay" -> string.core_ui_sdk_capability_session_replay
    "device-fingerprinting" -> string.core_ui_sdk_capability_device_fingerprinting
    "audience-profiling" -> string.core_ui_sdk_capability_audience_profiling
    "push-messaging" -> string.core_ui_sdk_capability_push_messaging
    "crash-reporting" -> string.core_ui_sdk_capability_crash_reporting
    "geofencing-proximity" -> string.core_ui_sdk_capability_geofencing_proximity
    else -> null
}

/**
 * Formats the secondary line for a rule row: prefers [company] when present, otherwise falls back
 * to the localized SDK [category] and up to two verified [capabilities].
 */
@Composable
fun sdkRuleSubtitle(
    company: String?,
    category: String?,
    capabilities: List<String>,
): String? {
    val cleanCompany = company?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanCompany != null) return cleanCompany
    val categoryLabel = sdkCategoryLabelRes(category)?.let { stringResource(it) }
    val capabilityLabels = capabilities
        .mapNotNull { sdkCapabilityLabelRes(it)?.let { res -> stringResource(res) } }
        .distinct()
        .filterNot { it.equals(categoryLabel, ignoreCase = true) }
        .take(2)
    return when {
        categoryLabel != null && capabilityLabels.isNotEmpty() ->
            "$categoryLabel · ${capabilityLabels.joinToString(", ")}"

        categoryLabel != null -> categoryLabel

        capabilityLabels.isNotEmpty() -> capabilityLabels.joinToString(", ")

        else -> null
    }
}

/**
 * Renders a brand icon when [icon] is provided, a Material 3 semantic category badge when [icon] is
 * null and [category] is recognized, or the fallback Android icon otherwise.
 */
@Composable
fun SdkOrRuleIcon(
    icon: Any?,
    category: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
) {
    val badge = if (icon == null) categoryBadgeFor(category) else null
    if (badge != null) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = modifier
                .size(size)
                .background(
                    color = badge.containerColor,
                    shape = RoundedCornerShape(14.dp),
                ),
        ) {
            Icon(
                imageVector = badge.icon,
                contentDescription = contentDescription,
                tint = badge.contentColor,
                modifier = Modifier.size(size * 0.54f),
            )
        }
    } else {
        AsyncImage(
            modifier = modifier.size(size),
            model = Builder(LocalContext.current)
                .data(icon)
                .error(BlockerIcons.Android)
                .placeholder(BlockerIcons.Android)
                .crossfade(!LocalInspectionMode.current)
                .build(),
            contentDescription = contentDescription,
        )
    }
}

private data class CategoryBadge(
    val icon: ImageVector,
    val containerColor: Color,
    val contentColor: Color,
)

@Composable
private fun categoryBadgeFor(category: String?): CategoryBadge? = when (category) {
    "advertising" -> CategoryBadge(
        icon = BlockerIcons.Campaign,
        containerColor = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    )

    "analytics" -> CategoryBadge(
        icon = BlockerIcons.Analytics,
        containerColor = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    )

    "push" -> CategoryBadge(
        icon = BlockerIcons.Notifications,
        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
    )

    "crash" -> CategoryBadge(
        icon = BlockerIcons.BugReport,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    "location" -> CategoryBadge(
        icon = BlockerIcons.LocationOn,
        containerColor = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
    )

    "privacy" -> CategoryBadge(
        icon = BlockerIcons.Shield,
        containerColor = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    else -> null
}
