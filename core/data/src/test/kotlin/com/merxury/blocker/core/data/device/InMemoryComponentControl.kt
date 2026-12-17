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

import com.merxury.blocker.core.control.ComponentControl
import com.merxury.blocker.core.control.ComponentControlPersistence
import com.merxury.blocker.core.control.PackageLocks
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ControlLayer
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ComponentOutcome
import com.merxury.blocker.core.model.control.ComponentWriteObserver
import com.merxury.blocker.core.model.control.ControlEvent
import com.merxury.blocker.core.model.control.ControlFailure
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.control.ControlRequest
import com.merxury.blocker.core.model.control.ControlResult
import com.merxury.blocker.core.model.ifw.IfwResult
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.system.ReadResult
import com.merxury.blocker.core.privileged.PrivilegedChannel
import com.merxury.core.ifw.IfwStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

/**
 * In-memory [ComponentControl] test double for `core:data` repository tests.
 *
 * Implements the public [ComponentControl] contract against [FakeSystem] and [IfwStore] under
 * [PackageLocks] so repository tests can verify [ComponentControlPersistence] and
 * [ComponentWriteObserver] interactions without reaching into `core:component-controller`
 * internals.
 */
internal class InMemoryComponentControl(
    private val channel: PrivilegedChannel,
    private val system: FakeSystem,
    private val store: IfwStore,
    private val locks: PackageLocks,
    private val beforeWrite: () -> Unit = {},
) : ComponentControl {

    override suspend fun state(
        app: AppKey,
        components: Collection<ComponentDeclaration>,
    ): Map<ComponentId, ControlState> {
        val ids = components.map { it.id }
        val pm = (system.pmSettings(app, ids) as? ReadResult.Success)?.value.orEmpty()
        val ifw = store.blocks(app.packageName, components, refresh = true)
        return ids.associateWith { id ->
            ControlState(pm[id] ?: PmSetting.UNKNOWN, ifw[id] ?: IfwBlock.UNKNOWN)
        }
    }

    override fun apply(
        request: ControlRequest,
        writeObserver: ComponentWriteObserver?,
        persistence: ComponentControlPersistence?,
        layersForComponent: (ComponentDeclaration) -> Set<ControlLayer>,
    ): Flow<ControlEvent> = flow {
        val distinct = request.components.distinctBy { it.id }
        if (distinct.isEmpty()) {
            emit(ControlEvent.Finished(0, 0, 0, 0))
            return@flow
        }
        val results = mutableListOf<ComponentOutcome>()
        distinct.groupBy { it.id.packageName }.forEach { (packageName, components) ->
            val app = AppKey(packageName, request.user)
            val done = locks.withLock(packageName) {
                applyPackage(app, request, components, writeObserver, persistence, layersForComponent)
            }
            results += done.outcomes
            emit(done)
        }
        emit(
            ControlEvent.Finished(
                achieved = results.count { it.result == ControlResult.ACHIEVED },
                partial = results.count { it.result == ControlResult.PARTIAL },
                failed = results.count { it.result == ControlResult.FAILED },
                skipped = results.count { it.result == ControlResult.SKIPPED },
            ),
        )
    }

    private suspend fun applyPackage(
        app: AppKey,
        request: ControlRequest,
        components: List<ComponentDeclaration>,
        writeObserver: ComponentWriteObserver?,
        persistence: ComponentControlPersistence?,
        layersForComponent: (ComponentDeclaration) -> Set<ControlLayer>,
    ): ControlEvent.PackageDone {
        val pmOnly = request.layers == setOf(ControlLayer.PACKAGE_MANAGER)
        persistence?.beforePackageRead(app)
        val before = state(app, components)
        val layers = components.associate { it.id to layersForComponent(it) }
        val failures = mutableMapOf<ComponentId, MutableMap<ControlLayer, ControlFailure>>()
        val skippedByGuard = mutableSetOf<ComponentId>()
        val skippedRestore = mutableSetOf<ComponentId>()
        val skippedExternalChange = mutableSetOf<ComponentId>()

        writeObserver?.onPmRead(before.mapValues { it.value.pm })

        val pmRequestedIds = components.filter { ControlLayer.PACKAGE_MANAGER in layers.getValue(it.id) }.mapTo(mutableSetOf()) { it.id }
        if (pmOnly && writeObserver != null && pmRequestedIds.isNotEmpty()) {
            skippedByGuard += pmRequestedIds - writeObserver.selectPmChanges(app, pmRequestedIds)
        }
        val expectedPm = request.expectedPm
        if (expectedPm != null && request.goal != ControlGoal.BLOCK && writeObserver != null) {
            val remaining = pmRequestedIds - skippedByGuard
            if (remaining.isNotEmpty()) {
                skippedRestore += remaining - writeObserver.selectPmRestoreComponents(app, remaining)
            }
        }

        val pmChanges = components.mapNotNull { component ->
            val id = component.id
            if (id in skippedByGuard || id in skippedRestore) return@mapNotNull null
            if (ControlLayer.PACKAGE_MANAGER !in layers.getValue(id)) return@mapNotNull null
            val current = before.getValue(id).pm
            if (expectedPm != null && current != expectedPm) {
                if (request.goal == ControlGoal.BLOCK) {
                    skippedByGuard += id
                } else if (current == PmSetting.UNKNOWN) {
                    failures.getOrPut(id) { mutableMapOf() }[ControlLayer.PACKAGE_MANAGER] = ControlFailure.StateNotConfirmed
                } else {
                    skippedRestore += id
                }
                return@mapNotNull null
            }
            val target = pmTarget(request.goal, component, current) ?: return@mapNotNull null
            if (current == target) return@mapNotNull null
            id to target
        }

        val ifwChanges = components.mapNotNull { component ->
            if (ControlLayer.INTENT_FIREWALL !in layers.getValue(component.id)) return@mapNotNull null
            val desired = request.goal == ControlGoal.BLOCK
            val current = before.getValue(component.id).ifw
            val matches = (desired && current == IfwBlock.BLOCKED) || (!desired && current == IfwBlock.NOT_BLOCKED)
            if (matches) null else component to desired
        }.toMap()

        val alreadyDisabled = if (request.goal == ControlGoal.BLOCK) {
            before.keys.filterTo(mutableSetOf()) { id ->
                id !in skippedByGuard &&
                    ControlLayer.PACKAGE_MANAGER in layers.getValue(id) &&
                    before.getValue(id).pm == PmSetting.DISABLED
            }
        } else {
            emptySet()
        }

        fun buildDone(
            after: Map<ComponentId, ControlState>,
            sentPm: Boolean,
            writtenIfw: Set<ComponentId>,
        ): ControlEvent.PackageDone {
            val outcomes = components.map { component ->
                val id = component.id
                if (id in skippedByGuard) {
                    return@map ComponentOutcome(
                        ComponentKey(id, app.userId),
                        after.getValue(id),
                        ControlResult.SKIPPED,
                        mapOf(ControlLayer.PACKAGE_MANAGER to ControlFailure.StateNotConfirmed),
                    )
                }
                if (id in skippedRestore) {
                    return@map ComponentOutcome(ComponentKey(id, app.userId), after.getValue(id), ControlResult.ACHIEVED, emptyMap())
                }
                judgeOutcome(component, app.userId, request.goal, layers.getValue(id), after.getValue(id), failures[id].orEmpty())
            }
            val pmWrites = if (sentPm) {
                pmChanges.filter { (id, target) ->
                    id !in skippedByGuard &&
                        id !in skippedRestore &&
                        id !in skippedExternalChange &&
                        ControlLayer.PACKAGE_MANAGER !in failures[id].orEmpty() &&
                        after.getValue(id).pm == target
                }.mapTo(mutableSetOf()) { (id, _) -> id }
            } else {
                emptySet()
            }
            return ControlEvent.PackageDone(app.packageName, outcomes, pmWrites = pmWrites, ifwWrites = writtenIfw)
        }

        if (writeObserver?.canStart() == false) {
            return buildDone(before, sentPm = false, writtenIfw = emptySet()).also {
                persistence?.afterPackage(it, emptySet(), before)
            }
        }
        if (pmChanges.isEmpty() && ifwChanges.isEmpty()) {
            return buildDone(before, sentPm = false, writtenIfw = emptySet()).also {
                persistence?.afterPackage(it, alreadyDisabled, before)
            }
        }

        val identity = (channel.state.value as? ChannelState.Ready)?.identity
        val pmAbortedByIdentity = identity != null && pmChanges.isNotEmpty() && persistence?.canCommitPmWrite(app) == false
        val activePmChanges = if (pmAbortedByIdentity) {
            pmChanges.forEach { (id, _) ->
                if (pmOnly) {
                    skippedByGuard += id
                } else {
                    failures.getOrPut(id) { mutableMapOf() }[ControlLayer.PACKAGE_MANAGER] = ControlFailure.StateNotConfirmed
                }
            }
            emptyList()
        } else {
            pmChanges
        }

        return withContext(NonCancellable) {
            if (identity != null && activePmChanges.isNotEmpty() && request.goal == ControlGoal.BLOCK) {
                persistence?.beforePmBlock(app, activePmChanges.associate { (id, _) -> id to before.getValue(id).pm })
            }
            var pmIdentityIntact = true
            if (activePmChanges.isNotEmpty()) {
                if (identity == null) {
                    activePmChanges.forEach { (id, _) ->
                        failures.getOrPut(id) { mutableMapOf() }[ControlLayer.PACKAGE_MANAGER] = ControlFailure.ChannelUnavailable
                    }
                } else {
                    val liveIdentity = (channel.state.value as? ChannelState.Ready)?.identity
                    val canCommit = (persistence?.canCommitPmWrite(app) ?: true) &&
                        (writeObserver?.canCommitPmWrite(app, liveIdentity) ?: true)
                    if (!canCommit) {
                        pmIdentityIntact = false
                        activePmChanges.forEach { (id, _) ->
                            if (pmOnly) {
                                skippedByGuard += id
                            } else {
                                failures.getOrPut(id) { mutableMapOf() }[ControlLayer.PACKAGE_MANAGER] = ControlFailure.StateNotConfirmed
                            }
                        }
                    } else {
                        val writtenIds = mutableListOf<ComponentId>()
                        for ((id, target) in activePmChanges) {
                            val live = system.settings[app.userId to id] ?: PmSetting.DEFAULT
                            val expected = expectedPm ?: before.getValue(id).pm
                            when {
                                live == expected -> {
                                    beforeWrite()
                                    system.settings[app.userId to id] = target
                                    writtenIds += id
                                }

                                live == target -> skippedExternalChange += id

                                request.goal == ControlGoal.BLOCK && expectedPm != null -> skippedByGuard += id

                                else -> skippedExternalChange += id
                            }
                        }
                        if (writtenIds.isNotEmpty()) writeObserver?.onWrite(writtenIds)
                    }
                }
            }

            val writtenIfw = mutableSetOf<ComponentId>()
            if (ifwChanges.isNotEmpty()) {
                when (
                    val result = store.setBlocked(app.packageName, ifwChanges) { ids ->
                        writtenIfw += ids
                        writeObserver?.onWrite(ids)
                    }
                ) {
                    is IfwResult.Success -> Unit

                    is IfwResult.Failure -> ifwChanges.keys.forEach { decl ->
                        failures.getOrPut(decl.id) { mutableMapOf() }[ControlLayer.INTENT_FIREWALL] = ControlFailure.WriteFailed(result.reason.toString())
                    }
                }
            }

            val after = state(app, components)
            buildDone(after, sentPm = activePmChanges.isNotEmpty(), writtenIfw = writtenIfw).also {
                persistence?.afterPackage(it, if (pmAbortedByIdentity || !pmIdentityIntact) emptySet() else alreadyDisabled, before)
            }
        }
    }

    private fun pmTarget(goal: ControlGoal, declaration: ComponentDeclaration, current: PmSetting): PmSetting? = when (goal) {
        ControlGoal.BLOCK -> PmSetting.DISABLED

        ControlGoal.ENABLE_EXPLICIT -> PmSetting.ENABLED

        ControlGoal.UNBLOCK -> if (current == PmSetting.DISABLED || current == PmSetting.UNKNOWN) PmSetting.DEFAULT else null

        ControlGoal.ENABLE -> when {
            current == PmSetting.ENABLED || (current == PmSetting.DEFAULT && declaration.enabledInManifest) -> null
            declaration.enabledInManifest -> PmSetting.DEFAULT
            else -> PmSetting.ENABLED
        }
    }

    private fun judgeOutcome(
        component: ComponentDeclaration,
        user: UserId,
        goal: ControlGoal,
        layers: Set<ControlLayer>,
        after: ControlState,
        layerFailures: Map<ControlLayer, ControlFailure>,
    ): ComponentOutcome {
        val missed = mutableMapOf<ControlLayer, ControlFailure>()
        if (ControlLayer.PACKAGE_MANAGER in layers) {
            val met = when (goal) {
                ControlGoal.BLOCK -> after.pm == PmSetting.DISABLED
                ControlGoal.ENABLE_EXPLICIT -> after.pm == PmSetting.ENABLED
                ControlGoal.UNBLOCK -> after.pm == PmSetting.DEFAULT || after.pm == PmSetting.ENABLED
                ControlGoal.ENABLE -> after.pm == PmSetting.ENABLED || (after.pm == PmSetting.DEFAULT && component.enabledInManifest)
            }
            if (!met) missed[ControlLayer.PACKAGE_MANAGER] = layerFailures[ControlLayer.PACKAGE_MANAGER] ?: ControlFailure.StateNotConfirmed
        }
        if (ControlLayer.INTENT_FIREWALL in layers) {
            val met = if (goal == ControlGoal.BLOCK) after.ifw == IfwBlock.BLOCKED else after.ifw == IfwBlock.NOT_BLOCKED
            if (!met) missed[ControlLayer.INTENT_FIREWALL] = layerFailures[ControlLayer.INTENT_FIREWALL] ?: ControlFailure.StateNotConfirmed
        }
        val result = when {
            missed.isEmpty() -> ControlResult.ACHIEVED
            missed.size < layers.size -> ControlResult.PARTIAL
            else -> ControlResult.FAILED
        }
        return ComponentOutcome(ComponentKey(component.id, user), after, result, missed)
    }
}
