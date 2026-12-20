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

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.merxury.blocker.core.designsystem.component.BlockerBodyMediumText
import com.merxury.blocker.core.designsystem.component.expandable
import com.merxury.blocker.core.designsystem.icon.BlockerIcons
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.legacyGeneralRuleId
import com.merxury.blocker.core.ui.rule.sdkCapabilityLabelRes
import com.merxury.blocker.core.ui.rule.sdkCategoryLabelRes
import dev.jeziellago.compose.markdowntext.MarkdownText
import timber.log.Timber
import java.net.URI
import com.merxury.blocker.core.ui.R.string as uiString
import com.merxury.blocker.feature.ruledetail.api.R.string as ruledetailString

@Composable
fun RuleDescription(
    rule: GeneralRule,
    modifier: Modifier = Modifier,
) {
    val website = rule.website?.trim()?.takeIf { it.isNotEmpty() }
    val metadataRows = buildRuleMetadataRows(rule)
    val hasTechnicalInfo = rule.searchKeyword.isNotEmpty() || rule.contributors.isNotEmpty()
    val hasStructuredInfo = website != null || metadataRows.isNotEmpty() || hasTechnicalInfo

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
            .testTag("ruleDetail:description"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (!rule.description.isNullOrBlank() || !hasStructuredInfo) {
            MarkdownText(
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
        if (website != null) {
            RuleWebsiteCard(website = website)
        }
        if (metadataRows.isNotEmpty()) {
            RuleMetadataGroup(rows = metadataRows)
        }
        if (hasTechnicalInfo) {
            RuleTechnicalInfoSection(
                keywords = rule.searchKeyword,
                contributors = rule.contributors,
            )
        }
        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.safeDrawing))
    }
}

@Composable
private fun buildRuleMetadataRows(rule: GeneralRule): List<Pair<String, String>> {
    val heroShowsCompany = !rule.company.isNullOrBlank()
    val categoryLabel = sdkCategoryLabelRes(rule.category)?.let { stringResource(it) }
    val capabilityLabels = rule.capabilities
        .mapNotNull { sdkCapabilityLabelRes(it)?.let { res -> stringResource(res) } }
        .distinct()
    val heroCapabilityCount = if (heroShowsCompany) {
        0
    } else {
        capabilityLabels.filterNot { it.equals(categoryLabel, ignoreCase = true) }.take(2).size
    }
    return buildList {
        if (heroShowsCompany && categoryLabel != null) {
            add(stringResource(ruledetailString.feature_ruledetail_api_category) to categoryLabel)
        }
        if (capabilityLabels.isNotEmpty() && (heroShowsCompany || capabilityLabels.size > heroCapabilityCount)) {
            add(stringResource(ruledetailString.feature_ruledetail_api_capabilities) to capabilityLabels.joinToString(", "))
        }
        if (rule.hasInitControl) {
            add(
                stringResource(ruledetailString.feature_ruledetail_api_init_control) to
                    stringResource(ruledetailString.feature_ruledetail_api_init_control_supported),
            )
        }
        rule.safeToBlock?.let { safe ->
            add(
                stringResource(ruledetailString.feature_ruledetail_api_safe_to_block) to stringResource(
                    if (safe) ruledetailString.feature_ruledetail_api_yes else ruledetailString.feature_ruledetail_api_no,
                ),
            )
        }
        rule.sideEffect?.trim()?.takeIf { it.isNotEmpty() }?.let { effect ->
            add(stringResource(ruledetailString.feature_ruledetail_api_side_effect) to effect)
        }
    }
}

internal fun isSafeHttpUrl(url: String): Boolean = runCatching {
    val uri = URI(url)
    val scheme = uri.scheme?.lowercase()
    (scheme == "https" || scheme == "http") &&
        !uri.host.isNullOrBlank() &&
        uri.rawUserInfo.isNullOrEmpty()
}.getOrDefault(false)

@Composable
private fun RuleWebsiteCard(
    website: String,
    modifier: Modifier = Modifier,
) {
    val uriHandler = LocalUriHandler.current
    val isWebUrl = isSafeHttpUrl(website)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .then(
                if (isWebUrl) {
                    Modifier.clickable {
                        runCatching { uriHandler.openUri(website) }
                            .onFailure { Timber.w(it, "Cannot open rule website %s", website) }
                    }
                } else {
                    Modifier
                },
            )
            .testTag("ruleDetail:websiteCard"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Icon(
                imageVector = BlockerIcons.Language,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(id = ruledetailString.feature_ruledetail_api_website),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(2.dp))
                BlockerBodyMediumText(
                    text = website,
                    color = if (isWebUrl) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                )
            }
            if (isWebUrl) {
                Spacer(modifier = Modifier.width(8.dp))
                Icon(
                    imageVector = BlockerIcons.OpenInNew,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun RuleMetadataGroup(
    rows: List<Pair<String, String>>,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("ruleDetail:metadataCard"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            rows.forEachIndexed { index, (label, value) ->
                if (index > 0) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    BlockerBodyMediumText(
                        text = value,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

@Composable
private fun RuleTechnicalInfoSection(
    keywords: List<String>,
    contributors: List<String>,
    modifier: Modifier = Modifier,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val toggle = { expanded = !expanded }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.large)
                    .testTag("ruleDetail:technicalInfoToggle")
                    .expandable(expanded = expanded, onToggle = toggle)
                    .clickable(onClick = toggle)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
            ) {
                Text(
                    text = stringResource(id = ruledetailString.feature_ruledetail_api_technical_info),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (expanded) BlockerIcons.ExpandLess else BlockerIcons.ExpandMore,
                    contentDescription = stringResource(
                        id = if (expanded) uiString.core_ui_collapse_list else uiString.core_ui_expand_list,
                    ),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
                RuleTechnicalInfoBody(keywords = keywords, contributors = contributors)
            }
        }
    }
}

@Composable
private fun RuleTechnicalInfoBody(
    keywords: List<String>,
    contributors: List<String>,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (keywords.isNotEmpty()) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(id = ruledetailString.feature_ruledetail_api_keywords),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(4.dp))
                SelectionContainer {
                    BlockerBodyMediumText(
                        text = keywords.joinToString("\n"),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
        if (contributors.isNotEmpty()) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(id = ruledetailString.feature_ruledetail_api_contributors),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(4.dp))
                BlockerBodyMediumText(
                    text = contributors.joinToString(", "),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
@Preview
private fun RuleDescriptionPreview() {
    val item = GeneralRule(
        id = legacyGeneralRuleId(2),
        legacyRuleId = 2,
        name = "Android WorkManager",
        iconUrl = null,
        company = "Google",
        website = "https://developer.android.com/topic/libraries/architecture/workmanager",
        description = "WorkManager is the recommended solution for persistent work. " +
            "Work is persistent when it remains scheduled through app restarts and " +
            "system reboots.",
        sideEffect = "Background works won't be able to execute",
        safeToBlock = false,
        hasInitControl = true,
        contributors = listOf("Google"),
        searchKeyword = listOf("androidx.work.", "androidx.work.impl"),
    )
    BlockerTheme {
        Surface {
            RuleDescription(rule = item)
        }
    }
}
