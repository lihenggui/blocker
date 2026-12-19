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

package com.merxury.blocker.feature.ruledetail.impl.component

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.merxury.blocker.core.designsystem.component.BlockerBodyLargeText
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.legacyGeneralRuleId
import com.merxury.blocker.core.ui.rule.sdkCapabilityLabelRes
import com.merxury.blocker.core.ui.rule.sdkCategoryLabelRes
import dev.jeziellago.compose.markdowntext.MarkdownText
import com.merxury.blocker.feature.ruledetail.api.R.string as ruledetailString

@Composable
fun RuleDescription(
    rule: GeneralRule,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
            .testTag("ruleDetail:description"),
    ) {
        val categoryLabel = sdkCategoryLabelRes(rule.category)?.let { stringResource(it) }
        val capabilityLabels = rule.capabilities
            .mapNotNull { sdkCapabilityLabelRes(it)?.let { res -> stringResource(res) } }
            .distinct()
        if (!rule.description.isNullOrBlank() || (categoryLabel == null && capabilityLabels.isEmpty())) {
            MarkdownText(
                modifier = Modifier.padding(vertical = 6.dp),
                markdown = if (rule.description.isNullOrBlank()) {
                    stringResource(id = ruledetailString.feature_ruledetail_api_no_description)
                } else {
                    rule.description.orEmpty()
                },
                style = MaterialTheme.typography.bodyLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                linkColor = MaterialTheme.colorScheme.tertiary,
                isTextSelectable = true,
            )
        }
        if (categoryLabel != null) {
            InfoItemHeading(
                heading = stringResource(id = ruledetailString.feature_ruledetail_api_category),
                description = listOf(categoryLabel),
            )
        }
        if (capabilityLabels.isNotEmpty()) {
            InfoItemHeading(
                heading = stringResource(id = ruledetailString.feature_ruledetail_api_capabilities),
                description = listOf(capabilityLabels.joinToString(", ")),
            )
        }
        if (rule.hasInitControl) {
            InfoItemHeading(
                heading = stringResource(id = ruledetailString.feature_ruledetail_api_init_control),
                description = listOf(stringResource(id = ruledetailString.feature_ruledetail_api_init_control_supported)),
            )
        }
        if (rule.declaredComponentCount > 0) {
            InfoItemHeading(
                heading = stringResource(id = ruledetailString.feature_ruledetail_api_declared_components),
                description = listOf(rule.declaredComponentCount.toString()),
            )
        }
        if (!rule.website.isNullOrBlank()) {
            InfoItemHeading(
                heading = stringResource(id = ruledetailString.feature_ruledetail_api_website),
                description = listOf(rule.website),
            )
        }
        if (rule.safeToBlock != null || rule.legacyRuleId != null) {
            InfoItemHeading(
                heading = stringResource(id = ruledetailString.feature_ruledetail_api_safe_to_block),
                description = listOf(
                    when (rule.safeToBlock) {
                        null -> stringResource(id = ruledetailString.feature_ruledetail_api_unknown)
                        true -> stringResource(id = ruledetailString.feature_ruledetail_api_yes)
                        false -> stringResource(id = ruledetailString.feature_ruledetail_api_no)
                    },
                ),
            )
        }
        if (!rule.sideEffect.isNullOrBlank() || rule.legacyRuleId != null) {
            InfoItemHeading(
                heading = stringResource(id = ruledetailString.feature_ruledetail_api_side_effect),
                description = listOf(
                    rule.sideEffect ?: stringResource(id = ruledetailString.feature_ruledetail_api_unknown),
                ),
            )
        }
        if (rule.searchKeyword.isNotEmpty()) {
            InfoItemHeading(
                heading = stringResource(id = ruledetailString.feature_ruledetail_api_keywords),
                description = rule.searchKeyword,
            )
        }
        if (rule.contributors.isNotEmpty()) {
            InfoItemHeading(
                heading = stringResource(id = ruledetailString.feature_ruledetail_api_contributors),
                description = rule.contributors,
            )
        }
    }
}

@Composable
fun InfoItemHeading(
    description: List<String?>,
    modifier: Modifier = Modifier,
    heading: String? = null,
) {
    Column(modifier = modifier.padding(vertical = 6.dp)) {
        if (heading != null) {
            Text(
                text = heading,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(vertical = 16.dp),
            )
        }
        description.forEach { string ->
            BlockerBodyLargeText(
                text = if (string.isNullOrEmpty()) {
                    stringResource(id = ruledetailString.feature_ruledetail_api_no_description)
                } else {
                    string
                },
            )
        }
    }
}

@Composable
@Preview
private fun RuleDescriptionPreview() {
    val item = GeneralRule(
        id = legacyGeneralRuleId(2),
        legacyRuleId = 2,
        name = "Android WorkerManager",
        iconUrl = null,
        company = "Google",
        description = "WorkManager is the recommended solution for persistent work. " +
            "Work is persistent when it remains scheduled through app restarts and " +
            "system reboots. Because most background processing is best accomplished " +
            "through persistent work, WorkManager is the primary recommended API for " +
            "background processing.",
        sideEffect = "Background works won't be able to execute",
        safeToBlock = false,
        contributors = listOf("Google"),
        searchKeyword = listOf("androidx.work.", "androidx.work.impl"),
    )
    BlockerTheme {
        Surface {
            RuleDescription(rule = item)
        }
    }
}
