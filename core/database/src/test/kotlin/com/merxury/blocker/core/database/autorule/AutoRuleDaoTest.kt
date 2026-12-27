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

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.autorule.AutoBlockPackageState
import com.merxury.blocker.core.model.autorule.AutoBlockRule
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AutoRuleDaoTest {
    private lateinit var database: AutoRuleDatabase
    private lateinit var dao: AutoRuleDao

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, AutoRuleDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = database.autoRuleDao()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun givenRulesUpserted_whenObservedAndReplaced_thenOrderAndReplacementAreAccurate() = runTest {
        val first = AutoBlockRule("46", blockComponents = true, blockInit = false, updatedAt = 100L)
        val second = AutoBlockRule("com.bytedance.pangle", blockComponents = true, blockInit = true, updatedAt = 200L)

        dao.upsertRules(listOf(first.asEntity(), second.asEntity()))

        val observed = dao.observeRules().first().map { it.asExternalModel() }
        assertThat(observed.map { it.ruleId }).containsExactly("com.bytedance.pangle", "rule-46").inOrder()

        dao.replaceRules(listOf(first.asEntity()))
        val afterReplace = dao.getRules().map { it.asExternalModel() }
        assertThat(afterReplace).containsExactly(first.copy(ruleId = "rule-46"))
    }

    @Test
    fun givenPackageStates_whenPruned_thenOnlyMissingPackagesAreRemoved() = runTest {
        val appA = AppKey("com.example.a", UserId.SYSTEM)
        val appB = AppKey("com.example.b", UserId.SYSTEM)
        val stateA = AutoBlockPackageState(
            app = appA,
            firstInstallTime = 1_000L,
            lastUpdateTime = 2_000L,
            versionCode = 10L,
            appliedRuleIds = setOf("com.bytedance.pangle", "46"),
            appliedInitRuleIds = setOf("com.bytedance.pangle"),
            evaluatedAt = 3_000L,
        )
        val stateB = stateA.copy(app = appB, appliedRuleIds = emptySet(), appliedInitRuleIds = emptySet())

        dao.upsertPackageStates(listOf(stateA.asEntity(), stateB.asEntity()))
        dao.prunePackages(UserId.SYSTEM.value, listOf(appB.packageName))

        val loadedA = dao.getPackageState(appA.packageName, UserId.SYSTEM.value)?.asExternalModel()
        val loadedB = dao.getPackageState(appB.packageName, UserId.SYSTEM.value)
        assertThat(loadedA?.appliedRuleIds).containsExactly("com.bytedance.pangle", "rule-46")
        assertThat(loadedA?.appliedInitRuleIds).containsExactly("com.bytedance.pangle")
        assertThat(loadedB).isNull()
    }
}
