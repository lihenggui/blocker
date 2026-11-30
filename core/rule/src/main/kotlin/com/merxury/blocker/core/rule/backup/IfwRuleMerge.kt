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

package com.merxury.blocker.core.rule.backup

import com.merxury.core.ifw.model.IfwRule
import com.merxury.core.ifw.model.IfwRules

/**
 * The rules of [MergedIfwRules.rules] with how many backup rules were added or merged in
 * ([MergedIfwRules.added]) and how many were already there ([MergedIfwRules.present]).
 */
internal data class MergedIfwRules(val rules: IfwRules, val added: Int, val present: Int)

/**
 * Merges the whole rules of a backup into the rules on the device.
 *
 * Every rule on the device is kept. A backup rule equal to one on the device, field by field, is
 * already present. A backup rule made only of component-filters with `block="true"`, the form
 * Blocker writes, adds the components no unconditional rule of its type names yet to the first
 * unconditional rule of that type without intent-filters that [canExtend] accepts, as blocking one
 * does, or becomes a rule of its own when there is none. Any other rule, such as one with
 * conditions or `block="false"`, is added as it is.
 */
internal class IfwRuleMerge(
    private val canExtend: (IfwRule) -> Boolean,
) {

    fun merge(current: IfwRules, backup: IfwRules): MergedIfwRules {
        val rules = current.rules.toMutableList()
        var added = 0
        var present = 0
        backup.rules.filterNot(IfwRule::isEmpty).forEach { rule ->
            val changed = when {
                rules.any { it == rule } -> false
                rule.isComponentBlockList -> mergeComponents(rules, rule)
                else -> rules.add(rule)
            }
            if (changed) added++ else present++
        }
        return MergedIfwRules(IfwRules(rules), added, present)
    }

    /** Adds the components of [rule] that are not blocked unconditionally yet; false when none. */
    private fun mergeComponents(rules: MutableList<IfwRule>, rule: IfwRule): Boolean {
        val missing = rule.componentFilters.distinct().filter { name ->
            rules.none { it.componentType == rule.componentType && it.isUnconditional && it.names(name) }
        }
        if (missing.isEmpty()) return false
        val target = rules.indexOfFirst { it.componentType == rule.componentType && it.isUnconditional && it.intentFilters.isEmpty() && canExtend(it) }
        if (target < 0) {
            rules += rule.copy(componentFilters = missing)
        } else {
            rules[target] = rules[target].copy(componentFilters = rules[target].componentFilters + missing)
        }
        return true
    }
}
