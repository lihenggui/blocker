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

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration

/** The file name of [AutoRuleDatabase]. */
internal const val AUTO_RULE_DATABASE_NAME = "auto_rule"

/**
 * User-configured automatic blocking rules and local per-installation evaluation baselines.
 *
 * This is user data that cannot be rebuilt from the system, so it is never opened with destructive
 * migration: a schema change bumps the version, commits the exported schema, adds its migration to
 * [AUTO_RULE_MIGRATIONS], and tests that stored rules survive it. Public so that repository tests
 * can open an in-memory instance; production code gets [AutoRuleDao] from Hilt.
 */
@Database(
    entities = [AutoBlockRuleEntity::class, AutoBlockPackageStateEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class AutoRuleDatabase : RoomDatabase() {
    abstract fun autoRuleDao(): AutoRuleDao
}

/** Every migration of [AutoRuleDatabase], oldest first. */
val AUTO_RULE_MIGRATIONS: Array<Migration> = emptyArray()
