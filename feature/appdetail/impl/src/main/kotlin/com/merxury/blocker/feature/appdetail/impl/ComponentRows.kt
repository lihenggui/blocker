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

package com.merxury.blocker.feature.appdetail.impl

import com.merxury.blocker.core.data.device.SdkCodeResult
import com.merxury.blocker.core.data.device.SelectedUserRepository
import com.merxury.blocker.core.data.sdkhook.evaluateSdkHookEligibility
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.legacyGeneralRuleId
import com.merxury.blocker.core.model.data.normalizeGeneralRuleId
import com.merxury.blocker.core.model.preference.ComponentShowPriority
import com.merxury.blocker.core.model.preference.ComponentSorting
import com.merxury.blocker.core.model.preference.SortingOrder
import com.merxury.blocker.core.model.preference.UserPreferenceData
import com.merxury.blocker.core.model.sdk.SdkHookEligibility
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.ui.TabState
import com.merxury.blocker.core.ui.component.ComponentRow
import com.merxury.blocker.feature.appdetail.api.navigation.AppDetailTabs
import java.io.File

/** The app a detail screen shows: [packageName] for [userId], or for the user Blocker runs in when null. */
internal fun SelectedUserRepository.appKeyOf(packageName: String, userId: Int?): AppKey = AppKey(packageName, userId?.let(::UserId) ?: ownUser)

/** [rows] by type, each sorted as the user chose, running services first. */
internal fun appComponents(rows: List<ComponentRow>, preferences: UserPreferenceData): AppComponents {
    fun of(type: ComponentType) = rows.filter { it.type == type }.sortedFor(preferences)
    return AppComponents(
        receivers = of(ComponentType.RECEIVER),
        services = of(ComponentType.SERVICE).sortedByDescending { it.isRunning },
        activities = of(ComponentType.ACTIVITY),
        providers = of(ComponentType.PROVIDER),
    )
}

// Stable sorts, so each keeps the order of the one before within its groups.
private fun List<ComponentRow>.sortedFor(preferences: UserPreferenceData): List<ComponentRow> {
    val byName: Comparator<ComponentRow> = when (preferences.componentSorting) {
        ComponentSorting.COMPONENT_NAME -> compareBy { it.id.simpleName.lowercase() }
        ComponentSorting.PACKAGE_NAME -> compareBy { it.id.className.lowercase() }
    }
    val ordered = sortedWith(if (preferences.componentSortingOrder == SortingOrder.ASCENDING) byName else byName.reversed())
    return when (preferences.componentShowPriority) {
        ComponentShowPriority.NONE -> ordered
        ComponentShowPriority.DISABLED_COMPONENTS_FIRST -> ordered.sortedBy { it.enabled }
        ComponentShowPriority.ENABLED_COMPONENTS_FIRST -> ordered.sortedByDescending { it.enabled }
    }
}

/** The keywords of a search: comma separated, trimmed, empty ones left out. */
internal fun keywordsOf(keyword: String): List<String> = keyword.split(",").map { it.trim() }.filter { it.isNotEmpty() }

/** The rows whose class name contains any of [keywords], ignoring case; all of them without keywords. */
internal fun AppComponents.matching(keywords: List<String>): AppComponents {
    if (keywords.isEmpty()) return this
    fun List<ComponentRow>.matching() = filter { row -> keywords.any { row.id.className.contains(it, ignoreCase = true) } }
    return AppComponents(receivers.matching(), services.matching(), activities.matching(), providers.matching())
}

/**
 * The general rules that match components of the app, in the rules' order, each with the rows
 * whose class name contains one of its keywords, ignoring case.
 */
internal fun matchedRules(rules: List<GeneralRule>, rows: List<ComponentRow>): List<MatchedRule> = rules.mapNotNull { rule ->
    if (rule.searchKeyword.isEmpty()) return@mapNotNull null
    val matched = rows.filter { row -> rule.searchKeyword.any { row.id.className.contains(it, ignoreCase = true) } }
    if (matched.isEmpty()) return@mapNotNull null
    MatchedRule(
        key = "rule:${rule.id}",
        ruleId = rule.id,
        title = rule.name,
        icon = rule.iconUrl?.let(::File),
        rows = matched,
        category = rule.category,
    )
}

