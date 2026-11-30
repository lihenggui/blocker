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

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class IfwRuleValidationTest {

    @Test
    fun givenValidRuleWithSelectorAndConditions_whenValidating_thenNoIssues() {
        val rules = ifwRules {
            service {
                componentFilter("com.example/.SyncService")
                and {
                    actionEquals("com.example.SYNC")
                    not(IfwFilter.Sender(SenderType.SYSTEM))
                }
                port(min = 1024, max = 65535)
            }
        }

        assertThat(rules.validate()).isEmpty()
    }

    @Test
    fun givenRuleWithoutSelector_whenValidating_thenReportsMissingSelector() {
        val rule = IfwRule(
            componentType = IfwComponentType.BROADCAST,
            filters = listOf(IfwFilter.Action(StringMatcher.Equals("android.intent.action.BOOT_COMPLETED"))),
        )

        assertThat(rule.hasSelector).isFalse()
        assertThat(rule.validate()).containsExactly(IfwRuleValidationIssue.MissingSelector(ruleIndex = 0))
    }

    @Test
    fun givenUnindexableIntentFilters_whenValidating_thenReportsMissingSelector() {
        val emptyFilterRule = IfwRule(
            componentType = IfwComponentType.ACTIVITY,
            intentFilters = listOf(IfwIntentFilter()),
        )
        val categoryOnlyRule = IfwRule(
            componentType = IfwComponentType.ACTIVITY,
            intentFilters = listOf(IfwIntentFilter(categories = listOf("android.intent.category.DEFAULT"))),
        )
        val bareMimeRule = IfwRule(
            componentType = IfwComponentType.ACTIVITY,
            intentFilters = listOf(IfwIntentFilter(dataTypes = listOf(IfwMimeTypeEntry("image", IfwMimeTypeKind.STATIC)))),
        )
        val wildcardMimeRule = IfwRule(
            componentType = IfwComponentType.ACTIVITY,
            intentFilters = listOf(IfwIntentFilter(dataTypes = listOf(IfwMimeTypeEntry("image/*", IfwMimeTypeKind.STATIC)))),
        )

        assertThat(emptyFilterRule.validate()).containsExactly(IfwRuleValidationIssue.MissingSelector(0))
        assertThat(categoryOnlyRule.validate()).containsExactly(IfwRuleValidationIssue.MissingSelector(0))
        assertThat(bareMimeRule.validate()).containsExactly(IfwRuleValidationIssue.MissingSelector(0))
        assertThat(wildcardMimeRule.validate()).isEmpty()
    }

    @Test
    fun givenNoBoundNegativeOnePorts_whenValidatingAndSummarizing_thenTreatedAsUnbounded() {
        val openUpper = IfwFilter.Port(min = 80, max = IfwFilter.Port.NO_BOUND)
        val openLower = IfwFilter.Port(min = IfwFilter.Port.NO_BOUND, max = 443)
        val openBoth = IfwFilter.Port(min = IfwFilter.Port.NO_BOUND, max = IfwFilter.Port.NO_BOUND)
        val rule = IfwRule(
            componentType = IfwComponentType.ACTIVITY,
            componentFilters = listOf("com.example/.Main"),
            filters = listOf(openUpper, openLower, openBoth),
        )

        assertThat(rule.validate()).isEmpty()
        assertThat(openUpper.toSummary()).isEqualTo("port >= 80")
        assertThat(openLower.toSummary()).isEqualTo("port <= 443")
        assertThat(openBoth.toSummary()).isEqualTo("any port")
    }

    @Test
    fun givenInvalidComponentFilterInvertedPortAndEmptyComposite_whenValidating_thenReportsAllIssues() {
        val rules = IfwRules(
            listOf(
                IfwRule(
                    componentType = IfwComponentType.ACTIVITY,
                    componentFilters = listOf("not-a-component"),
                    filters = listOf(
                        IfwFilter.Port(min = 9000, max = 80),
                        IfwFilter.And(emptyList()),
                        IfwFilter.Or(emptyList()),
                    ),
                ),
            ),
        )

        assertThat(rules.validate()).containsExactly(
            IfwRuleValidationIssue.InvalidComponentFilter(ruleIndex = 0, name = "not-a-component"),
            IfwRuleValidationIssue.InvertedPortRange(ruleIndex = 0, min = 9000, max = 80),
            IfwRuleValidationIssue.EmptyCompositeFilter(ruleIndex = 0, operator = "and"),
            IfwRuleValidationIssue.EmptyCompositeFilter(ruleIndex = 0, operator = "or"),
        ).inOrder()
    }

    @Test
    fun givenIntentFilterWithAllFields_whenSummarizing_thenIncludesMimeGroupsSspUriGroupsAndExtras() {
        val filter = IfwIntentFilter(
            actions = listOf("android.intent.action.VIEW"),
            mimeGroups = listOf("docs"),
            schemeSpecificParts = listOf(IfwPatternMatcher("id:", IfwPatternMatcherType.PREFIX)),
            uriRelativeFilterGroups = listOf(
                IfwUriRelativeFilterGroup(
                    action = IfwUriRelativeFilterGroup.ACTION_ALLOW,
                    filters = listOf(IfwUriRelativeFilter(IfwUriRelativeFilter.PART_PATH, IfwPatternMatcherType.LITERAL, "/x")),
                ),
            ),
            extras = IfwIntentExtras(mapOf("a" to IfwExtraValue.IntValue(1), "b" to IfwExtraValue.BooleanValue(true))),
        )

        val summary = filter.toSummary()
        assertThat(summary).contains("action=android.intent.action.VIEW")
        assertThat(summary).contains("group=docs")
        assertThat(summary).contains("ssp=prefix=\"id:\"")
        assertThat(summary).contains("uriGroups=1")
        assertThat(summary).contains("extras=2")
    }
}
