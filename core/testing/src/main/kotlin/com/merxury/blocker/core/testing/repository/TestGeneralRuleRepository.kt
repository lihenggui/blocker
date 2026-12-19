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

package com.merxury.blocker.core.testing.repository

import com.merxury.blocker.core.data.repository.generalrule.GeneralRuleRepository
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.normalizeGeneralRuleId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull

/**
 * Rules held in memory and set with [sendRuleList]. While [readFailure] is set, reading the rules
 * fails with it, as a damaged catalog would. [catalogReads] counts the reads of every rule and
 * [catalogGate] holds them back.
 */
class TestGeneralRuleRepository : GeneralRuleRepository {
    /**
     * The backing hot flow for the list of rule for testing.
     */
    private val rulesFlow: MutableSharedFlow<List<GeneralRule>> =
        MutableSharedFlow(replay = 1, onBufferOverflow = DROP_OLDEST)

    /** When set, collecting [getGeneralRules] or [getGeneralRule] fails with it. */
    var readFailure: Throwable? = null

    /** How often [getGeneralRules] was collected. */
    var catalogReads = 0

    /** When set, [getGeneralRules] emits only once it completes, as a slow read of every rule would. */
    var catalogGate: CompletableDeferred<Unit>? = null

    override fun getGeneralRules(): Flow<List<GeneralRule>> = flow {
        catalogReads++
        readFailure?.let { throw it }
        catalogGate?.await()
        emitAll(rulesFlow)
    }

    override fun getGeneralRule(id: String): Flow<GeneralRule> = flow {
        val canonicalId = normalizeGeneralRuleId(id)
        readFailure?.let { throw it }
        emitAll(
            rulesFlow.mapNotNull { rules ->
                rules.find { normalizeGeneralRuleId(it.id) == canonicalId }
            },
        )
    }

    override fun searchGeneralRule(keyword: String): Flow<List<GeneralRule>> = rulesFlow.map { rules ->
        rules.filter { it.name.contains(keyword, ignoreCase = true) }
    }

    fun sendRuleList(ruleList: List<GeneralRule>) {
        this.rulesFlow.tryEmit(ruleList)
    }
}