/**
 * Reconciles dynamic [scan] results with live [rows] and optional [rules] metadata.
 *
 * Falls back to [matchedRules] when dynamic scanning is unavailable. Otherwise lists each
 * identified SDK product with its declared exclusive and shared components, enriched with
 * localized name, icon, and rule-detail link when [com.merxury.blocker.core.model.sdk.SdkRule.ruleId]
 * matches an installed general rule. Any unclaimed keyword-matched components belonging to the
 * same general rule are merged onto that product card; remaining general rules follow below.
 */
internal fun matchedSdks(
    scan: SdkCodeResult,
    rules: List<GeneralRule>,
    rows: List<ComponentRow>,
): List<MatchedRule> {
    if (scan !is SdkCodeResult.Scanned) {
        val reserved = scan.reservedComponentClasses
        val unreservedRows = if (reserved.isEmpty()) rows else rows.filterNot { it.id.className in reserved }
        return matchedRules(rules, unreservedRows)
    }
    val rowsByKey = rows.associateBy { it.id.className to it.type }
    val rulesById = rules.associateBy { normalizeGeneralRuleId(it.id) }
    val catalogReserved = scan.reservedComponentClasses
    val extraClaimed = mutableSetOf<String>()
    val rawMatches = scan.matches.map { match ->
        val exclusive = match.components
            .distinctBy { it.key.id }
            .mapNotNull { rowsByKey[it.key.id.className to it.type] }
        val exclusiveIds = exclusive.mapTo(mutableSetOf()) { it.id }
        val shared = match.sharedComponents
            .distinctBy { it.key.id }
            .filterNot { it.key.id in exclusiveIds }
            .mapNotNull { rowsByKey[it.key.id.className to it.type] }
        match.components.forEach { extraClaimed += it.key.id.className }
        match.sharedComponents.forEach { extraClaimed += it.key.id.className }
        (match.rule.components + match.rule.sharedComponents).forEach { extraClaimed += it.substringAfterLast(':') }
        RawSdkMatch(match, exclusive, shared)
    }
    val declaredComponents = scan.declaredComponents
    val supplementalRules = matchedRules(
        rules,
        rows.filter { row ->
            row.id.className !in catalogReserved &&
                row.id.className !in extraClaimed &&
                (declaredComponents == null || row.manifestFact() in declaredComponents)
        },
    )
    fun RawSdkMatch.canonicalRuleId(): String = match.rule.ruleId?.let(::legacyGeneralRuleId) ?: normalizeGeneralRuleId(match.sdkId)
    val allMatchedRuleIds = rawMatches.mapTo(mutableSetOf()) { it.canonicalRuleId() }
    val readableMatchedRuleIds = rawMatches
        .filter { it.metadataReadable }
        .mapTo(mutableSetOf()) { it.canonicalRuleId() }
    val supplementalByRuleId = supplementalRules
        .filter { it.ruleId != null && normalizeGeneralRuleId(it.ruleId) in readableMatchedRuleIds }
        .associateBy { normalizeGeneralRuleId(checkNotNull(it.ruleId)) }
    val scanHookReady = scan.startupScanned &&
        scan.runtimeTargetIdentity != null &&
        !scan.targetSigners.isNullOrBlank()
    val sdkItems = rawMatches.map { raw ->
        val canonicalId = raw.canonicalRuleId()
        val linked = rulesById[canonicalId]
        val combinedRows = if (raw.metadataReadable) {
            val mergedKeywordRows = supplementalByRuleId[canonicalId]?.rows.orEmpty()
            val seenIds = (raw.exclusive + raw.shared).mapTo(mutableSetOf()) { it.id }
            raw.exclusive + mergedKeywordRows.filterNot { it.id in seenIds }
        } else {
            emptyList()
        }
        MatchedRule(
            key = "sdk:${raw.match.sdkId}",
            ruleId = linked?.id,
            title = linked?.name?.takeIf { it.isNotBlank() } ?: raw.match.rule.name ?: raw.match.sdkId,
            icon = linked?.iconUrl?.let(::File),
            rows = combinedRows,
            sharedRows = raw.shared,
            metadataReadable = raw.metadataReadable,
            sdkId = raw.match.sdkId,
            hookSupported = scanHookReady &&
                evaluateSdkHookEligibility(raw.match) is SdkHookEligibility.Supported,
            category = linked?.category ?: raw.match.rule.category,
        )
    }
    // Suppress independent keyword fallback cards for any SDK product already shown above,
    // including unreadable ones whose manifest declarations could not be verified.
    val remainingSupplemental = supplementalRules.filterNot {
        it.ruleId != null && normalizeGeneralRuleId(it.ruleId) in allMatchedRuleIds
    }
    return (sdkItems + remainingSupplemental).sortedWith(
        compareByDescending<MatchedRule> { it.isControllable }
            .thenByDescending { it.rows.size + it.sharedRows.size }
            .thenByDescending { it.hookSupported }
            .thenBy { it.title.lowercase() }
            .thenBy { it.key },
    )
}

