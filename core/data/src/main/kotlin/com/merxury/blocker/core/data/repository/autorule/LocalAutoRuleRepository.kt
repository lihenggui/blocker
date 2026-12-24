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

package com.merxury.blocker.core.data.repository.autorule

import com.merxury.blocker.core.database.autorule.AutoBlockRuleEntity
import com.merxury.blocker.core.database.autorule.AutoRuleDao
import com.merxury.blocker.core.database.autorule.asEntity
import com.merxury.blocker.core.database.autorule.asExternalModel
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.model.autorule.AutoBlockPackageState
import com.merxury.blocker.core.model.autorule.AutoBlockRule
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.data.normalizeGeneralRuleId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class LocalAutoRuleRepository internal constructor(
    private val dao: AutoRuleDao,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowMillis: () -> Long,
) : AutoRuleRepository {
    @Inject
    constructor(
        dao: AutoRuleDao,
        @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    ) : this(dao, ioDispatcher, System::currentTimeMillis)

    override val rules: Flow<List<AutoBlockRule>> = dao.observeRules()
        .map { entities -> entities.map { it.asExternalModel() } }
        .flowOn(ioDispatcher)

    override suspend fun getRules(): List<AutoBlockRule> = withContext(ioDispatcher) {
        dao.getRules().map { it.asExternalModel() }
    }

    override suspend fun setRule(ruleId: String, blockComponents: Boolean, blockInit: Boolean) {
        val canonicalId = normalizeGeneralRuleId(ruleId)
        if (canonicalId.isBlank()) return
        withContext(ioDispatcher) {
            if (!blockComponents && !blockInit) {
                dao.deleteRule(canonicalId)
            } else {
                dao.upsertRule(
                    AutoBlockRuleEntity(
                        ruleId = canonicalId,
                        blockComponents = blockComponents,
                        blockInit = blockInit,
                        updatedAt = nowMillis(),
                    ),
                )
            }
        }
    }

    override suspend fun setRules(rules: List<AutoBlockRule>) {
        if (rules.isEmpty()) return
        withContext(ioDispatcher) {
            val timestamp = nowMillis()
            val normalized = LinkedHashMap<String, AutoBlockRule>()
            rules.forEach { rule ->
                val id = normalizeGeneralRuleId(rule.ruleId)
                if (id.isNotBlank()) {
                    normalized[id] = rule.copy(
                        ruleId = id,
                        updatedAt = if (rule.updatedAt > 0L) rule.updatedAt else timestamp,
                    )
                }
            }
            val (active, inactive) = normalized.values.partition { it.isActive }
            dao.applyRuleChanges(
                toUpsert = active.map { it.asEntity() },
                toDelete = inactive.map { it.ruleId },
            )
        }
    }

    override suspend fun replaceRules(rules: List<AutoBlockRule>) {
        withContext(ioDispatcher) {
            val timestamp = nowMillis()
            val normalized = LinkedHashMap<String, AutoBlockRuleEntity>()
            rules.forEach { rule ->
                val id = normalizeGeneralRuleId(rule.ruleId)
                if (id.isNotBlank() && rule.isActive) {
                    normalized[id] = AutoBlockRuleEntity(
                        ruleId = id,
                        blockComponents = rule.blockComponents,
                        blockInit = rule.blockInit,
                        updatedAt = if (rule.updatedAt > 0L) rule.updatedAt else timestamp,
                    )
                }
            }
            dao.replaceRules(normalized.values.toList())
        }
    }

    override suspend fun getPackageState(app: AppKey): AutoBlockPackageState? = withContext(ioDispatcher) {
        dao.getPackageState(app.packageName, app.userId.value)?.asExternalModel()
    }

    override suspend fun getPackageStates(user: UserId): List<AutoBlockPackageState> = withContext(ioDispatcher) {
        dao.getPackageStates(user.value).map { it.asExternalModel() }
    }

    override suspend fun upsertPackageStates(states: List<AutoBlockPackageState>) {
        if (states.isEmpty()) return
        withContext(ioDispatcher) {
            dao.upsertPackageStates(states.map { it.asEntity() })
        }
    }

    override suspend fun deletePackageState(app: AppKey) {
        withContext(ioDispatcher) {
            dao.deletePackageState(app.packageName, app.userId.value)
        }
    }

    override suspend fun pruneMissingPackages(user: UserId, installedPackages: Set<String>) {
        withContext(ioDispatcher) {
            val existing = dao.getPackageStates(user.value).map { it.packageName }
            val stale = existing.filterNot { it in installedPackages }
            if (stale.isNotEmpty()) {
                dao.prunePackages(user.value, stale)
            }
        }
    }
}
