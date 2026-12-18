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

package com.merxury.blocker.core.data.history

import com.merxury.blocker.core.data.device.LocalComponentStatusRepository
import com.merxury.blocker.core.data.device.SyncAdapterRepository
import com.merxury.blocker.core.database.history.OperationHistoryDao
import com.merxury.blocker.core.database.history.asExternalModel
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ControlLayer
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.control.ComponentWriteObserver
import com.merxury.blocker.core.model.control.ControlEvent
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.history.OperationEntry
import com.merxury.blocker.core.model.history.OperationSource
import com.merxury.blocker.core.model.history.UndoResult
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.model.system.ReadResult
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Instant

@Singleton
internal class LocalOperationHistoryRepository @Inject constructor(
    private val history: OperationHistoryDao,
    private val components: LocalComponentStatusRepository,
    private val recorder: OperationRecorder,
    private val adapters: SyncAdapterRepository,
) : OperationHistoryRepository {
    private val undoLock = Mutex()

    override fun observeOperations() = history.observeOperations().map { operations ->
        operations.filter { it.entryCount > 0 || it.source == OperationSource.UNDO }.map { it.asExternalModel() }
    }

    override suspend fun getEntries(operationId: Long) = history.getEntries(operationId).map { it.asExternalModel() }

    override suspend fun undoOperation(id: Long): UndoResult = undoLock.withLock {
        val original = history.observeOperations().first().find { it.id == id }
        if (original == null || original.source == OperationSource.UNDO || original.undoneByOperationId != null) return@withLock EmptyResult
        undo(getEntries(id), ref = id.toString())
    }

    override suspend fun undoSince(since: Instant): UndoResult = undoLock.withLock {
        undo(history.getEntriesSince(since).map { it.asExternalModel() }, ref = null)
    }

    private suspend fun undo(entries: List<OperationEntry>, ref: String?): UndoResult {
        if (entries.isEmpty()) return EmptyResult
        // IFW is device-wide: an uncertain IFW write under one user taints that component for every user in the range.
        val uncertainIfwIds = entries.filter { it.ifwUncertain }.mapTo(mutableSetOf()) { it.key.id }
        val targets = entries.groupBy { it.key }.mapValues { (key, changes) ->
            val merged = mergeUndoTarget(changes)
            if (key.id in uncertainIfwIds && (merged.before.ifw != merged.after.ifw || merged.ifwUnresolved)) {
                merged.copy(ifwUnresolved = true)
            } else {
                merged
            }
        }
        val plans = targets.entries.groupBy { (key, _) -> AppKey(key.id.packageName, key.userId) }.flatMap { (app, changes) ->
            planApp(app, changes)
        }
        return recorder.withOperation(OperationSource.UNDO, ref) { operation ->
            val recording = operation as OperationScope.Recording
            val outcomes = restore(plans, recording)
            if (outcomes.values.any { it.complete }) {
                val undoId = recording.ensureHeader()
                val completed = entries.groupBy { it.operationId }.filterValues { changes ->
                    changes.all { outcomes.getValue(it.key).complete }
                }
                history.markUndone(completed.keys.toList(), undoId)
            }
            val counts = outcomes.values.groupingBy { it }.eachCount()
            UndoResult(
                restored = counts[UndoOutcome.RESTORED] ?: 0,
                alreadyAtTarget = counts[UndoOutcome.ALREADY_AT_TARGET] ?: 0,
                skipped = counts[UndoOutcome.SKIPPED] ?: 0,
                failed = counts[UndoOutcome.FAILED] ?: 0,
            )
        }
    }

    private suspend fun planApp(app: AppKey, changes: List<Map.Entry<ComponentKey, UndoTarget>>): List<ComponentUndoPlan> {
        val failure = (components.refresh(app) as? ReadResult.Failure)?.reason
        // An explicit refresh keeps cached declarations when it cannot read the manifest.
        if (failure is ReadFailure.PackageNotFound || failure is ReadFailure.ManifestUnreadable || failure is ReadFailure.UserNotReachable) {
            return changes.map { (key, _) -> ComponentUndoPlan.skipped(key) }
        }
        val current = components.components(app).first().associateBy { it.declaration.id }
        val wakeCandidates = changes.mapNotNullTo(mutableSetOf()) { (key, target) ->
            key.id.takeIf { target.before.pm != target.after.pm && current[it]?.state?.pm == PmSetting.DISABLED }
        }
        val wakeOwned = components.claimedWakePmBlocks(app.userId, wakeCandidates).toSet()
        val needsInstallStamp = changes.any { (_, target) -> target.before.pm != target.after.pm }
        val liveStamp = if (needsInstallStamp) components.currentInstallationStamp(app) else null
        val needsClaimCheck = changes.any { (key, target) ->
            target.before.pm == PmSetting.DISABLED && target.after.pm != PmSetting.DISABLED && current[key.id]?.state?.pm == PmSetting.DISABLED
        }
        val pmRecords = if (needsClaimCheck) componentsByApp(app) else emptyMap()
        return changes.map { (key, target) ->
            val status = current[key.id]
            val hasUnconfirmedClaim = target.before.pm == PmSetting.DISABLED &&
                status?.state?.pm == PmSetting.DISABLED &&
                pmRecords[key.id]?.let { !it.isConfirmedOrLegacy } == true
            val pmInstallVerified = !hasUnconfirmedClaim &&
                (
                    target.before.pm == target.after.pm ||
                        (target.installationStamp != null && liveStamp != null && liveStamp == target.installationStamp)
                    )
            if (status == null) ComponentUndoPlan.skipped(key) else target.plan(key, status, key.id in wakeOwned, pmInstallVerified)
        }
    }

    private suspend fun restore(plans: List<ComponentUndoPlan>, operation: OperationScope.Recording): Map<ComponentKey, UndoOutcome> {
        val outcomes = plans.associate { it.key to it.outcome }.toMutableMap()
        val requests = mutableMapOf<UndoRequest, MutableList<ComponentDeclaration>>()
        val changedIfw = mutableMapOf<ComponentId, IfwBlock>()
        val uncertainIfw = mutableSetOf<ComponentId>()
        // Undoing an unblock can restore a dangerous rule. Skip both layers of that entry.
        val sync = if (plans.any { it.ifwTarget == IfwBlock.BLOCKED }) adapters.syncAdapters() else emptySet()
        for (plan in plans) {
            val declaration = plan.declaration ?: continue
            val protectedService = declaration.type == ComponentType.SERVICE && (sync == null || plan.key.id in sync)
            if (protectedService && plan.requests.any { it.layer == ControlLayer.INTENT_FIREWALL && it.goal == ControlGoal.BLOCK }) {
                outcomes[plan.key] = UndoOutcome.SKIPPED
                continue
            }
            for (request in plan.requests) {
                requests.getOrPut(request) { mutableListOf() }.add(declaration)
            }
        }
        val expectedTokens = plans.mapNotNull { plan -> plan.pmClaimToken?.let { plan.key to it } }.toMap()
        val expectedStamps = plans.mapNotNull { plan -> plan.installationStamp?.let { plan.key to it } }.toMap()
        for ((request, declarations) in requests) {
            val pending = declarations.mapTo(mutableSetOf()) { ComponentKey(it.id, request.user) }
            val pmClaimGuard = if (request.layer == ControlLayer.PACKAGE_MANAGER) {
                object : ComponentWriteObserver {
                    override suspend fun selectPmChanges(app: AppKey, components: Set<ComponentId>): Set<ComponentId> {
                        val records = if (request.expectedPm == PmSetting.DISABLED) componentsByApp(app) else emptyMap()
                        val liveStamp = this@LocalOperationHistoryRepository.components.currentInstallationStamp(app)
                        return components.filterTo(mutableSetOf()) { id ->
                            val key = ComponentKey(id, app.userId)
                            // Fail closed: cannot undo a PM change unless the entry proves it
                            // belongs to the currently installed instance of the package.
                            val expectedStamp = expectedStamps[key] ?: return@filterTo false
                            if (liveStamp == null || liveStamp != expectedStamp) return@filterTo false
                            if (request.expectedPm == PmSetting.DISABLED) {
                                val record = records[id]
                                val expected = expectedTokens[key]
                                if (expected != null) {
                                    if (record?.confirmedToken != expected) return@filterTo false
                                } else if (record != null) {
                                    // A legacy (tokenless) history entry must never undo a newer v2
                                    // confirmed claim or an unconfirmed prepared write.
                                    if (record.confirmedToken != null || !record.isConfirmedOrLegacy) return@filterTo false
                                }
                                val recordedStamp = record?.installationStamp
                                if (recordedStamp != null && liveStamp != recordedStamp) return@filterTo false
                            }
                            true
                        }
                    }

                    override fun canStart() = true

                    override fun onWrite(components: Collection<ComponentId>) = Unit
                }
            } else {
                null
            }
            components.restore(request.controlRequest(declarations), operation, pmClaimGuard).collect { event ->
                if (event is ControlEvent.PackageDone) {
                    val claimsAfter = if (request.layer == ControlLayer.PACKAGE_MANAGER && request.goal == ControlGoal.BLOCK) {
                        componentsByApp(AppKey(event.packageName, request.user))
                    } else {
                        emptyMap()
                    }
                    for (outcome in event.outcomes) {
                        if (pending.remove(outcome.key)) {
                            val written = when (request.layer) {
                                ControlLayer.PACKAGE_MANAGER -> outcome.key.id in event.pmWrites
                                ControlLayer.INTENT_FIREWALL -> operation.wroteIfw(outcome.key)
                            }
                            val uncertain = when (request.layer) {
                                ControlLayer.PACKAGE_MANAGER ->
                                    outcome.key.id in event.pmUncertainWrites ||
                                        (request.goal == ControlGoal.BLOCK && written && claimsAfter[outcome.key.id]?.isConfirmedOrLegacy != true)

                                ControlLayer.INTENT_FIREWALL -> outcome.key.id in event.ifwUncertainWrites
                            }
                            if (request.layer == ControlLayer.INTENT_FIREWALL && uncertain) uncertainIfw += outcome.key.id
                            if (request.layer == ControlLayer.INTENT_FIREWALL && written) changedIfw[outcome.key.id] = outcome.state.ifw
                            val result = request.outcome(outcome, written, uncertain)
                            outcomes[outcome.key] = maxOf(outcomes.getValue(outcome.key), result)
                        }
                    }
                }
            }
            pending.forEach { outcomes[it] = UndoOutcome.FAILED }
        }
        // IFW is device-wide. A write for one user can move another user's component off its target.
        plans.forEach { plan ->
            val target = plan.ifwTarget
            if (target != null && plan.key.id in uncertainIfw) {
                outcomes[plan.key] = maxOf(outcomes.getValue(plan.key), UndoOutcome.FAILED)
            } else {
                val current = changedIfw[plan.key.id]
                if (target != null && current != null && current != target) {
                    outcomes[plan.key] = maxOf(outcomes.getValue(plan.key), UndoOutcome.SKIPPED)
                }
            }
        }
        return outcomes
    }

    private suspend fun componentsByApp(app: AppKey) = components.pmBlockRecordsFor(app).associateBy { ComponentId(it.packageName, it.className) }

    private fun mergeUndoTarget(changes: List<OperationEntry>): UndoTarget {
        if (changes.size == 1) {
            val single = changes.single()
            val pmToken = single.pmClaimToken.takeIf { !single.pmUncertain && single.before.pm != single.after.pm && single.after.pm == PmSetting.DISABLED }
            val pmStamp = single.installationStamp.takeIf { !single.pmUncertain && single.before.pm != single.after.pm }
            return UndoTarget(
                before = single.before,
                after = single.after,
                pmClaimToken = pmToken,
                installationStamp = pmStamp,
                pmUnresolved = single.pmUncertain,
                ifwUnresolved = single.ifwUncertain,
            )
        }
        val concretePmChanges = changes.filter { !it.pmUncertain && it.before.pm != it.after.pm && it.after.pm != PmSetting.UNKNOWN }
        val lastConcretePmIndex = changes.indexOfLast { !it.pmUncertain && it.before.pm != it.after.pm && it.after.pm != PmSetting.UNKNOWN }
        val hasUncertainPm = changes.any { it.pmUncertain } || changes.withIndex().any { (index, entry) ->
            index > lastConcretePmIndex && entry.before.pm != entry.after.pm && entry.after.pm == PmSetting.UNKNOWN
        }
        val concreteIfwChanges = changes.filter { !it.ifwUncertain && it.before.ifw != it.after.ifw && it.after.ifw != IfwBlock.UNKNOWN }
        val lastConcreteIfwIndex = changes.indexOfLast { !it.ifwUncertain && it.before.ifw != it.after.ifw && it.after.ifw != IfwBlock.UNKNOWN }
        val hasUncertainIfw = changes.any { it.ifwUncertain } || changes.withIndex().any { (index, entry) ->
            index > lastConcreteIfwIndex && entry.before.ifw != entry.after.ifw && entry.after.ifw == IfwBlock.UNKNOWN
        }

        val pmStamps = concretePmChanges.mapNotNull { it.installationStamp }.distinct()
        val crossInstallPm = pmStamps.size > 1 ||
            (concretePmChanges.size > 1 && pmStamps.isNotEmpty() && concretePmChanges.any { it.installationStamp == null })

        val beforePm: PmSetting
        val afterPm: PmSetting
        when {
            crossInstallPm -> {
                beforePm = PmSetting.UNKNOWN
                afterPm = concretePmChanges.last().after.pm
            }

            hasUncertainPm -> {
                beforePm = concretePmChanges.firstOrNull()?.before?.pm
                    ?: changes.first { it.pmUncertain || it.before.pm != it.after.pm }.before.pm
                afterPm = PmSetting.UNKNOWN
            }

            concretePmChanges.isNotEmpty() -> {
                beforePm = concretePmChanges.first().before.pm
                afterPm = concretePmChanges.last().after.pm
            }

            else -> {
                beforePm = changes.first().before.pm
                afterPm = beforePm
            }
        }
        val beforeIfw: IfwBlock
        val afterIfw: IfwBlock
        when {
            hasUncertainIfw -> {
                beforeIfw = concreteIfwChanges.firstOrNull()?.before?.ifw
                    ?: changes.first { it.ifwUncertain || it.before.ifw != it.after.ifw }.before.ifw
                afterIfw = IfwBlock.UNKNOWN
            }

            concreteIfwChanges.isNotEmpty() -> {
                beforeIfw = concreteIfwChanges.first().before.ifw
                afterIfw = concreteIfwChanges.last().after.ifw
            }

            else -> {
                beforeIfw = changes.first().before.ifw
                afterIfw = beforeIfw
            }
        }
        val pmClaimToken = concretePmChanges.lastOrNull()?.pmClaimToken
            ?.takeIf { !crossInstallPm && !hasUncertainPm && beforePm != afterPm && afterPm == PmSetting.DISABLED }
        val installationStamp = pmStamps.singleOrNull()?.takeIf { !crossInstallPm && !hasUncertainPm && beforePm != afterPm }
        return UndoTarget(
            before = ControlState(pm = beforePm, ifw = beforeIfw),
            after = ControlState(pm = afterPm, ifw = afterIfw),
            pmClaimToken = pmClaimToken,
            installationStamp = installationStamp,
            pmUnresolved = crossInstallPm || hasUncertainPm,
            ifwUnresolved = hasUncertainIfw,
        )
    }

    private companion object {
        val EmptyResult = UndoResult(restored = 0, alreadyAtTarget = 0, skipped = 0, failed = 0)
    }
}
