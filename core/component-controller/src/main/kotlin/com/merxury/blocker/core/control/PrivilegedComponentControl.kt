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

package com.merxury.blocker.core.control

import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Build
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ControlLayer
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.control.ComponentOutcome
import com.merxury.blocker.core.model.control.ComponentWriteObserver
import com.merxury.blocker.core.model.control.ControlEvent
import com.merxury.blocker.core.model.control.ControlFailure
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.control.ControlRequest
import com.merxury.blocker.core.model.control.ControlResult
import com.merxury.blocker.core.model.ifw.IfwFailure
import com.merxury.blocker.core.model.ifw.IfwResult
import com.merxury.blocker.core.model.privileged.CallFailure
import com.merxury.blocker.core.model.privileged.CallResult
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.model.system.ReadResult
import com.merxury.blocker.core.privileged.PrivilegedChannel
import com.merxury.blocker.core.privileged.PrivilegedExecutor
import com.merxury.blocker.core.privileged.calls.ExpectedPmWriteStatus
import com.merxury.blocker.core.privileged.calls.SetComponentEnabledIfExpected
import com.merxury.blocker.core.privileged.calls.SetComponentEnabledSettings
import com.merxury.blocker.core.privileged.permissionPromptsAllowed
import com.merxury.blocker.core.system.SystemPackageReader
import com.merxury.core.ifw.IfwStore
import com.merxury.core.ifw.isPackageRuleFileName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** What went wrong per component and layer while changing one package. */
private typealias Failures = MutableMap<ComponentId, MutableMap<ControlLayer, ControlFailure>>

/**
 * [ComponentControl] over the privileged channel, the system reader and the Intent Firewall
 * store. Each package is changed under its lock in [locks], which every request and the wake
 * feature share.
 */
