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

package com.merxury.blocker.core.model.data

data class GeneralRule(
    val id: String,
    val name: String,
    /** Absolute path to the installed catalog icon. */
    val iconUrl: String? = null,
    val company: String? = null,
    val searchKeyword: List<String> = listOf(),
    val description: String? = null,
    val safeToBlock: Boolean? = null,
    val sideEffect: String? = null,
    val website: String? = null,
    val contributors: List<String> = listOf(),
    /** The apps of one user the rule matches, as the rule search counts them; 0 as the repository reads the rule. */
    val matchedAppCount: Int = 0,
    /** Backing legacy catalog rule ID when this entry originates from or is linked to a legacy rule. */
    val legacyRuleId: Int? = null,
    /** Canonical SDK category (advertising, analytics, push, crash, location, privacy) when backed by an SDK rule. */
    val category: String? = null,
    /** Verified SDK capabilities (e.g. ad-serving, behavior-analytics) when backed by an SDK rule. */
    val capabilities: List<String> = emptyList(),
    /** True when the backing SDK rule declares initialization entry points. */
    val hasInitControl: Boolean = false,
    /** Number of exclusive/shared manifest components declared by the backing SDK rule. */
    val declaredComponentCount: Int = 0,
)

/** Canonical ID for a legacy general rule, matching linked [com.merxury.blocker.core.model.sdk.SdkRule.id]. */
fun legacyGeneralRuleId(ruleId: Int): String = "rule-$ruleId"

/**
 * Normalizes a persisted or navigation rule ID to its canonical form:
 * bare positive integers (e.g. `"46"`) become `"rule-46"`, while canonical IDs
 * (`"rule-46"`, `"com.posthog.posthog.android"`) are returned unchanged.
 */
fun normalizeGeneralRuleId(raw: String): String {
    val trimmed = raw.trim()
    val numeric = trimmed.toIntOrNull()
    return if (numeric != null && numeric > 0 && trimmed == numeric.toString()) {
        legacyGeneralRuleId(numeric)
    } else {
        trimmed
    }
}

/** Extracts the legacy numeric ID from a canonical `"rule-<n>"` or bare `"<n>"` ID, or null. */
fun legacyGeneralRuleIdOrNull(id: String): Int? {
    val normalized = normalizeGeneralRuleId(id)
    if (!normalized.startsWith("rule-")) return null
    val suffix = normalized.removePrefix("rule-")
    val numeric = suffix.toIntOrNull() ?: return null
    return numeric.takeIf { it > 0 && suffix == it.toString() }
}
