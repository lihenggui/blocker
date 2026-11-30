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

package com.merxury.core.ifw.model

import com.merxury.blocker.core.model.component.ComponentId

/**
 * Semantic issues detected in an [IfwRule] or [IfwRules] against Android's IntentFirewall runtime
 * behavior.
 */
sealed interface IfwRuleValidationIssue {
    /** Index of the affected rule in its containing [IfwRules.rules]. */
    val ruleIndex: Int

    /**
     * Rule has neither `<component-filter>` nor `<intent-filter>` selectors. Android's
     * `FirewallIntentResolver` never indexes such a rule, so it can never match any intent.
     */
    data class MissingSelector(override val ruleIndex: Int) : IfwRuleValidationIssue

    /** A `<component-filter>` value is not a valid flattened `package/class` component name. */
    data class InvalidComponentFilter(override val ruleIndex: Int, val name: String) : IfwRuleValidationIssue

    /** A `<port>` range has `min > max`, which can never match any port number. */
    data class InvertedPortRange(override val ruleIndex: Int, val min: Int, val max: Int) : IfwRuleValidationIssue

    /** An `<and>` or `<or>` composite has no child filters. */
    data class EmptyCompositeFilter(override val ruleIndex: Int, val operator: String) : IfwRuleValidationIssue
}

/** Validates this rule against Android IntentFirewall's runtime semantics. */
fun IfwRule.validate(ruleIndex: Int = 0): List<IfwRuleValidationIssue> = buildList {
    if (!hasSelector) {
        add(IfwRuleValidationIssue.MissingSelector(ruleIndex))
    }
    componentFilters.forEach { name ->
        if (ComponentId.unflatten(name) == null) {
            add(IfwRuleValidationIssue.InvalidComponentFilter(ruleIndex, name))
        }
    }
    filters.forEach { filter -> collectFilterIssues(ruleIndex, filter, this) }
}

/** Validates every rule in this file against Android IntentFirewall's runtime semantics. */
fun IfwRules.validate(): List<IfwRuleValidationIssue> = rules.flatMapIndexed { index, rule ->
    rule.validate(index)
}

private fun collectFilterIssues(
    ruleIndex: Int,
    filter: IfwFilter,
    out: MutableList<IfwRuleValidationIssue>,
) {
    when (filter) {
        is IfwFilter.And -> {
            if (filter.filters.isEmpty()) {
                out += IfwRuleValidationIssue.EmptyCompositeFilter(ruleIndex, "and")
            }
            filter.filters.forEach { collectFilterIssues(ruleIndex, it, out) }
        }

        is IfwFilter.Or -> {
            if (filter.filters.isEmpty()) {
                out += IfwRuleValidationIssue.EmptyCompositeFilter(ruleIndex, "or")
            }
            filter.filters.forEach { collectFilterIssues(ruleIndex, it, out) }
        }

        is IfwFilter.Not -> collectFilterIssues(ruleIndex, filter.filter, out)

        is IfwFilter.Port -> {
            val lower = filter.effectiveMin
            val upper = filter.effectiveMax
            if (lower != null && upper != null && lower > upper) {
                out += IfwRuleValidationIssue.InvertedPortRange(ruleIndex, lower, upper)
            }
        }

        else -> Unit
    }
}
