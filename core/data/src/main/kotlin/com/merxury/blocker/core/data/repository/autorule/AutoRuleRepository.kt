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

import com.merxury.blocker.core.model.autorule.AutoBlockPackageState
import com.merxury.blocker.core.model.autorule.AutoBlockRule
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import kotlinx.coroutines.flow.Flow

/** Persists user-configured automatic SDK blocking rules and per-installation evaluation baselines. */
interface AutoRuleRepository {
    val rules: Flow<List<AutoBlockRule>>

    suspend fun getRules(): List<AutoBlockRule>

    /** Saves [ruleId]'s automatic blocking flags, deleting the row when both are false. */
    suspend fun setRule(ruleId: String, blockComponents: Boolean, blockInit: Boolean)

    /** Applies multiple rule updates atomically, deleting any entry where both flags are false. */
    suspend fun setRules(rules: List<AutoBlockRule>)

    /** Replaces all configured automatic rules with [rules] (inactive entries are dropped). */
    suspend fun replaceRules(rules: List<AutoBlockRule>)

    suspend fun getPackageState(app: AppKey): AutoBlockPackageState?

    suspend fun getPackageStates(user: UserId): List<AutoBlockPackageState>

    suspend fun upsertPackageStates(states: List<AutoBlockPackageState>)

    suspend fun deletePackageState(app: AppKey)

    /** Drops stored baselines for packages no longer installed for [user]. */
    suspend fun pruneMissingPackages(user: UserId, installedPackages: Set<String>)
}
