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

package com.merxury.blocker.core.database.autorule

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import com.merxury.blocker.core.model.autorule.AutoBlockPackageState
import com.merxury.blocker.core.model.autorule.AutoBlockRule
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.data.normalizeGeneralRuleId
import kotlinx.serialization.json.Json

/**
 * One user-configured automatic blocking rule. Exportable across devices.
 */
@Entity(tableName = "auto_block_rule")
data class AutoBlockRuleEntity(
    @PrimaryKey
    @ColumnInfo(name = "rule_id")
    val ruleId: String,
    @ColumnInfo(name = "block_components")
    val blockComponents: Boolean,
    @ColumnInfo(name = "block_init")
    val blockInit: Boolean,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,
)

/**
 * Local per-installation evaluation baseline so Blocker applies each automatic rule once per
 * installation (including newly added SDKs on app updates) without overriding manual resets.
 */
@Entity(
    tableName = "auto_block_package_state",
    primaryKeys = ["package_name", "user_id"],
)
data class AutoBlockPackageStateEntity(
    @ColumnInfo(name = "package_name")
    val packageName: String,
    @ColumnInfo(name = "user_id")
    val userId: Int,
    @ColumnInfo(name = "first_install_time")
    val firstInstallTime: Long,
    @ColumnInfo(name = "last_update_time")
    val lastUpdateTime: Long,
    @ColumnInfo(name = "version_code")
    val versionCode: Long,
    @ColumnInfo(name = "applied_rule_ids")
    val appliedRuleIds: String,
    @ColumnInfo(name = "applied_init_rule_ids")
    val appliedInitRuleIds: String,
    @ColumnInfo(name = "evaluated_at")
    val evaluatedAt: Long,
)

fun AutoBlockRuleEntity.asExternalModel(): AutoBlockRule = AutoBlockRule(
    ruleId = normalizeGeneralRuleId(ruleId),
    blockComponents = blockComponents,
    blockInit = blockInit,
    updatedAt = updatedAt,
)

fun AutoBlockRule.asEntity(): AutoBlockRuleEntity = AutoBlockRuleEntity(
    ruleId = normalizeGeneralRuleId(ruleId),
    blockComponents = blockComponents,
    blockInit = blockInit,
    updatedAt = updatedAt,
)

fun AutoBlockPackageStateEntity.asExternalModel(): AutoBlockPackageState = AutoBlockPackageState(
    app = AppKey(packageName, UserId(userId)),
    firstInstallTime = firstInstallTime,
    lastUpdateTime = lastUpdateTime,
    versionCode = versionCode,
    appliedRuleIds = decodeRuleIds(appliedRuleIds),
    appliedInitRuleIds = decodeRuleIds(appliedInitRuleIds),
    evaluatedAt = evaluatedAt,
)

fun AutoBlockPackageState.asEntity(): AutoBlockPackageStateEntity = AutoBlockPackageStateEntity(
    packageName = app.packageName,
    userId = app.userId.value,
    firstInstallTime = firstInstallTime,
    lastUpdateTime = lastUpdateTime,
    versionCode = versionCode,
    appliedRuleIds = encodeRuleIds(appliedRuleIds),
    appliedInitRuleIds = encodeRuleIds(appliedInitRuleIds),
    evaluatedAt = evaluatedAt,
)

private fun encodeRuleIds(ids: Set<String>): String = Json.encodeToString(ids.map(::normalizeGeneralRuleId).distinct().sorted())

private fun decodeRuleIds(raw: String): Set<String> {
    if (raw.isBlank()) return emptySet()
    return runCatching {
        Json.decodeFromString<List<String>>(raw)
            .map(::normalizeGeneralRuleId)
            .filter(String::isNotBlank)
            .toSet()
    }.getOrDefault(emptySet())
}