@Singleton
internal class PrivilegedComponentControl @Inject constructor(
    private val channel: PrivilegedChannel,
    private val executor: PrivilegedExecutor,
    private val reader: SystemPackageReader,
    private val ifwStore: IfwStore,
    private val locks: PackageLocks,
) : ComponentControl {

    override suspend fun state(app: AppKey, components: Collection<ComponentDeclaration>): Map<ComponentId, ControlState> = readState(app, components.distinctBy { it.id })

    override fun apply(
        request: ControlRequest,
        writeObserver: ComponentWriteObserver?,
        persistence: ComponentControlPersistence?,
        layersForComponent: (ComponentDeclaration) -> Set<ControlLayer>,
    ): Flow<ControlEvent> = flow {
        val packages = request.components.distinctBy { it.id }.groupBy { it.id.packageName }
        if (packages.isNotEmpty() && channel.state.value !is ChannelState.Ready && permissionPromptsAllowed()) {
            Timber.i("Connect the privileged channel to ${request.goal} components")
            channel.connect()
        }
        val results = mutableListOf<ControlResult>()
        packages.forEach { (packageName, components) ->
            currentCoroutineContext().ensureActive()
            val app = AppKey(packageName, request.user)
            val event = locks.withLock(packageName) {
                controlPackage(app, components, request, writeObserver, persistence, layersForComponent)
            }
            results += event.outcomes.map { it.result }
            emit(event)
        }
        emit(
            ControlEvent.Finished(
                achieved = results.count { it == ControlResult.ACHIEVED },
                partial = results.count { it == ControlResult.PARTIAL },
                failed = results.count { it == ControlResult.FAILED },
                skipped = results.count { it == ControlResult.SKIPPED },
            ),
        )
    }

    /**
     * Reads, changes what is needed and reads back the components of one package; call it under
     * the package's lock. Once a change is sent, the rest runs even if the caller is cancelled.
     */
    private suspend fun controlPackage(
        app: AppKey,
        components: List<ComponentDeclaration>,
        request: ControlRequest,
        writeObserver: ComponentWriteObserver?,
        persistence: ComponentControlPersistence?,
        layersForComponent: (ComponentDeclaration) -> Set<ControlLayer>,
    ): ControlEvent.PackageDone {
        val identity = (executor.checkedState() as? ChannelState.Ready)?.identity
        val failures: Failures = mutableMapOf()
        val blockingFirewallProtected = request.goal == ControlGoal.BLOCK && !ifwStore.allowsBlocking(app.packageName)
        val layers = components.associate { component ->
            val requested = layersForComponent(component).reachableBy(request.goal, identity)
            if (blockingFirewallProtected && ControlLayer.INTENT_FIREWALL in requested) {
                failures.addIfAbsent(component.id, ControlLayer.INTENT_FIREWALL, ControlFailure.FirewallProtectedComponent)
            }
            component.id to requested
        }
        var pmReadFailure: ReadFailure? = null
        persistence?.beforePackageRead(app)
        val before = readState(app, components) { pmReadFailure = it }
        writeObserver?.onPmRead(before.mapValues { it.value.pm })
        val expectedPm = request.expectedPm
        val skippedRestore = mutableSetOf<ComponentId>()
        val skippedByGuard = mutableSetOf<ComponentId>()
        val skippedExternalChange = mutableSetOf<ComponentId>()
        val attemptedPmWrites = mutableSetOf<ComponentId>()
        val attemptedIfwWrites = mutableSetOf<ComponentId>()
        if (writeObserver != null && request.layers == setOf(ControlLayer.PACKAGE_MANAGER)) {
            skippedByGuard += before.keys - writeObserver.selectPmChanges(app, before.keys)
        }
        if (expectedPm != null && request.goal != ControlGoal.BLOCK && writeObserver != null) {
            val remaining = before.keys - skippedByGuard
            skippedRestore += remaining - writeObserver.selectPmRestoreComponents(app, remaining)
        }
        val pmChanges = components.mapNotNull { component ->
            val id = component.id
            val current = before.getValue(id).pm
            if (id in skippedByGuard || id in skippedRestore) return@mapNotNull null
            if (expectedPm != null && current != expectedPm) {
                if (request.goal == ControlGoal.BLOCK) {
                    skippedByGuard += id
                } else if (current == PmSetting.UNKNOWN) {
                    failures.addIfAbsent(id, ControlLayer.PACKAGE_MANAGER, ControlFailure.StateNotConfirmed)
                } else {
                    skippedRestore += id
                }
                return@mapNotNull null
            }
            val change = component.pmChange(request.goal, layers.getValue(id), current) ?: return@mapNotNull null
            if (change == PmSetting.DISABLED && current == PmSetting.UNKNOWN) {
                val failure = when (val readFailure = pmReadFailure) {
                    is ReadFailure.PackageNotFound -> ControlFailure.TargetNotFound(readFailure.toString())

                    is ReadFailure.UserNotReachable -> ControlFailure.ChannelUnavailable

                    ReadFailure.ChannelUnavailable ->
                        if (identity == null) ControlFailure.ChannelUnavailable else ControlFailure.StateNotConfirmed

                    else -> ControlFailure.StateNotConfirmed
                }
                failures.addIfAbsent(id, ControlLayer.PACKAGE_MANAGER, failure)
                null
            } else {
                id to change
            }
        }
        val ifwChanges = components.mapNotNull { component ->
            ifwChange(request.goal, layers.getValue(component.id))?.takeUnless { blockingFirewallProtected }?.let { component to it }
        }.toMap()
        val hasChanges = pmChanges.isNotEmpty() || ifwChanges.isNotEmpty()
        val identityAtWrite = if (hasChanges) (executor.checkedState() as? ChannelState.Ready)?.identity else null
        val alreadyDisabled = if (request.goal == ControlGoal.BLOCK) {
            before.keys.filterTo(mutableSetOf()) { id ->
                id !in skippedByGuard &&
                    ControlLayer.PACKAGE_MANAGER in layers.getValue(id) &&
                    before.getValue(id).pm == PmSetting.DISABLED
            }
        } else {
            emptySet()
        }
        fun outcome(
            after: Map<ComponentId, ControlState>,
            sentPm: Boolean,
            writtenIfw: Set<ComponentId> = emptySet(),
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
                if (id in skippedRestore) return@map ComponentOutcome(ComponentKey(id, app.userId), after.getValue(id), ControlResult.ACHIEVED, emptyMap())
                judge(
                    component,
                    app.userId,
                    request.goal,
                    layers.getValue(id),
                    before.getValue(id),
                    after.getValue(id),
                    failures[id].orEmpty(),
                    blockingFirewallProtected,
                )
            }
            val pmWrites = if (sentPm) {
                pmChanges.filter { (id, setting) ->
                    id !in skippedByGuard &&
                        id !in skippedRestore &&
                        id !in skippedExternalChange &&
                        ControlLayer.PACKAGE_MANAGER !in failures[id].orEmpty() &&
                        after.getValue(id).pm == setting
                }.mapTo(mutableSetOf()) { (id, _) -> id }
            } else {
                emptySet()
            }
            val ifwWrites = writtenIfw.filterTo(mutableSetOf()) { id ->
                ControlLayer.INTENT_FIREWALL !in failures[id].orEmpty()
            }
            val pmUncertainWrites = attemptedPmWrites.filterTo(mutableSetOf()) { id ->
                id !in pmWrites &&
                    id !in skippedByGuard &&
                    id !in skippedRestore &&
                    id !in skippedExternalChange &&
                    when (failures[id]?.get(ControlLayer.PACKAGE_MANAGER)) {
                        ControlFailure.ChannelUnavailable,
                        is ControlFailure.SystemError,
                        -> true

                        null -> after.getValue(id).pm == PmSetting.UNKNOWN

                        else -> false
                    }
            }
            val ifwUncertainWrites = attemptedIfwWrites.filterTo(mutableSetOf()) { id ->
                id !in ifwWrites &&
                    when (failures[id]?.get(ControlLayer.INTENT_FIREWALL)) {
                        ControlFailure.ChannelUnavailable,
                        is ControlFailure.WriteFailed,
                        is ControlFailure.SystemError,
                        -> true

                        null -> after.getValue(id).ifw == IfwBlock.UNKNOWN

                        else -> false
                    }
            }
            return ControlEvent.PackageDone(app.packageName, outcomes, pmWrites, ifwWrites, pmUncertainWrites, ifwUncertainWrites)
        }
        if (writeObserver?.canStart() == false) {
            return outcome(before, sentPm = false).also { persistence?.afterPackage(it, emptySet(), before) }
        }
        if (!hasChanges) {
            return outcome(before, sentPm = false).also { persistence?.afterPackage(it, alreadyDisabled, before) }
        }
        val pmAbortedByIdentity = identityAtWrite != null && pmChanges.isNotEmpty() && persistence?.canCommitPmWrite(app) == false
        val activePmChanges = if (pmAbortedByIdentity) {
            pmChanges.forEach { (id, _) ->
                if (request.layers == setOf(ControlLayer.PACKAGE_MANAGER)) {
                    skippedByGuard += id
                } else {
                    failures.addIfAbsent(id, ControlLayer.PACKAGE_MANAGER, ControlFailure.StateNotConfirmed)
                }
            }
            emptyList()
        } else {
            pmChanges
        }
        if (activePmChanges.isEmpty() && ifwChanges.isEmpty()) {
            return outcome(before, sentPm = false).also { persistence?.afterPackage(it, emptySet(), before) }
        }
        currentCoroutineContext().ensureActive()
        Timber.i("${request.goal} ${components.size} components of $app: ${activePmChanges.size} PM and ${ifwChanges.size} IFW changes")
        return withContext(NonCancellable) {
            val onWrite = writeObserver?.let { it::onWrite }
            val writtenIfw = mutableSetOf<ComponentId>()
            val onIfwWrite: (Collection<ComponentId>) -> Unit = { ids ->
                writtenIfw += ids
                onWrite?.invoke(ids)
            }
            if (identityAtWrite != null && activePmChanges.isNotEmpty() && request.goal == ControlGoal.BLOCK) {
                persistence?.beforePmBlock(app, activePmChanges.associate { (id, _) -> id to before.getValue(id).pm })
            }
            val pmOnly = request.layers == setOf(ControlLayer.PACKAGE_MANAGER)
            val pmIdentityIntact = changePm(
                app = app,
                changes = activePmChanges,
                goal = request.goal,
                expectedPm = expectedPm,
                beforePm = before.mapValues { it.value.pm },
                identity = identityAtWrite,
                failures = failures,
                skippedByGuard = skippedByGuard,
                skippedRestore = skippedRestore,
                skippedExternalChange = skippedExternalChange,
                attemptedPmWrites = attemptedPmWrites,
                pmOnly = pmOnly,
                canCommitPmWrite = {
                    val liveIdentity = (executor.checkedState() as? ChannelState.Ready)?.identity
                    (persistence?.canCommitPmWrite(app) ?: true) &&
                        (writeObserver?.canCommitPmWrite(app, liveIdentity) ?: true)
                },
                onWrite = onWrite,
            )
            changeIfw(app.packageName, ifwChanges, identityAtWrite, failures, attemptedIfwWrites, onIfwWrite)
            outcome(readState(app, components), sentPm = activePmChanges.isNotEmpty(), writtenIfw = writtenIfw).also {
                persistence?.afterPackage(it, if (pmAbortedByIdentity || !pmIdentityIntact) emptySet() else alreadyDisabled, before)
            }
        }
    }

    /**
     * Sends the changes. A failure is recorded only for a layer of a component whose change was
     * attempted and did not complete: a call or a store that throws fails only what it was sent.
     * Re-checks [canCommitPmWrite] right before each system call, and delegates expected-state
     * verification to [SetComponentEnabledIfExpected] inside the privileged call so an external PM
     * change cannot be misattributed to Blocker.
     */
    private suspend fun changePm(
        app: AppKey,
        changes: List<Pair<ComponentId, PmSetting>>,
        goal: ControlGoal,
        expectedPm: PmSetting?,
        beforePm: Map<ComponentId, PmSetting>,
        identity: PrivilegedIdentity?,
        failures: Failures,
        skippedByGuard: MutableSet<ComponentId>,
        skippedRestore: MutableSet<ComponentId>,
        skippedExternalChange: MutableSet<ComponentId>,
        attemptedPmWrites: MutableSet<ComponentId>,
        pmOnly: Boolean,
        canCommitPmWrite: suspend () -> Boolean,
        onWrite: ((Collection<ComponentId>) -> Unit)?,
    ): Boolean {
        if (changes.isEmpty()) return true
        if (identity == null) {
            Timber.w("Cannot change ${changes.size} PM settings of $app: no channel")
            changes.forEach { (id, _) -> failures.addIfAbsent(id, ControlLayer.PACKAGE_MANAGER, ControlFailure.ChannelUnavailable) }
            return true
        }
        fun abortRemaining(remaining: List<ComponentId>) {
            remaining.forEach { id ->
                if (pmOnly) {
                    skippedByGuard += id
                } else {
                    failures.addIfAbsent(id, ControlLayer.PACKAGE_MANAGER, ControlFailure.StateNotConfirmed)
                }
            }
        }
        val groups = changes.groupBy(
            keySelector = { (id, setting) -> setting to (expectedPm != null || beforePm.getValue(id) != PmSetting.UNKNOWN) },
            valueTransform = { (id, _) -> id },
        ).entries.toList()
        for ((groupIndex, entry) in groups.withIndex()) {
            val (groupKey, ids) = entry
            val (setting, checkExpected) = groupKey
            val intact = setPm(
                app = app,
                setting = setting,
                ids = ids,
                goal = goal,
                expectedPm = expectedPm,
                beforePm = beforePm,
                checkExpected = checkExpected,
                identity = identity,
                failures = failures,
                skippedByGuard = skippedByGuard,
                skippedRestore = skippedRestore,
                skippedExternalChange = skippedExternalChange,
                attemptedPmWrites = attemptedPmWrites,
                abortRemaining = ::abortRemaining,
                canCommitPmWrite = canCommitPmWrite,
                onWrite = onWrite,
            )
            if (!intact) {
                groups.drop(groupIndex + 1).forEach { (_, remainingIds) -> abortRemaining(remainingIds) }
                return false
            }
        }
        return true
    }

    /**
     * Sets [ids] to [setting] in one call where the platform has one, which applies to all of
     * them or none. When the system refuses it, sets them one at a time, so a component the
     * system protects fails alone. The shell may change components only of a test-only app, which
     * the system decides; when it refuses the shell for one call, the package is not such an app,
     * so the refusal stands for all of [ids] without asking again for each.
     */
    private suspend fun setPm(
        app: AppKey,
        setting: PmSetting,
        ids: List<ComponentId>,
        goal: ControlGoal,
        expectedPm: PmSetting?,
        beforePm: Map<ComponentId, PmSetting>,
        checkExpected: Boolean,
        identity: PrivilegedIdentity,
        failures: Failures,
        skippedByGuard: MutableSet<ComponentId>,
        skippedRestore: MutableSet<ComponentId>,
        skippedExternalChange: MutableSet<ComponentId>,
        attemptedPmWrites: MutableSet<ComponentId>,
        abortRemaining: (List<ComponentId>) -> Unit,
        canCommitPmWrite: suspend () -> Boolean,
        onWrite: ((Collection<ComponentId>) -> Unit)?,
    ): Boolean {
        fun refuseAll(targets: List<ComponentId>, failure: ControlFailure) = targets.forEach {
            failures.addIfAbsent(it, ControlLayer.PACKAGE_MANAGER, failure)
        }
        if (ids.size > 1 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (!canCommitPmWrite()) {
                abortRemaining(ids)
                return false
            }
            val batch = sendPmGroup(
                app,
                setting,
                ids,
                goal,
                expectedPm,
                beforePm,
                checkExpected,
                failures,
                skippedByGuard,
                skippedRestore,
                skippedExternalChange,
                attemptedPmWrites,
                onWrite,
            )
            val failure = (batch as? CallResult.Failure)?.reason?.toControlFailure(identity)
            when {
                batch is CallResult.Success -> return true

                failure == ControlFailure.ChannelUnavailable -> {
                    Timber.w("Channel lost while setting ${ids.size} components of $app to $setting")
                    refuseAll(ids, ControlFailure.ChannelUnavailable)
                    return true
                }

                failure is ControlFailure.SystemError -> {
                    Timber.w("System error while setting ${ids.size} components of $app to $setting: $failure")
                    refuseAll(ids, failure)
                    return true
                }

                failure is ControlFailure.NotPermitted && failure.identity == PrivilegedIdentity.SHELL -> {
                    Timber.w("The shell may not change components of $app: $failure")
                    refuseAll(ids, failure)
                    return true
                }

                else -> Timber.w("The system refused to set ${ids.size} components of $app to $setting at once: $batch")
            }
        }
        for ((index, id) in ids.withIndex()) {
            if (!canCommitPmWrite()) {
                abortRemaining(ids.subList(index, ids.size))
                return false
            }
            val result = sendPmGroup(
                app,
                setting,
                listOf(id),
                goal,
                expectedPm,
                beforePm,
                checkExpected,
                failures,
                skippedByGuard,
                skippedRestore,
                skippedExternalChange,
                attemptedPmWrites,
                onWrite,
            )
            if (result is CallResult.Failure) {
                val reason = result.reason
                Timber.w("Cannot set $id of user ${app.userId.value} to $setting: $reason")
                val failure = reason.toControlFailure(identity)
                if (failure is ControlFailure.NotPermitted && failure.identity == PrivilegedIdentity.SHELL) {
                    refuseAll(ids.subList(index, ids.size), failure)
                    return true
                }
                failures.addIfAbsent(id, ControlLayer.PACKAGE_MANAGER, failure)
            }
        }
        return true
    }

    private suspend fun sendPmGroup(
        app: AppKey,
        setting: PmSetting,
        ids: List<ComponentId>,
        goal: ControlGoal,
        expectedPm: PmSetting?,
        beforePm: Map<ComponentId, PmSetting>,
        checkExpected: Boolean,
        failures: Failures,
        skippedByGuard: MutableSet<ComponentId>,
        skippedRestore: MutableSet<ComponentId>,
        skippedExternalChange: MutableSet<ComponentId>,
        attemptedPmWrites: MutableSet<ComponentId>,
        onWrite: ((Collection<ComponentId>) -> Unit)?,
    ): CallResult<Unit> {
        attemptedPmWrites += ids
        if (!checkExpected) return sendPm(app, setting, ids, onWrite)
        val expectedStates = ids.map { id -> (expectedPm ?: beforePm.getValue(id)).toComponentState() }
        val result = sendPmExpected(app, setting, ids, expectedStates)
        if (result is CallResult.Failure) return result
        val statuses = (result as CallResult.Success).value
        val written = mutableListOf<ComponentId>()
        ids.forEachIndexed { index, id ->
            when (statuses.getOrElse(index) { ExpectedPmWriteStatus.UNKNOWN_CURRENT }) {
                ExpectedPmWriteStatus.WRITTEN -> written += id

                ExpectedPmWriteStatus.ALREADY_AT_TARGET -> when {
                    expectedPm != null && goal == ControlGoal.BLOCK -> skippedByGuard += id
                    expectedPm != null -> skippedRestore += id
                    else -> skippedExternalChange += id
                }

                ExpectedPmWriteStatus.UNKNOWN_CURRENT -> when {
                    expectedPm != null && goal == ControlGoal.BLOCK -> skippedByGuard += id
                    else -> failures.addIfAbsent(id, ControlLayer.PACKAGE_MANAGER, ControlFailure.StateNotConfirmed)
                }

                else -> when {
                    expectedPm != null && goal == ControlGoal.BLOCK -> skippedByGuard += id
                    expectedPm != null -> skippedRestore += id
                    else -> failures.addIfAbsent(id, ControlLayer.PACKAGE_MANAGER, ControlFailure.StateNotConfirmed)
                }
            }
        }
        if (written.isNotEmpty()) onWrite?.invoke(written)
        return CallResult.Success(Unit)
    }

    private suspend fun sendPmExpected(
        app: AppKey,
        setting: PmSetting,
        ids: List<ComponentId>,
        expectedStates: List<Int>,
    ): CallResult<List<Int>> = try {
        executor.executeIfReady(
            SetComponentEnabledIfExpected(
                components = ids.map { ComponentName(it.packageName, it.className) },
                expectedStates = expectedStates,
                newState = setting.toComponentState(),
                user = app.userId,
            ),
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "Cannot set ${ids.size} components of $app to $setting")
        CallResult.Failure(CallFailure.SystemError(e.toString()))
    }

    // The channel was connected when the request started; a channel lost since then is not
    // connected again, so a request shows at most one prompt. A call that throws, which the
    // executor is not expected to do, fails the components it was sent for.
    private suspend fun sendPm(
        app: AppKey,
        setting: PmSetting,
        ids: List<ComponentId>,
        onWrite: ((Collection<ComponentId>) -> Unit)?,
    ): CallResult<Unit> = try {
        executor.executeIfReady(
            SetComponentEnabledSettings(ids.map { ComponentName(it.packageName, it.className) }, setting.toComponentState(), app.userId),
        ).also { if (it is CallResult.Success) onWrite?.invoke(ids) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "Cannot set ${ids.size} components of $app to $setting")
        CallResult.Failure(CallFailure.SystemError(e.toString()))
    }

    private suspend fun changeIfw(
        packageName: String,
        changes: Map<ComponentDeclaration, Boolean>,
        identity: PrivilegedIdentity?,
        failures: Failures,
        attemptedIfwWrites: MutableSet<ComponentId>,
        onWrite: ((Collection<ComponentId>) -> Unit)?,
    ) {
        if (changes.isEmpty()) return
        val failure = when {
            identity == null -> ControlFailure.ChannelUnavailable

            !identity.canWriteSystemFiles -> ControlFailure.NotPermitted("$identity may not write the Intent Firewall rules", identity)

            else -> try {
                attemptedIfwWrites += changes.keys.map { it.id }
                when (val result = ifwStore.setBlocked(packageName, changes, onWrite)) {
                    is IfwResult.Success -> return
                    is IfwResult.Failure -> result.reason.toControlFailure()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The store is not expected to throw; only the firewall layer of these failed.
                Timber.e(e, "The rule store failed for $packageName")
                ControlFailure.SystemError(e.toString())
            }
        }
        Timber.w("Cannot change IFW rules of ${changes.size} components of $packageName: $failure")
        changes.keys.forEach { failures.addIfAbsent(it.id, ControlLayer.INTENT_FIREWALL, failure) }
    }

    /** The state of [components] of [app]; never throws except for cancellation. */
    private suspend fun readState(
        app: AppKey,
        components: List<ComponentDeclaration>,
        onPmFailure: (ReadFailure) -> Unit = {},
    ): Map<ComponentId, ControlState> {
        val pm = readPm(app, components.map { it.id }, onPmFailure)
        val ifw = readIfw(app.packageName, components)
        return components.associate { it.id to ControlState(pm[it.id] ?: PmSetting.UNKNOWN, ifw[it.id] ?: IfwBlock.UNKNOWN) }
    }

    private suspend fun readPm(app: AppKey, ids: List<ComponentId>, onFailure: (ReadFailure) -> Unit): Map<ComponentId, PmSetting> {
        if (ids.isEmpty()) return emptyMap()
        val read = try {
            reader.pmSettings(app, ids)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Cannot read the PM settings of $app")
            return emptyMap()
        }
        return when (read) {
            is ReadResult.Success -> read.value

            is ReadResult.Failure -> {
                Timber.w("Cannot read the PM settings of $app: ${read.reason}")
                onFailure(read.reason)
                emptyMap()
            }
        }
    }

    /** The firewall state of the components of [packageName]; other packages' stay unknown. */
    private suspend fun readIfw(packageName: String, components: List<ComponentDeclaration>): Map<ComponentId, IfwBlock> {
        val own = components.filter { it.id.packageName == packageName }
        if (own.isEmpty() || !isPackageRuleFileName(packageName)) return emptyMap()
        return try {
            ifwStore.blocks(packageName, own)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Cannot read the IFW state of $packageName")
            emptyMap()
        }
    }
}

