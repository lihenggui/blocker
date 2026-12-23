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
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.legacyGeneralRuleId
import com.merxury.blocker.core.model.data.legacyGeneralRuleIdOrNull
import com.merxury.blocker.core.model.data.normalizeGeneralRuleId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapNotNull
import javax.inject.Inject

internal class CatalogGeneralRuleRepository @Inject constructor(
    private val dao: CatalogDao,
    private val catalog: CatalogRepository,
    private val sdkCatalog: SdkSnapshotSource,
    private val userData: UserDataRepository,
    @Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
) : GeneralRuleRepository {

    override fun getGeneralRules(): Flow<List<GeneralRule>> = combine(
        catalog.catalogState,
        userData.observeLibDisplayLanguage(),
    ) { _, language ->
        val (sequence, legacyRows) = dao.readRuleSnapshot { dao.readRules() } ?: return@combine emptyList()
        val sdkSnapshot = sdkCatalog.current()?.takeIf { it.sequence == sequence }
        val summariesById = sdkSnapshot?.index?.summariesById.orEmpty()
        val legacyRules = legacyRows.map { row ->
            val legacyId = row.rule.id.toInt()
            row.toGeneralRule(language, sequence, summariesById[legacyGeneralRuleId(legacyId)])
        }
        if (sdkSnapshot == null) return@combine legacyRules
        mergeCatalogRules(legacyRules, sdkSnapshot.index.summaries, language, sequence)
    }.distinctUntilChanged().flowOn(ioDispatcher)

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
                val summary = sdkCatalog.current()?.takeIf { it.sequence == sequence }
                    ?.index
                    ?.summariesById
                    ?.get(canonicalId)
                if (row != null) return@combine row.toGeneralRule(language, sequence, summary)
                summary?.toStandaloneGeneralRule(language, sequence)
            } else {
                val sequence = dao.readState()?.sequence ?: return@combine null
                val summary = sdkCatalog.current()?.takeIf { it.sequence == sequence }
                    ?.index
                    ?.summariesById
                    ?.get(canonicalId)
                summary?.toStandaloneGeneralRule(language, sequence)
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
            val sdkSnapshot = sdkCatalog.current()?.takeIf { it.sequence == sequence }
            val summariesById = sdkSnapshot?.index?.summariesById.orEmpty()
            val legacyRules = legacyRows.map { row ->
                val legacyId = row.rule.id.toInt()
                row.toGeneralRule(language, sequence, summariesById[legacyGeneralRuleId(legacyId)])
            }
            if (sdkSnapshot == null) return@combine legacyRules
            val standaloneMatches = sdkSnapshot.index.summaries
                .filter { summary ->
                    summary.ruleId == null && summary.matchesKeyword(language, keyword)
                }
                .map { it.toStandaloneGeneralRule(language, sequence) }
                .sortedWith(STANDALONE_SDK_ORDER)
            legacyRules + standaloneMatches
        }.distinctUntilChanged().flowOn(ioDispatcher)
    }

    private suspend fun mergeCatalogRules(
        legacyRules: List<GeneralRule>,
        sdkSummaries: List<SdkRuleSummary>,
        language: String,
        sequence: Long,
    ): List<GeneralRule> {
        val legacyById = legacyRules.associateBy { it.id }
        val extraSdks = sdkSummaries
            .filter { it.id !in legacyById }
            .map { it.toStandaloneGeneralRule(language, sequence) }
            .sortedWith(STANDALONE_SDK_ORDER)
        return legacyRules + extraSdks
    }

    private suspend fun CatalogRuleWithText.toGeneralRule(
        language: String,
        sequence: Long,
        sdkSummary: SdkRuleSummary?,
    ): GeneralRule {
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
            category = sdkSummary?.category,
            capabilities = sdkSummary?.capabilities.orEmpty(),
            hasInitControl = sdkSummary?.hasInitControl == true,
            declaredComponentCount = sdkSummary?.declaredComponentCount ?: 0,
        )
    }

    private suspend fun SdkRuleSummary.toStandaloneGeneralRule(
        language: String,
        sequence: Long,
    ): GeneralRule = GeneralRule(
        id = id,
        name = localizedName(language),
        iconUrl = icon?.let { catalog.iconFile(it, sequence)?.absolutePath },
        company = localizedCompany(language),
        description = localizedDescription(language),
        website = website,
        legacyRuleId = ruleId,
        category = category,
        capabilities = capabilities,
        hasInitControl = hasInitControl,
        declaredComponentCount = declaredComponentCount,
    )

    private fun SdkRuleSummary.localizedName(language: String): String = i18n[language]?.name?.takeIf { it.isNotBlank() }
        ?: i18n["en"]?.name?.takeIf { it.isNotBlank() }
        ?: name?.takeIf { it.isNotBlank() }
        ?: id

    private fun SdkRuleSummary.localizedCompany(language: String): String? = i18n[language]?.company?.takeIf { it.isNotBlank() }
        ?: i18n["en"]?.company?.takeIf { it.isNotBlank() }

    private fun SdkRuleSummary.localizedDescription(language: String): String? = i18n[language]?.description?.takeIf { it.isNotBlank() }
        ?: i18n["en"]?.description?.takeIf { it.isNotBlank() }

    private fun SdkRuleSummary.matchesKeyword(language: String, keyword: String): Boolean = localizedName(language).contains(keyword, ignoreCase = true) ||
        localizedCompany(language)?.contains(keyword, ignoreCase = true) == true ||
        localizedDescription(language)?.contains(keyword, ignoreCase = true) == true ||
        name?.contains(keyword, ignoreCase = true) == true

    private companion object {
        val STANDALONE_SDK_ORDER: Comparator<GeneralRule> = compareBy<GeneralRule>(
            { it.name.lowercase() },
            { it.id },
        )
    }
}
