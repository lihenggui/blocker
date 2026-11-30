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

@DslMarker
annotation class IfwDsl

/** Builds an [IfwRules] document with a concise type-safe DSL. */
fun ifwRules(block: IfwRulesBuilder.() -> Unit): IfwRules = IfwRulesBuilder().apply(block).build()

/** Builds a single [IfwRule] with a concise type-safe DSL. */
fun ifwRule(
    componentType: IfwComponentType,
    block: Boolean = true,
    log: Boolean = false,
    configure: IfwRuleBuilder.() -> Unit,
): IfwRule = IfwRuleBuilder(componentType, block, log).apply(configure).build()

@IfwDsl
class IfwRulesBuilder {
    private val rules = mutableListOf<IfwRule>()

    fun activity(block: Boolean = true, log: Boolean = false, configure: IfwRuleBuilder.() -> Unit) {
        rules += ifwRule(IfwComponentType.ACTIVITY, block, log, configure)
    }

    fun broadcast(block: Boolean = true, log: Boolean = false, configure: IfwRuleBuilder.() -> Unit) {
        rules += ifwRule(IfwComponentType.BROADCAST, block, log, configure)
    }

    fun service(block: Boolean = true, log: Boolean = false, configure: IfwRuleBuilder.() -> Unit) {
        rules += ifwRule(IfwComponentType.SERVICE, block, log, configure)
    }

    fun rule(rule: IfwRule) {
        rules += rule
    }

    internal fun build(): IfwRules = IfwRules(rules.toList())
}

@IfwDsl
open class IfwFilterListBuilder {
    protected val filters = mutableListOf<IfwFilter>()

    fun filter(filter: IfwFilter) {
        filters += filter
    }

    fun and(configure: IfwFilterListBuilder.() -> Unit) {
        filters += IfwFilter.And(IfwFilterListBuilder().apply(configure).buildFilters())
    }

    fun or(configure: IfwFilterListBuilder.() -> Unit) {
        filters += IfwFilter.Or(IfwFilterListBuilder().apply(configure).buildFilters())
    }

    fun not(filter: IfwFilter) {
        filters += IfwFilter.Not(filter)
    }

    fun action(matcher: StringMatcher) {
        filters += IfwFilter.Action(matcher)
    }

    fun actionEquals(value: String) = action(StringMatcher.Equals(value))

    fun component(matcher: StringMatcher) {
        filters += IfwFilter.Component(matcher)
    }

    fun componentName(matcher: StringMatcher) {
        filters += IfwFilter.ComponentName(matcher)
    }

    fun componentPackage(matcher: StringMatcher) {
        filters += IfwFilter.ComponentPackage(matcher)
    }

    fun data(matcher: StringMatcher) {
        filters += IfwFilter.Data(matcher)
    }

    fun host(matcher: StringMatcher) {
        filters += IfwFilter.Host(matcher)
    }

    fun mimeType(matcher: StringMatcher) {
        filters += IfwFilter.MimeType(matcher)
    }

    fun scheme(matcher: StringMatcher) {
        filters += IfwFilter.Scheme(matcher)
    }

    fun schemeSpecificPart(matcher: StringMatcher) {
        filters += IfwFilter.SchemeSpecificPart(matcher)
    }

    fun path(matcher: StringMatcher) {
        filters += IfwFilter.Path(matcher)
    }

    fun category(name: String) {
        filters += IfwFilter.Category(name)
    }

    fun port(equals: Int? = null, min: Int? = null, max: Int? = null) {
        filters += IfwFilter.Port(equals = equals, min = min, max = max)
    }

    fun sender(type: SenderType) {
        filters += IfwFilter.Sender(type)
    }

    fun senderPackage(name: String) {
        filters += IfwFilter.SenderPackage(name)
    }

    fun senderPermission(name: String) {
        filters += IfwFilter.SenderPermission(name)
    }

    internal fun buildFilters(): List<IfwFilter> = filters.toList()
}

@IfwDsl
class IfwRuleBuilder(
    private val componentType: IfwComponentType,
    private val block: Boolean,
    private val log: Boolean,
) : IfwFilterListBuilder() {
    private val componentFilters = mutableListOf<String>()
    private val intentFilters = mutableListOf<IfwIntentFilter>()

    fun componentFilter(name: String) {
        componentFilters += name
    }

    fun intentFilter(filter: IfwIntentFilter) {
        intentFilters += filter
    }

    internal fun build(): IfwRule = IfwRule(
        componentType = componentType,
        block = block,
        log = log,
        componentFilters = componentFilters.toList(),
        intentFilters = intentFilters.toList(),
        filters = buildFilters(),
    )
}
