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

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface AutoRuleDao {
    @Query("SELECT * FROM auto_block_rule ORDER BY updated_at DESC, rule_id ASC")
    fun observeRules(): Flow<List<AutoBlockRuleEntity>>

    @Query("SELECT * FROM auto_block_rule ORDER BY rule_id ASC")
    suspend fun getRules(): List<AutoBlockRuleEntity>

    @Upsert
    suspend fun upsertRule(rule: AutoBlockRuleEntity)

    @Upsert
    suspend fun upsertRules(rules: List<AutoBlockRuleEntity>)

    @Query("DELETE FROM auto_block_rule WHERE rule_id = :ruleId")
    suspend fun deleteRule(ruleId: String)

    @Query("DELETE FROM auto_block_rule WHERE rule_id IN (:ruleIds)")
    suspend fun deleteRules(ruleIds: List<String>)

    @Query("DELETE FROM auto_block_rule")
    suspend fun clearRules()

    @Transaction
    suspend fun replaceRules(rules: List<AutoBlockRuleEntity>) {
        clearRules()
        if (rules.isNotEmpty()) {
            upsertRules(rules)
        }
    }

    @Transaction
    suspend fun applyRuleChanges(
        toUpsert: List<AutoBlockRuleEntity>,
        toDelete: List<String>,
    ) {
        if (toUpsert.isNotEmpty()) {
            upsertRules(toUpsert)
        }
        toDelete.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { chunk ->
            deleteRules(chunk)
        }
    }

    @Query(
        """
        SELECT * FROM auto_block_package_state
        WHERE package_name = :packageName AND user_id = :userId
        LIMIT 1
        """,
    )
    suspend fun getPackageState(packageName: String, userId: Int): AutoBlockPackageStateEntity?

    @Query("SELECT * FROM auto_block_package_state WHERE user_id = :userId")
    suspend fun getPackageStates(userId: Int): List<AutoBlockPackageStateEntity>

    @Upsert
    suspend fun upsertPackageStates(states: List<AutoBlockPackageStateEntity>)

    @Query("DELETE FROM auto_block_package_state WHERE package_name = :packageName AND user_id = :userId")
    suspend fun deletePackageState(packageName: String, userId: Int)

    @Query("DELETE FROM auto_block_package_state WHERE user_id = :userId AND package_name IN (:packages)")
    suspend fun deletePackageStates(userId: Int, packages: List<String>)

    @Transaction
    suspend fun prunePackages(userId: Int, stalePackages: List<String>) {
        stalePackages.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { chunk ->
            deletePackageStates(userId, chunk)
        }
    }

    companion object {
        private const val SQLITE_BIND_CHUNK_SIZE = 500
    }
}