/** Keeps the first failure of a layer, which is the one that explains it. */
private fun Failures.addIfAbsent(id: ComponentId, layer: ControlLayer, failure: ControlFailure) {
    getOrPut(id) { mutableMapOf() }.putIfAbsent(layer, failure)
}

private fun PmSetting.toComponentState(): Int = when (this) {
    PmSetting.DEFAULT -> PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
    PmSetting.ENABLED -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    PmSetting.DISABLED -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    PmSetting.UNKNOWN -> error("Not a setting to send")
}

private fun CallFailure.toControlFailure(channelIdentity: PrivilegedIdentity): ControlFailure = when (this) {
    CallFailure.ChannelUnavailable -> ControlFailure.ChannelUnavailable
    is CallFailure.NotPermitted -> ControlFailure.NotPermitted(message, identity ?: channelIdentity)
    is CallFailure.TargetNotFound -> ControlFailure.TargetNotFound(message)
    is CallFailure.SystemError -> ControlFailure.SystemError(message)
}

/** Called only with an identity that may write the rules, so no access means the channel went away. */
private fun IfwFailure.toControlFailure(): ControlFailure = when (this) {
    IfwFailure.ProtectedComponent -> ControlFailure.ProtectedComponent
    IfwFailure.NoAccess -> ControlFailure.ChannelUnavailable
    is IfwFailure.Unreadable -> ControlFailure.RulesUnreadable
    is IfwFailure.WriteFailed -> ControlFailure.WriteFailed(message)
}
