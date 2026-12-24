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

package com.merxury.blocker.core.testing.repository.autorule

import com.merxury.blocker.core.data.repository.autorule.AutoRuleRepository
import com.merxury.blocker.core.model.autorule.AutoBlockPackageState
import com.merxury.blocker.core.model.autorule.AutoBlockRule
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.data.normalizeGeneralRuleId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/** In-memory [AutoRuleRepository] for unit and UI tests. */
class FakeAutoRuleRepository @Inject constructor() : AutoRuleRepository {
    private val storedRules = MutableStateFlow<Map<String, AutoBlockRule>>(emptyMap())
    private val packageStates = ConcurrentHashMap<AppKey, AutoBlockPackageState>()

    var nowMillis: () -> Long = { 1_000L }

    override val rules: Flow<List<AutoBlockRule>> = storedRules.map { map ->
        map.values.sortedWith(compareByDescending<AutoBlockRule> { it.updatedAt }.thenBy { it.ruleId })
    }

    override suspend fun getRules(): List<AutoBlockRule> = storedRules.value.values.sortedBy { it.ruleId }

    override suspend fun setRule(ruleId: String, blockComponents: Boolean, blockInit: Boolean) {
        val id = normalizeGeneralRuleId(ruleId)
        if (id.isBlank()) return
        storedRules.update { current ->
            if (!blockComponents && !blockInit) {
                current - id
            } else {
                current + (id to AutoBlockRule(id, blockComponents, blockInit, nowMillis()))
            }
        }
    }

    override suspend fun setRules(rules: List<AutoBlockRule>) {
        storedRules.update { current ->
            val next = current.toMutableMap()
            rules.forEach { rule ->
                val id = normalizeGeneralRuleId(rule.ruleId)
                if (id.isBlank()) return@forEach
                if (!rule.isActive) {
                    next.remove(id)
                } else {
                    next[id] = rule.copy(
                        ruleId = id,
                        updatedAt = if (rule.updatedAt > 0L) rule.updatedAt else nowMillis(),
                    )
                }
            }
            next
        }
    }

    override suspend fun replaceRules(rules: List<AutoBlockRule>) {
        val next = LinkedHashMap<String, AutoBlockRule>()
        rules.forEach { rule ->
            val id = normalizeGeneralRuleId(rule.ruleId)
            if (id.isNotBlank() && rule.isActive) {
                next[id] = rule.copy(
                    ruleId = id,
                    updatedAt = if (rule.updatedAt > 0L) rule.updatedAt else nowMillis(),
                )
            }
        }
        storedRules.value = next
    }

    override suspend fun getPackageState(app: AppKey): AutoBlockPackageState? = packageStates[app]

    override suspend fun getPackageStates(user: UserId): List<AutoBlockPackageState> = packageStates.values.filter { it.app.userId == user }

    override suspend fun upsertPackageStates(states: List<AutoBlockPackageState>) {
        states.forEach { packageStates[it.app] = it }
    }

    override suspend fun deletePackageState(app: AppKey) {
        packageStates.remove(app)
    }

    override suspend fun pruneMissingPackages(user: UserId, installedPackages: Set<String>) {
        packageStates.keys.removeIf { it.userId == user && it.packageName !in installedPackages }
    }
}
