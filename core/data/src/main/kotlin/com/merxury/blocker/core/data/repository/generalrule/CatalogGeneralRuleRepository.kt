// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.data.repository.generalrule

import com.merxury.blocker.core.data.device.SdkRuleSummary
import com.merxury.blocker.core.data.repository.catalog.CatalogRepository
import com.merxury.blocker.core.data.repository.catalog.SdkSnapshotSource
import com.merxury.blocker.core.data.repository.catalog.resolveCatalogText
import com.merxury.blocker.core.data.repository.userdata.UserDataRepository
import com.merxury.blocker.core.data.repository.userdata.observeLibDisplayLanguage
import com.merxury.blocker.core.database.catalog.CatalogDao
import com.merxury.blocker.core.database.catalog.CatalogRuleTextEntity
import com.merxury.blocker.core.database.catalog.CatalogRuleWithText
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.legacyGeneralRuleId
import com.merxury.blocker.core.model.data.legacyGeneralRuleIdOrNull
import com.merxury.blocker.core.model.data.normalizeGeneralRuleId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import javax.inject.Inject

internal class CatalogGeneralRuleRepository @Inject constructor(
    private val dao: CatalogDao,
    private val catalog: CatalogRepository,
    private val sdkCatalog: SdkSnapshotSource,
    private val userData: UserDataRepository,
) : GeneralRuleRepository {

    override fun getGeneralRules(): Flow<List<GeneralRule>> = combine(
        catalog.catalogState,
        userData.observeLibDisplayLanguage(),
    ) { _, language ->
        val (sequence, legacyRows) = dao.readRuleSnapshot { dao.readRules() } ?: return@combine emptyList()
        val legacyRules = legacyRows.map { it.toGeneralRule(language, sequence) }
        val sdkSnapshot = sdkCatalog.current()?.takeIf { it.sequence == sequence }
            ?: return@combine legacyRules
        mergeCatalogRules(legacyRules, sdkSnapshot.index.summaries)
    }.distinctUntilChanged()

    override fun getGeneralRule(id: String): Flow<GeneralRule> {
        val canonicalId = normalizeGeneralRuleId(id)
        val legacyId = legacyGeneralRuleIdOrNull(canonicalId)
        return combine(
            catalog.catalogState,
            userData.observeLibDisplayLanguage(),
        ) { _, language ->
            if (legacyId != null) {
                val (sequence, row) = dao.readRuleSnapshot { dao.readRule(legacyId.toLong()) }
                    ?: return@combine null
                if (row != null) return@combine row.toGeneralRule(language, sequence)
                val summary = sdkCatalog.current()?.takeIf { it.sequence == sequence }
                    ?.index
                    ?.summariesById
                    ?.get(canonicalId)
                summary?.toStandaloneGeneralRule()
            } else {
                val sequence = dao.readState()?.sequence ?: return@combine null
                val summary = sdkCatalog.current()?.takeIf { it.sequence == sequence }
                    ?.index
                    ?.summariesById
                    ?.get(canonicalId)
                summary?.toStandaloneGeneralRule()
            }
        }.mapNotNull { it }.distinctUntilChanged()
    }

    override fun searchGeneralRule(keyword: String): Flow<List<GeneralRule>> {
        if (keyword.isEmpty()) return getGeneralRules()
        return combine(
            catalog.catalogState,
            userData.observeLibDisplayLanguage(),
        ) { _, language ->
            val (sequence, legacyRows) = dao.readRuleSnapshot { dao.searchRules(language, keyword) }
                ?: return@combine emptyList()
            val legacyRules = legacyRows.map { it.toGeneralRule(language, sequence) }
            val sdkSnapshot = sdkCatalog.current()?.takeIf { it.sequence == sequence }
                ?: return@combine legacyRules
            val standaloneMatches = sdkSnapshot.index.summaries
                .asSequence()
                .filter { summary ->
                    summary.ruleId == null && summary.displayName().contains(keyword, ignoreCase = true)
                }
                .map { it.toStandaloneGeneralRule() }
                .sortedWith(STANDALONE_SDK_ORDER)
                .toList()
            legacyRules + standaloneMatches
        }.distinctUntilChanged()
    }

    private fun mergeCatalogRules(
        legacyRules: List<GeneralRule>,
        sdkSummaries: List<SdkRuleSummary>,
    ): List<GeneralRule> {
        val legacyById = legacyRules.associateBy { it.id }
        val extraSdks = sdkSummaries
            .asSequence()
            .filter { it.id !in legacyById }
            .map { it.toStandaloneGeneralRule() }
            .sortedWith(STANDALONE_SDK_ORDER)
            .toList()
        return legacyRules + extraSdks
    }

    private suspend fun CatalogRuleWithText.toGeneralRule(language: String, sequence: Long): GeneralRule {
        val selected = texts.firstOrNull { it.language == language }
        val english = texts.first { it.language == "en" }
        val legacyId = rule.id.toInt()
        return GeneralRule(
            id = legacyGeneralRuleId(legacyId),
            name = checkNotNull(resolveCatalogText(selected, english, CatalogRuleTextEntity::name)),
            iconUrl = rule.icon?.let { catalog.iconFile(it, sequence)?.absolutePath },
            company = resolveCatalogText(selected, english, CatalogRuleTextEntity::company),
            searchKeyword = rule.keywords,
            description = resolveCatalogText(selected, english, CatalogRuleTextEntity::description),
            safeToBlock = rule.safeToBlock,
            sideEffect = resolveCatalogText(selected, english, CatalogRuleTextEntity::sideEffect),
            website = rule.website,
            contributors = rule.contributors,
            legacyRuleId = legacyId,
        )
    }

    private fun SdkRuleSummary.toStandaloneGeneralRule(): GeneralRule = GeneralRule(
        id = id,
        name = displayName(),
        legacyRuleId = ruleId,
    )

    private fun SdkRuleSummary.displayName(): String = name?.takeIf { it.isNotBlank() } ?: id

    private companion object {
        val STANDALONE_SDK_ORDER: Comparator<GeneralRule> = compareBy<GeneralRule>(
            { it.name.lowercase() },
            { it.id },
        )
    }
}
