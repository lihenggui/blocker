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

package com.merxury.blocker.core.domain.autorule

import com.merxury.blocker.core.data.device.SdkManifestCatalog
import com.merxury.blocker.core.domain.rule.foldKeywordCase
import com.merxury.blocker.core.domain.rule.manifestFact
import com.merxury.blocker.core.model.autorule.AutoBlockRule
import com.merxury.blocker.core.model.component.ComponentStatus
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.normalizeGeneralRuleId

/**
 * Matches one app's components against [rules] using the same exclusive-manifest and folded
 * keyword precedence as [com.merxury.blocker.core.domain.rule.GeneralRuleMatcher].
 */
internal object AutoBlockMatcher {
    fun matchPackageComponents(
        components: List<ComponentStatus>,
        rules: Map<String, GeneralRule>,
        manifestCatalog: SdkManifestCatalog,
    ): Map<String, List<ComponentStatus>> {
        if (components.isEmpty() || rules.isEmpty()) return emptyMap()
        val ruleIds = rules.keys
        val foldedKeywords = LinkedHashMap<String, MutableList<String>>()
        rules.forEach { (canonicalId, rule) ->
            rule.searchKeyword.forEach { keyword ->
                if (keyword.isNotBlank()) {
                    foldedKeywords.getOrPut(keyword.foldKeywordCase()) { mutableListOf() } += canonicalId
                }
            }
        }
        val byRule = LinkedHashMap<String, MutableList<ComponentStatus>>()
        components.forEach { status ->
            val declaration = status.declaration
            val matchedIds = LinkedHashSet<String>()
            val exclusiveOwner = manifestCatalog.exclusiveComponentOwners[declaration.manifestFact()]
                ?.let(::normalizeGeneralRuleId)
            if (exclusiveOwner != null && exclusiveOwner in ruleIds) {
                matchedIds += exclusiveOwner
            }
            if (declaration.id.className !in manifestCatalog.reservedComponentClasses && foldedKeywords.isNotEmpty()) {
                val folded = declaration.id.className.foldKeywordCase()
                foldedKeywords.forEach { (keyword, ids) ->
                    if (folded.contains(keyword)) matchedIds += ids
                }
            }
            matchedIds.forEach { ruleId ->
                byRule.getOrPut(ruleId) { mutableListOf() } += status
            }
        }
        return byRule.mapValues { (_, list) -> list.distinctBy { it.declaration.id } }
    }
}

/** The catalog entries that [rules] select, by canonical rule ID. */
internal fun List<GeneralRule>.selectedBy(rules: List<AutoBlockRule>): Map<String, GeneralRule> {
    val wanted = rules.mapTo(hashSetOf()) { normalizeGeneralRuleId(it.ruleId) }
    return associateBy { normalizeGeneralRuleId(it.id) }.filterKeys { it in wanted }
}

/** Whether no SDK catalog has been loaded, so that nothing can be matched yet. */
internal fun SdkManifestCatalog.isUnavailable(): Boolean = catalogRevision == null &&
    exclusiveComponentOwners.isEmpty() &&
    reservedComponentClasses.isEmpty()
