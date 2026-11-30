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

package com.merxury.core.ifw.model

import com.merxury.blocker.core.model.component.ComponentId

/**
 * Represents a single intent firewall rule within a component type section.
 *
 * Mirrors AOSP's two-phase `IntentFirewall.Rule` model:
 * - **Selectors** ([componentFilters] and [intentFilters]): OR-ed first-phase matchers that index
 *   the rule in Android's `FirewallIntentResolver`. A rule without any selector is never indexed
 *   by Android.
 * - **Conditions** ([filters]): AND-ed second-phase `Filter` predicates evaluated only after a
 *   selector matches.
 *
 * Example XML:
 * ```xml
 * <broadcast block="true" log="true">
 *   <intent-filter>
 *     <action name="android.intent.action.BOOT_COMPLETED" />
 *   </intent-filter>
 *   <and>
 *     <action equals="android.intent.action.BOOT_COMPLETED" />
 *     <not><sender type="system" /></not>
 *   </and>
 * </broadcast>
 * ```
 *
 * @property componentType the type of component this rule targets
 * @property block whether matching intents should be blocked (`true`) or allowed
 * @property log whether matching intents should be logged to logcat
 * @property componentFilters first-phase exact component selectors (`<component-filter name="..." />`)
 * @property intentFilters first-phase selectors parsed via `IntentFilter.readFromXml()`
 * @property filters second-phase AND-ed condition filters
 */
data class IfwRule(
    val componentType: IfwComponentType,
    val block: Boolean = true,
    val log: Boolean = true,
    val componentFilters: List<String> = emptyList(),
    val intentFilters: List<IfwIntentFilter> = emptyList(),
    val filters: List<IfwFilter> = emptyList(),
) {
    /** Whether Android's IntentFirewall can index this rule through at least one selector. */
    val hasSelector: Boolean
        get() = componentFilters.isNotEmpty() || intentFilters.any(IfwIntentFilter::isIndexable)

    /** Whether this rule blocks unconditionally (`block="true"` with no second-phase conditions). */
    val isUnconditional: Boolean
        get() = block && filters.isEmpty()

    /** Whether this rule is a plain Blocker-style unconditional list of component filters. */
    val isComponentBlockList: Boolean
        get() = isUnconditional && componentFilters.isNotEmpty() && intentFilters.isEmpty()

    /** Whether this rule has no selectors and no condition filters. */
    fun isEmpty(): Boolean = componentFilters.isEmpty() && intentFilters.isEmpty() && filters.isEmpty()

    /** Whether a top-level `<component-filter>` names [id], in full or `package/.Class` form. */
    fun names(id: ComponentId): Boolean = componentFilters.any { ComponentId.unflatten(it) == id }

    /** Whether a top-level `<component-filter>` names the same component as [componentName]. */
    fun names(componentName: String): Boolean {
        val id = ComponentId.unflatten(componentName)
        return componentFilters.any { it == componentName || (id != null && ComponentId.unflatten(it) == id) }
    }

    /**
     * Whether this rule acts on [packageName]'s components alone: no intent-filters, at least one
     * component-filter, and every component-filter names a component of [packageName].
     */
    fun actsOnlyOn(packageName: String): Boolean = intentFilters.isEmpty() &&
        componentFilters.isNotEmpty() &&
        componentFilters.all { ComponentId.unflatten(it)?.packageName == packageName }
}
