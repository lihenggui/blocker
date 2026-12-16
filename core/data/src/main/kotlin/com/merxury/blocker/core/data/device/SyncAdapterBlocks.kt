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

package com.merxury.blocker.core.data.device

import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ControlLayer
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.control.ControlRequest
import com.merxury.core.ifw.model.IfwComponentType
import com.merxury.core.ifw.model.IfwIntentFilter
import com.merxury.core.ifw.model.IfwRule
import com.merxury.core.ifw.model.IfwRules

/** Avoid a package manager query when the requested change cannot add a sync block. */
suspend fun ControlRequest.syncAdapterBlocks(repository: SyncAdapterRepository): Set<ComponentId>? {
    if (goal != ControlGoal.BLOCK || ControlLayer.INTENT_FIREWALL !in layers || components.none { it.type == ComponentType.SERVICE }) {
        return emptySet()
    }
    return repository.syncAdapters()?.let { syncAdapterBlocks(it) }
}

/** With no inventory, exclude all service blocks. PM-only changes and restoring access remain available. */
fun ControlRequest.syncAdapterBlocks(adapters: Set<ComponentId>?): Set<ComponentId> {
    if (goal != ControlGoal.BLOCK || ControlLayer.INTENT_FIREWALL !in layers) return emptySet()
    return components.mapNotNullTo(linkedSetOf()) { component ->
        component.id.takeIf { component.type == ComponentType.SERVICE && (adapters == null || it in adapters) }
    }
}

/** Selectors are alternatives. Removing a component must preserve all unrelated selectors. */
data class SyncAdapterBlocks(
    val components: Set<ComponentId>,
    val allAdapters: Boolean,
) {
    val isEmpty: Boolean get() = components.isEmpty() && !allAdapters

    fun removeFrom(source: IfwRules): IfwRules {
        if (isEmpty) return source
        return IfwRules(
            source.rules.mapNotNull { rule ->
                if (!rule.isServiceBlock) return@mapNotNull rule
                val names = rule.componentFilters.filterNot { ComponentId.unflatten(it) in components }
                val intents = rule.intentFilters.mapNotNull select@{ filter ->
                    if (!allAdapters || !filter.blocksSyncAction) return@select filter
                    val remaining = filter.actions.filterNot { it == SYNC_ADAPTER_ACTION }
                    if (remaining.isEmpty()) null else filter.copy(actions = remaining)
                }
                if (names == rule.componentFilters && intents == rule.intentFilters) return@mapNotNull rule
                rule.copy(componentFilters = names, intentFilters = intents).takeUnless { it.isEmpty() }
            },
        )
    }
}

private val IfwRule.isServiceBlock: Boolean
    get() = componentType == IfwComponentType.SERVICE && isUnconditional

// The system binds with an action and no data. Preserve filters with data or extra constraints.
private val IfwIntentFilter.blocksSyncAction: Boolean
    get() = SYNC_ADAPTER_ACTION in actions && this == IfwIntentFilter(actions = actions, categories = categories)

fun IfwRules.syncAdapterBlocks(adapters: Set<ComponentId>): SyncAdapterBlocks {
    val blocks = rules.filter { it.isServiceBlock }
    val names = blocks.flatMap { it.componentFilters }.mapNotNullTo(linkedSetOf()) {
        ComponentId.unflatten(it)?.takeIf(adapters::contains)
    }
    return SyncAdapterBlocks(names, blocks.any { rule -> rule.intentFilters.any { it.blocksSyncAction } })
}