private fun ComponentRow.manifestFact(): String = "component:${type.name.lowercase()}:${id.className}"

private data class RawSdkMatch(
    val match: SdkMatch,
    val exclusive: List<ComponentRow>,
    val shared: List<ComponentRow>,
) {
    val hasUnresolvedDeclarations: Boolean
        get() = exclusive.isEmpty() && shared.isEmpty() &&
            (match.components.isNotEmpty() || match.sharedComponents.isNotEmpty())
    val metadataReadable: Boolean
        get() = match.metadataReadable && !hasUnresolvedDeclarations
}

/** Whether [this] tab lists rows that can be searched, sorted and selected. */
internal val AppDetailTabs.listsComponents: Boolean
    get() = this != AppDetailTabs.Info && this != AppDetailTabs.Sdk

private val TAB_ORDER = listOf(
    AppDetailTabs.Sdk,
    AppDetailTabs.Receiver,
    AppDetailTabs.Service,
    AppDetailTabs.Activity,
    AppDetailTabs.Provider,
    AppDetailTabs.Info,
)

private val COMPONENT_TABS = TAB_ORDER.filter { it.listsComponents }

/** Component tabs that have at least one declared component in this unfiltered set. */
internal fun AppComponents.declaredTabs(): Set<AppDetailTabs> = COMPONENT_TABS.filterTo(mutableSetOf()) { of(it).isNotEmpty() }

/**
 * The tabs to show: SDK first while loading or when matches exist, followed by each component tab
 * while loading or when the app declares components of that type (even when an active search
 * filters its rows to zero), and app info last (always present). [requested] is selected while
 * shown; when [requested] is null, prefers the first component tab with matching rows; when
 * [AppDetailTabs.Sdk] disappears after scanning, falls back to the first available component tab
 * and then [AppDetailTabs.Info].
 */
internal fun tabsOf(
    components: ComponentsUiState,
    rules: MatchedRulesUiState,
    requested: AppDetailTabs?,
    declaredComponentTabs: Set<AppDetailTabs>? = null,
): TabState<AppDetailTabs> {
    val counts = buildMap {
        put(AppDetailTabs.Info, 1)
        if (components is ComponentsUiState.Loaded) {
            COMPONENT_TABS.forEach { tab ->
                val size = components.components.of(tab).size
                val exists = declaredComponentTabs?.let { tab in it } ?: (size > 0)
                if (exists) put(tab, size)
            }
        }
        if (rules is MatchedRulesUiState.Loaded && rules.rules.isNotEmpty()) put(AppDetailTabs.Sdk, rules.rules.size)
    }
    val visible = TAB_ORDER.filter { tab ->
        when (tab) {
            AppDetailTabs.Info -> true
            AppDetailTabs.Sdk -> rules is MatchedRulesUiState.Loading || tab in counts
            else -> components is ComponentsUiState.Loading || tab in counts
        }
    }
    val firstComponentWithMatches = visible.firstOrNull { it.listsComponents && (counts[it] ?: 0) > 0 }
    val firstComponent = firstComponentWithMatches ?: visible.firstOrNull { it.listsComponents }
    val selected = when {
        requested == null -> firstComponent ?: AppDetailTabs.Info
        requested in visible -> requested
        requested == AppDetailTabs.Sdk -> firstComponent ?: AppDetailTabs.Info
        else -> AppDetailTabs.Info
    }
    return TabState(items = visible, selectedItem = selected, itemCount = counts)
}
