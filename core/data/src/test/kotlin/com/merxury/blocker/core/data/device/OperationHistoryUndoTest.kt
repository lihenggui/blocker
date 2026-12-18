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

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.control.ComponentControl
import com.merxury.blocker.core.data.history.LocalOperationHistoryRepository
import com.merxury.blocker.core.data.history.OperationRecorder
import com.merxury.blocker.core.data.history.OperationScope
import com.merxury.blocker.core.database.history.OperationEntity
import com.merxury.blocker.core.database.history.asEntity
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ControlLayer.INTENT_FIREWALL
import com.merxury.blocker.core.model.component.ControlLayer.PACKAGE_MANAGER
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.PmSetting.DEFAULT
import com.merxury.blocker.core.model.component.PmSetting.DISABLED
import com.merxury.blocker.core.model.component.PmSetting.ENABLED
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ComponentOutcome
import com.merxury.blocker.core.model.control.ControlEvent
import com.merxury.blocker.core.model.control.ControlFailure
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.control.ControlRequest
import com.merxury.blocker.core.model.control.ControlResult
import com.merxury.blocker.core.model.history.OperationEntry
import com.merxury.blocker.core.model.history.OperationSource
import com.merxury.blocker.core.model.history.UndoResult
import com.merxury.blocker.core.model.system.ReadFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class OperationHistoryUndoTest : DeviceRepositoryTestBase() {
    private val history get() = historyDb.operationHistoryDao()
    private val start = Instant.parse("2026-11-27T00:00:00Z")
    private val recorder = OperationRecorder(
        { history },
        object : Clock {
            override fun now() = start + 10.seconds
        },
    )
    private val service = declaration("Sync", ComponentType.SERVICE)
    private val other = declaration("Other", ComponentType.SERVICE, OTHER_PKG)
    private val clear = ControlState(DEFAULT, IfwBlock.NOT_BLOCKED)
    private val requests = mutableListOf<ControlRequest>()
    private val syncAdapters = mutableSetOf<ComponentId>()
    private val empty = UndoResult(0, 0, 0, 0)

    @Test
    fun givenSyncServiceUnblocked_whenUndoWouldRestoreFirewallBlock_thenSkipBothLayers() = runTest {
        syncAdapters += service.id
        val repository = repository()
        val before = ControlState(DISABLED, IfwBlock.BLOCKED)
        val id = record(OperationEntry(0, service.key(), service.type, before, clear))

        assertThat(repository.undoOperation(id)).isEqualTo(empty.copy(skipped = 1))
        assertThat(requests).isEmpty()
        assertThat(undoneBy(repository, id)).isNull()
    }

    @Test
    fun givenBlockedOperation_whenUndone_thenComponentIsUnblockedAndOperationMarkedUndone() = runTest {
        val repository = repository()
        system.put(OWNER, service, DISABLED)
        pmBlocks.record(listOf(service.key()))
        val id = record(entry(DEFAULT, DISABLED))

        assertThat(repository.undoOperation(id)).isEqualTo(empty.copy(restored = 1))

        val undo = repository.observeOperations().first().first()
        assertThat(pm(service)).isEqualTo(DEFAULT)
        assertThat(pmBlocks.of(OWNER)).isEmpty()
        assertThat(undo.source).isEqualTo(OperationSource.UNDO)
        assertThat(undo.ref).isEqualTo(id.toString())
        assertThat(repository.getEntries(undo.id)).containsExactly(entry(DISABLED, DEFAULT).copy(operationId = undo.id))
        assertThat(undoneBy(repository, id)).isEqualTo(undo.id)
        assertThat(repository.undoOperation(id)).isEqualTo(empty)
        assertThat(requests).containsExactly(ControlRequest(OWNER, listOf(service), ControlGoal.UNBLOCK, setOf(PACKAGE_MANAGER), DISABLED))
    }

    @Test
    fun givenUnblockedOperation_whenUndone_thenComponentIsBlockedAgainAndPmRecordJournaled() = runTest {
        val repository = repository()
        val id = record(entry(DISABLED, DEFAULT))

        assertThat(repository.undoOperation(id)).isEqualTo(empty.copy(restored = 1))

        assertThat(pm(service)).isEqualTo(DISABLED)
        assertThat(pmBlocks.of(OWNER)).containsExactly(service.key())
        assertThat(requests.single().expectedPm).isEqualTo(DEFAULT)
    }

    @Test
    fun givenExplicitEnable_whenUndoneToEnabled_thenEnableExplicitIsSent() = runTest {
        val repository = repository()
        system.put(OWNER, service, DISABLED)
        val id = record(entry(ENABLED, DISABLED))

        assertThat(repository.undoOperation(id)).isEqualTo(empty.copy(restored = 1))

        assertThat(requests.single().goal).isEqualTo(ControlGoal.ENABLE_EXPLICIT)
        assertThat(pm(service)).isEqualTo(ENABLED)
    }

    @Test
    fun givenComponentChangedSince_whenUndone_thenLayerIsSkippedAndOperationStaysEligible() = runTest {
        val repository = repository()
        system.put(OWNER, service, ENABLED)
        val id = record(entry(DEFAULT, DISABLED))

        assertThat(repository.undoOperation(id)).isEqualTo(empty.copy(skipped = 1))

        assertThat(requests).isEmpty()
        assertThat(undoneBy(repository, id)).isNull()
    }

    @Test
    fun givenComponentAlreadyAtTarget_whenUndone_thenCountedAlreadyAtTargetWithoutWrite() = runTest {
        val repository = repository()
        val id = record(entry(DEFAULT, DISABLED))

        assertThat(repository.undoOperation(id)).isEqualTo(empty.copy(alreadyAtTarget = 1))

        val undo = repository.observeOperations().first().first()
        assertThat(requests).isEmpty()
        assertThat(undo.source).isEqualTo(OperationSource.UNDO)
        assertThat(undo.entryCount).isEqualTo(0)
        assertThat(undoneBy(repository, id)).isEqualTo(undo.id)
    }

    @Test
    fun givenEnabledToDefaultTarget_whenUndone_thenSkipped() = runTest {
        val repository = repository()
        system.put(OWNER, service, ENABLED)
        val id = record(entry(DEFAULT, ENABLED))

        assertThat(repository.undoOperation(id)).isEqualTo(empty.copy(skipped = 1))

        assertThat(requests).isEmpty()
        assertThat(undoneBy(repository, id)).isNull()
    }

    @Test
    fun givenUnknownState_whenUndone_thenSkipped() = runTest {
        val repository = repository()
        val currentUnknown = record(entry(DEFAULT, DISABLED))
        val targetUnknown = record(entry(PmSetting.UNKNOWN, DISABLED))
        system.pmFailures[PKG] = ReadFailure.ChannelUnavailable

        assertThat(repository.undoOperation(currentUnknown)).isEqualTo(empty.copy(skipped = 1))
        system.pmFailures.clear()
        system.put(OWNER, service, DISABLED)
        assertThat(repository.undoOperation(targetUnknown)).isEqualTo(empty.copy(skipped = 1))

        assertThat(requests).isEmpty()
    }

    @Test
    fun givenRemovedComponent_whenUndone_thenSkipped() = runTest {
        val status = components(backgroundScope)
        val repository = LocalOperationHistoryRepository(history, status, recorder) { emptySet() }
        val app = AppKey(PKG, OWNER)
        system.install(installedApp(PKG), service)
        status.refresh(app)
        system.install(installedApp(PKG, lastUpdateTime = 3_000), declaration("Different"))
        val id = record(entry(DEFAULT, DISABLED))

        assertThat(repository.undoOperation(id)).isEqualTo(empty.copy(skipped = 1))
        system.apps.remove(app)
        assertThat(repository.undoOperation(id)).isEqualTo(empty.copy(skipped = 1))

        assertThat(undoneBy(repository, id)).isNull()
    }

    @Test
    fun givenWakeOwnedPmBlock_whenUndone_thenPmLayerSkipped() = runTest {
        val repository = repository(claimedWakeBlocks = { user, candidates ->
            assertThat(user).isEqualTo(OWNER)
            candidates.filter { it == service.id }
        })
        system.put(OWNER, service, DISABLED)
        val id = record(entry(DEFAULT, DISABLED))

        assertThat(repository.undoOperation(id)).isEqualTo(empty.copy(skipped = 1))

        assertThat(pm(service)).isEqualTo(DISABLED)
        assertThat(requests).isEmpty()
        assertThat(undoneBy(repository, id)).isNull()
    }

    @Test
    fun givenIfwOnlyReceiverChange_whenUndone_thenPmIsUntouched() = runTest {
        val receiver = declaration("Boot", ComponentType.RECEIVER)
        val realControl = ShellRefusingComponentControl.create(channel, system, store, packageLocks)
        val repository = repository(control = realControl)
        system.install(installedApp(PKG), receiver)
        system.put(OWNER, receiver, DISABLED)
        store.setBlocked(PKG, mapOf(receiver to true))
        val before = ControlState(DISABLED, IfwBlock.NOT_BLOCKED)
        val id = record(OperationEntry(0, receiver.key(), receiver.type, before, before.copy(ifw = IfwBlock.BLOCKED)))

        assertThat(repository.undoOperation(id)).isEqualTo(empty.copy(restored = 1))

        assertThat(store.blocks(PKG, listOf(receiver))[receiver.id]).isEqualTo(IfwBlock.NOT_BLOCKED)
        assertThat(pm(receiver)).isEqualTo(DISABLED)
        assertThat(pmBlocks.of(OWNER)).isEmpty()
        assertThat(undoneBy(repository, id)).isNotNull()
    }

    @Test
    fun givenIfwTargetConditional_whenUndone_thenPmCanRestoreAndComponentIsSkipped() = runTest {
        val repository = repository()
        system.put(OWNER, service, DISABLED)
        val before = clear.copy(ifw = IfwBlock.CONDITIONAL)
        val after = clear.copy(pm = DISABLED)
        val id = record(OperationEntry(0, service.key(), service.type, before, after, installationStamp = DEFAULT_STAMP))

        assertThat(repository.undoOperation(id)).isEqualTo(empty.copy(skipped = 1))

        assertThat(pm(service)).isEqualTo(DEFAULT)
        assertThat(requests.single().layers).containsExactly(PACKAGE_MANAGER)
        assertThat(undoneBy(repository, id)).isNull()
    }

    @Test
    fun givenTwoOperationsOnSameComponent_whenUndoneSince_thenEarliestBeforeIsRestored() = runTest {
        val repository = repository()
        // IDs intentionally disagree with timestamps so the fold has to use chronological order.
        val later = record(entry(DISABLED, DEFAULT), timestamp = start + 1.seconds)
        val earlier = record(entry(ENABLED, DISABLED))

        assertThat(repository.undoSince(start)).isEqualTo(empty.copy(restored = 1))

        assertThat(pm(service)).isEqualTo(ENABLED)
        assertThat(system.reads("declarations ")).isEqualTo(1)
        val undo = repository.observeOperations().first().first()
        assertThat(undo.ref).isNull()
        assertThat(undoneBy(repository, earlier)).isEqualTo(undo.id)
        assertThat(undoneBy(repository, later)).isEqualTo(undo.id)
    }

    @Test
    fun givenTwoUsers_whenUndoneSince_thenEachUserRestoredSeparately() = runTest {
        val repository = repository()
        system.install(installedApp(PKG, WORK), service)
        system.put(OWNER, service, DISABLED)
        system.put(WORK, service, DISABLED)
        record(entry(DEFAULT, DISABLED), entry(ENABLED, DISABLED, user = WORK))

        assertThat(repository.undoSince(start)).isEqualTo(empty.copy(restored = 2))

        assertThat(pm(service)).isEqualTo(DEFAULT)
        assertThat(pm(service, WORK)).isEqualTo(ENABLED)
        assertThat(requests.map { it.user }).containsExactly(OWNER, WORK)
        assertThat(system.reads("declarations ")).isEqualTo(2)
    }

    @Test
    fun givenDifferentIfwTargetsAcrossUsers_whenUndoneSince_thenOnlyFinalTargetIsMarkedUndone() = runTest {
        val repository = repository(control = ShellRefusingComponentControl.create(channel, system, store, packageLocks))
        system.install(installedApp(PKG, WORK), service)
        val blocked = clear.copy(ifw = IfwBlock.BLOCKED)
        val owner = record(OperationEntry(0, service.key(), service.type, clear, blocked))
        val work = record(OperationEntry(0, service.key(WORK), service.type, blocked, clear), timestamp = start + 1.seconds)

        assertThat(repository.undoSince(start)).isEqualTo(empty.copy(restored = 1, skipped = 1))

        assertThat(store.blocks(PKG, listOf(service))[service.id]).isEqualTo(IfwBlock.BLOCKED)
        assertThat(undoneBy(repository, owner)).isNull()
        assertThat(undoneBy(repository, work)).isNotNull()
    }

    @Test
    fun givenWriteFails_whenUndone_thenFailedAndOperationStaysEligible() = runTest {
        val repository = repository()
        system.put(OWNER, service, DISABLED)
        pmControl(failure = ControlFailure.ChannelUnavailable)
        val id = record(entry(DEFAULT, DISABLED))

        assertThat(repository.undoOperation(id)).isEqualTo(empty.copy(failed = 1))

        assertThat(pm(service)).isEqualTo(DISABLED)
        assertThat(undoneBy(repository, id)).isNull()
    }

    @Test
    fun givenAchievedReadBackDiffersFromExactTarget_whenUndone_thenFailed() = runTest {
        val repository = repository()
        system.put(OWNER, service, DISABLED)
        pmControl(readBack = ENABLED)
        val id = record(entry(DEFAULT, DISABLED))

        assertThat(repository.undoOperation(id)).isEqualTo(empty.copy(failed = 1))

        assertThat(undoneBy(repository, id)).isNull()
    }

    @Test
    fun givenUndoOperation_whenUndoRequestedForIt_thenNothingHappens() = runTest {
        val repository = repository()
        val undo = record(entry(DEFAULT, DISABLED), source = OperationSource.UNDO)

        assertThat(repository.undoOperation(undo)).isEqualTo(empty)
        assertThat(repository.undoOperation(undo + 1)).isEqualTo(empty)
        assertThat(repository.undoSince(start)).isEqualTo(empty)

        assertThat(requests).isEmpty()
        assertThat(repository.observeOperations().first().map { it.id }).containsExactly(undo)
    }

    @Test
    fun givenUndo_whenFinished_thenOneUndoOperationIsRecorded() = runTest {
        val repository = repository()
        val second = declaration("Second", ComponentType.SERVICE)
        system.install(installedApp(PKG), service, second)
        system.install(installedApp(OTHER_PKG), other)
        system.put(OWNER, service, DISABLED)
        system.put(OWNER, second, DISABLED)
        val id = record(entry(DEFAULT, DISABLED), entry(DEFAULT, DISABLED, second), entry(DISABLED, DEFAULT, other))

        assertThat(repository.undoOperation(id)).isEqualTo(empty.copy(restored = 3))

        assertThat(requests).hasSize(2)
        assertThat(requests.first().components).containsExactly(service, second)
        assertThat(system.reads("declarations ")).isEqualTo(2)
        val undo = repository.observeOperations().first().filter { it.source == OperationSource.UNDO }.single()
        assertThat(undo.ref).isEqualTo(id.toString())
        assertThat(undo.entryCount).isEqualTo(3)
        assertThat(undoneBy(repository, id)).isEqualTo(undo.id)
    }

    @Test
    fun givenZeroEntryOperation_whenObserved_thenHidden() = runTest {
        val repository = repository()
        record()
        val visible = record(entry(DEFAULT, DISABLED))
        val undo = record(source = OperationSource.UNDO)

        repository.observeOperations().test {
            assertThat(awaitItem().map { it.id }).containsExactly(undo, visible).inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun givenRangePartiallyRestored_whenRetried_thenCompletedLayerIsAlreadyAtTarget() = runTest {
        val repository = repository()
        system.install(installedApp(OTHER_PKG), other)
        system.put(OWNER, service, DISABLED)
        system.put(OWNER, other, ENABLED)
        val id = record(entry(DEFAULT, DISABLED), entry(DEFAULT, DISABLED, other))

        assertThat(repository.undoSince(start)).isEqualTo(empty.copy(restored = 1, skipped = 1))
        assertThat(undoneBy(repository, id)).isNull()
        system.put(OWNER, other, DISABLED)

        assertThat(repository.undoSince(start)).isEqualTo(empty.copy(restored = 1, alreadyAtTarget = 1))
        assertThat(undoneBy(repository, id)).isNotNull()
    }

    @Test
    fun givenConcurrentUndoCalls_whenFirstCompletes_thenSecondFindsNoEligibleOperation() = runTest {
        val repository = repository()
        system.put(OWNER, service, DISABLED)
        val id = record(entry(DEFAULT, DISABLED))
        val writing = CompletableDeferred<Unit>()
        val resumeWrite = CompletableDeferred<Unit>()
        pmControl(beforePackage = {
            writing.complete(Unit)
            resumeWrite.await()
        })

        val first = async { repository.undoOperation(id) }
        writing.await()
        val second = async { repository.undoSince(start) }
        resumeWrite.complete(Unit)

        assertThat(first.await()).isEqualTo(empty.copy(restored = 1))
        assertThat(second.await()).isEqualTo(empty)
        assertThat(requests).hasSize(1)
    }

    @Test
    fun givenUndoCancelledBetweenPackages_whenRetried_thenPreviouslyRestoredPackageStaysDone() = runTest {
        val repository = repository()
        system.install(installedApp(OTHER_PKG), other)
        system.put(OWNER, service, DISABLED)
        system.put(OWNER, other, DISABLED)
        val id = record(entry(DEFAULT, DISABLED), entry(DEFAULT, DISABLED, other))
        val waiting = CompletableDeferred<Unit>()
        val resumeWrite = CompletableDeferred<Unit>()
        pmControl(beforePackage = { name ->
            if (name == OTHER_PKG) {
                waiting.complete(Unit)
                resumeWrite.await()
            }
        })

        val undo = launch { repository.undoOperation(id) }
        waiting.await()
        undo.cancelAndJoin()

        assertThat(pm(service)).isEqualTo(DEFAULT)
        assertThat(pm(other)).isEqualTo(DISABLED)
        assertThat(undoneBy(repository, id)).isNull()
        assertThat(repository.observeOperations().first().first().entryCount).isEqualTo(1)
        pmControl()
        assertThat(repository.undoOperation(id)).isEqualTo(empty.copy(restored = 1, alreadyAtTarget = 1))
    }

    @Test
    fun givenExpectedPmFromHistoryUndo_whenControlled_thenPmRecordsReconciled() = runTest {
        val status = components(backgroundScope)
        val request = ControlRequest(OWNER, listOf(service), ControlGoal.UNBLOCK, setOf(PACKAGE_MANAGER), DISABLED)
        system.put(OWNER, service, DISABLED)
        pmBlocks.record(listOf(service.key()))
        pmControl()

        recorder.withOperation(OperationSource.UNDO) { status.restore(request, it).toList() }

        assertThat(pm(service)).isEqualTo(DEFAULT)
        assertThat(pmBlocks.of(OWNER)).isEmpty()
    }

    @Test
    fun givenExpectedPmFromUnrecordedWakeUndo_whenControlled_thenPmRecordsStayForWakeToReconcile() = runTest {
        val status = components(backgroundScope)
        val request = ControlRequest(OWNER, listOf(service), ControlGoal.UNBLOCK, setOf(PACKAGE_MANAGER), DISABLED)
        system.put(OWNER, service, DISABLED)
        pmBlocks.record(listOf(service.key()))
        pmControl()

        status.control(request, OperationScope.Unrecorded).toList()

        assertThat(pm(service)).isEqualTo(DEFAULT)
        assertThat(pmBlocks.of(OWNER)).containsExactly(service.key())
    }

    @Test
    fun givenLaterManualReblockWithNewToken_whenUndoingEarlierBlock_thenNewClaimIsPreserved() = runTest {
        val repository = repository()
        system.put(OWNER, service, DISABLED)
        val firstOp = record(entry(DEFAULT, DISABLED).copy(pmClaimToken = "tok-1"))
        // Simulate: component was enabled, then re-blocked later with a newer confirmed token.
        pmBlocks.prepareBlock(AppKey(PKG, OWNER), mapOf(service.id to DEFAULT), installationStamp = "1/sig").also { prepared ->
            pmBlocks.confirm(prepared, "tok-2")
        }

        assertThat(repository.undoOperation(firstOp)).isEqualTo(empty.copy(skipped = 1))
        assertThat(pm(service)).isEqualTo(DISABLED)
        assertThat(pmBlocks.recordsFor(AppKey(PKG, OWNER)).single().confirmedToken).isEqualTo("tok-2")
        assertThat(undoneBy(repository, firstOp)).isNull()
    }

    @Test
    fun givenMatchingClaimToken_whenUndoingBlock_thenComponentIsRestored() = runTest {
        system.install(installedApp(PKG), service)
        pmControl()
        val repository = LocalOperationHistoryRepository(
            history,
            components(backgroundScope, componentControl, readInstallationStamp = { "1/sig" }),
            recorder,
        ) { syncAdapters }
        system.put(OWNER, service, DISABLED)
        val op = record(entry(ENABLED, DISABLED).copy(pmClaimToken = "tok-match", installationStamp = "1/sig"))
        pmBlocks.prepareBlock(AppKey(PKG, OWNER), mapOf(service.id to ENABLED), installationStamp = "1/sig").also { prepared ->
            pmBlocks.confirm(prepared, "tok-match")
        }

        assertThat(repository.undoOperation(op)).isEqualTo(empty.copy(restored = 1))
        assertThat(pm(service)).isEqualTo(ENABLED)
        assertThat(pmBlocks.recordsFor(AppKey(PKG, OWNER))).isEmpty()
        assertThat(undoneBy(repository, op)).isNotNull()
    }

    @Test
    fun givenTwoPmOnlyOpsWithExternalIfwRuleInBetween_whenUndoSince_thenExternalIfwRuleIsUntouched() = runTest {
        val repository = repository()
        system.put(OWNER, service, DEFAULT)
        store.setBlocked(PKG, mapOf(service to true))
        // T1: PM-only disable (IFW was NOT_BLOCKED)
        record(
            OperationEntry(0, service.key(), service.type, ControlState(DEFAULT, IfwBlock.NOT_BLOCKED), ControlState(DISABLED, IfwBlock.NOT_BLOCKED), pmClaimToken = "tok-1"),
            timestamp = start + 1.seconds,
        )
        // T2: external tool adds IFW rule (BLOCKED); T3: PM-only unblock sees IFW = BLOCKED on both sides
        record(
            OperationEntry(0, service.key(), service.type, ControlState(DISABLED, IfwBlock.BLOCKED), ControlState(DEFAULT, IfwBlock.BLOCKED)),
            timestamp = start + 2.seconds,
        )

        assertThat(repository.undoSince(start)).isEqualTo(empty.copy(alreadyAtTarget = 1))
        assertThat(requests).isEmpty()
        assertThat(store.blocks(PKG, listOf(service))[service.id]).isEqualTo(IfwBlock.BLOCKED)
    }

    @Test
    fun givenReinstalledAppWithDifferentStamp_whenUndoingOldBlock_thenOldClaimCannotRestoreNewInstall() = runTest {
        system.install(installedApp(PKG), service)
        pmControl()
        var currentStamp = "2000/new-signer"
        val repository = LocalOperationHistoryRepository(
            history,
            components(backgroundScope, componentControl, readInstallationStamp = { currentStamp }),
            recorder,
        ) { syncAdapters }
        system.put(OWNER, service, DISABLED)
        val op = record(entry(DEFAULT, DISABLED).copy(pmClaimToken = "tok-1"))
        pmBlocks.prepareBlock(AppKey(PKG, OWNER), mapOf(service.id to DEFAULT), installationStamp = "1000/old-signer").also { prepared ->
            pmBlocks.confirm(prepared, "tok-1")
        }

        assertThat(repository.undoOperation(op)).isEqualTo(empty.copy(skipped = 1))
        assertThat(pm(service)).isEqualTo(DISABLED)
        assertThat(undoneBy(repository, op)).isNull()
    }

    @Test
    fun givenRealControllerAndConcurrentReblockAfterPlan_whenUndoingEarlierOp_thenLockCheckPreservesNewClaim() = runTest {
        val realControl = realControl()
        system.install(installedApp(PKG), service)
        val statusRepo = components(backgroundScope, control = realControl, readInstallationStamp = { "1000/sig" })
        val repository = LocalOperationHistoryRepository(history, statusRepo, recorder) { syncAdapters }

        system.put(OWNER, service, DISABLED)
        val firstOp = record(entry(DEFAULT, DISABLED).copy(pmClaimToken = "tok-1"))
        pmBlocks.prepareBlock(AppKey(PKG, OWNER), mapOf(service.id to DEFAULT), installationStamp = "1000/sig").also { prepared ->
            pmBlocks.confirm(prepared, "tok-1")
        }

        // After planApp's refresh reads DISABLED, replace claim with tok-2 right before restore acquires package lock.
        var replaced = false
        system.afterPmRead = {
            if (!replaced) {
                replaced = true
                runBlocking {
                    pmBlocks.prepareBlock(AppKey(PKG, OWNER), mapOf(service.id to DEFAULT), installationStamp = "1000/sig").also { prepared ->
                        pmBlocks.confirm(prepared, "tok-2")
                    }
                }
            }
        }

        assertThat(repository.undoOperation(firstOp)).isEqualTo(empty.copy(skipped = 1))
        assertThat(pm(service)).isEqualTo(DISABLED)
        assertThat(pmBlocks.recordsFor(AppKey(PKG, OWNER)).single().confirmedToken).isEqualTo("tok-2")
        assertThat(undoneBy(repository, firstOp)).isNull()
    }

    @Test
    fun givenUnknownPmReadBackInEarlierIfwOp_whenUndoSinceWithLaterPmBlock_thenPmRestoresToDefaultNotEarlierEnabled() = runTest {
        val repository = repository()
        system.put(OWNER, service, DISABLED)
        store.setBlocked(PKG, mapOf(service to true))
        // Op A: IFW-only block whose read-back failed to read PM (ENABLED -> UNKNOWN).
        record(
            OperationEntry(0, service.key(), service.type, ControlState(ENABLED, IfwBlock.NOT_BLOCKED), ControlState(PmSetting.UNKNOWN, IfwBlock.BLOCKED)),
            timestamp = start + 1.seconds,
        )
        // App later reset PM to DEFAULT, then Op B blocked PM (DEFAULT -> DISABLED, tok-b).
        record(
            OperationEntry(
                0,
                service.key(),
                service.type,
                ControlState(DEFAULT, IfwBlock.BLOCKED),
                ControlState(DISABLED, IfwBlock.BLOCKED),
                pmClaimToken = "tok-b",
                installationStamp = DEFAULT_STAMP,
            ),
            timestamp = start + 2.seconds,
        )
        pmBlocks.prepareBlock(AppKey(PKG, OWNER), mapOf(service.id to DEFAULT), installationStamp = DEFAULT_STAMP).also {
            pmBlocks.confirm(it, "tok-b")
        }

        val pmOnlyRequests = mutableListOf<ControlRequest>()
        componentControl.apply = { request ->
            flow {
                pmOnlyRequests += request
                if (PACKAGE_MANAGER in request.layers) {
                    system.put(OWNER, service, DEFAULT)
                    emit(
                        ControlEvent.PackageDone(
                            PKG,
                            listOf(ComponentOutcome(service.key(), ControlState(DEFAULT, IfwBlock.BLOCKED), ControlResult.ACHIEVED, emptyMap())),
                            pmWrites = setOf(service.id),
                        ),
                    )
                } else {
                    store.setBlocked(PKG, mapOf(service to false))
                    emit(
                        ControlEvent.PackageDone(
                            PKG,
                            listOf(ComponentOutcome(service.key(), ControlState(DEFAULT, IfwBlock.NOT_BLOCKED), ControlResult.ACHIEVED, emptyMap())),
                            ifwWrites = setOf(service.id),
                        ),
                    )
                }
                emit(ControlEvent.Finished(achieved = 1, partial = 0, failed = 0))
            }
        }

        assertThat(repository.undoSince(start)).isEqualTo(empty.copy(restored = 1))
        val pmRequest = pmOnlyRequests.single { PACKAGE_MANAGER in it.layers }
        assertThat(pmRequest.goal).isEqualTo(ControlGoal.UNBLOCK)
        assertThat(pm(service)).isEqualTo(DEFAULT)
    }

    @Test
    fun givenLegacyTokenlessHistoryEntry_whenCurrentClaimIsV2ConfirmedOrPrepared_thenUndoSkips() = runTest {
        val repository = repository()
        system.put(OWNER, service, DISABLED)
        val legacyOp = record(entry(DEFAULT, DISABLED).copy(pmClaimToken = null))

        // Case 1: newer v2 confirmed claim
        pmBlocks.prepareBlock(AppKey(PKG, OWNER), mapOf(service.id to DEFAULT), installationStamp = null).also {
            pmBlocks.confirm(it, "tok-v2")
        }
        assertThat(repository.undoOperation(legacyOp)).isEqualTo(empty.copy(skipped = 1))
        assertThat(pm(service)).isEqualTo(DISABLED)

        // Case 2: unconfirmed prepared claim
        pmBlocks.prepareBlock(AppKey(PKG, OWNER), mapOf(service.id to DEFAULT), installationStamp = null)
        assertThat(repository.undoOperation(legacyOp)).isEqualTo(empty.copy(skipped = 1))
        assertThat(pm(service)).isEqualTo(DISABLED)
        assertThat(undoneBy(repository, legacyOp)).isNull()
    }

    @Test
    fun givenRecordedInstallationStamp_whenLiveStampCannotBeRead_thenUndoFailsClosedAndSkips() = runTest {
        system.install(installedApp(PKG), service)
        pmControl()
        val repository = LocalOperationHistoryRepository(
            history,
            components(backgroundScope, componentControl, readInstallationStamp = { null }),
            recorder,
        ) { syncAdapters }
        system.put(OWNER, service, DISABLED)
        val op = record(entry(DEFAULT, DISABLED).copy(pmClaimToken = "tok-1"))
        pmBlocks.prepareBlock(AppKey(PKG, OWNER), mapOf(service.id to DEFAULT), installationStamp = "1000/sig").also {
            pmBlocks.confirm(it, "tok-1")
        }

        assertThat(repository.undoOperation(op)).isEqualTo(empty.copy(skipped = 1))
        assertThat(pm(service)).isEqualTo(DISABLED)
        assertThat(undoneBy(repository, op)).isNull()
    }

    @Test
    fun givenTwoInstallationsInUndoSinceRange_whenUndone_thenCrossInstallMergeIsSkippedWithoutSplicingBeforePm() = runTest {
        system.install(installedApp(PKG), service)
        pmControl()
        val repository = LocalOperationHistoryRepository(
            history,
            components(backgroundScope, componentControl, readInstallationStamp = { "2000/install-b" }),
            recorder,
        ) { syncAdapters }
        system.put(OWNER, service, DISABLED)

        // Install A disabled component from ENABLED.
        val opA = record(
            entry(ENABLED, DISABLED).copy(pmClaimToken = "tok-a", installationStamp = "1000/install-a"),
            timestamp = start + 1.seconds,
        )
        // App was reinstalled as Install B, then disabled from DEFAULT.
        val opB = record(
            entry(DEFAULT, DISABLED).copy(pmClaimToken = "tok-b", installationStamp = "2000/install-b"),
            timestamp = start + 2.seconds,
        )
        pmBlocks.prepareBlock(AppKey(PKG, OWNER), mapOf(service.id to DEFAULT), installationStamp = "2000/install-b").also {
            pmBlocks.confirm(it, "tok-b")
        }

        assertThat(repository.undoSince(start)).isEqualTo(empty.copy(skipped = 1))
        assertThat(requests).isEmpty()
        assertThat(pm(service)).isEqualTo(DISABLED)
        assertThat(undoneBy(repository, opA)).isNull()
        assertThat(undoneBy(repository, opB)).isNull()
    }

    @Test
    fun givenUnblockFromOldInstallation_whenUndoneAgainstReinstalledApp_thenNewInstallIsNotBlocked() = runTest {
        system.install(installedApp(PKG), service)
        pmControl()
        val repository = LocalOperationHistoryRepository(
            history,
            components(backgroundScope, componentControl, readInstallationStamp = { "2000/install-b" }),
            recorder,
        ) { syncAdapters }
        system.put(OWNER, service, DEFAULT)
        val op = record(entry(DISABLED, DEFAULT).copy(installationStamp = "1000/install-a"))

        assertThat(repository.undoOperation(op)).isEqualTo(empty.copy(skipped = 1))
        assertThat(pm(service)).isEqualTo(DEFAULT)
        assertThat(undoneBy(repository, op)).isNull()
    }

    @Test
    fun givenHistoryEntryWithoutInstallationStamp_whenUndoingPmChange_thenSkippedFailClosed() = runTest {
        val repository = repository()
        system.put(OWNER, service, DEFAULT)
        val op = record(entry(DISABLED, DEFAULT).copy(installationStamp = null))

        assertThat(repository.undoOperation(op)).isEqualTo(empty.copy(skipped = 1))
        assertThat(pm(service)).isEqualTo(DEFAULT)
        assertThat(undoneBy(repository, op)).isNull()
    }

    @Test
    fun givenCombinedOpWithUnknownPmReadBackFollowedByIfwUnblock_whenUndoSince_thenSkippedAndNotMarkedUndone() = runTest {
        val repository = repository()
        system.put(OWNER, service, DISABLED)
        store.setBlocked(PKG, mapOf(service to false))
        // Op A: combined block where PM read-back failed to UNKNOWN while IFW succeeded.
        val opA = record(
            OperationEntry(0, service.key(), service.type, ControlState(DEFAULT, IfwBlock.NOT_BLOCKED), ControlState(PmSetting.UNKNOWN, IfwBlock.BLOCKED)),
            timestamp = start + 1.seconds,
        )
        // Op B: IFW-only unblock while PM remained DISABLED.
        val opB = record(
            OperationEntry(0, service.key(), service.type, ControlState(DISABLED, IfwBlock.BLOCKED), ControlState(DISABLED, IfwBlock.NOT_BLOCKED)),
            timestamp = start + 2.seconds,
        )

        assertThat(repository.undoSince(start)).isEqualTo(empty.copy(skipped = 1))
        assertThat(requests).isEmpty()
        assertThat(undoneBy(repository, opA)).isNull()
        assertThat(undoneBy(repository, opB)).isNull()
    }

    @Test
    fun givenCancelledConcretePmChangesFollowedByCombinedUnknown_whenUndoSince_thenSkippedNotMarkedUndone() = runTest {
        val repository = repository()
        system.put(OWNER, service, DISABLED)
        store.setBlocked(PKG, mapOf(service to false))
        val opA = record(entry(DEFAULT, DISABLED).copy(pmClaimToken = "tok-a"), timestamp = start + 1.seconds)
        val opB = record(entry(DISABLED, DEFAULT), timestamp = start + 2.seconds)
        val opC = record(
            OperationEntry(0, service.key(), service.type, ControlState(DEFAULT, IfwBlock.NOT_BLOCKED), ControlState(PmSetting.UNKNOWN, IfwBlock.BLOCKED)),
            timestamp = start + 3.seconds,
        )
        val opD = record(
            OperationEntry(0, service.key(), service.type, ControlState(DISABLED, IfwBlock.BLOCKED), ControlState(DISABLED, IfwBlock.NOT_BLOCKED)),
            timestamp = start + 4.seconds,
        )

        assertThat(repository.undoSince(start)).isEqualTo(empty.copy(skipped = 1))
        assertThat(requests).isEmpty()
        assertThat(undoneBy(repository, opA)).isNull()
        assertThat(undoneBy(repository, opB)).isNull()
        assertThat(undoneBy(repository, opC)).isNull()
        assertThat(undoneBy(repository, opD)).isNull()
    }

    @Test
    fun givenMissingStampAndComponentAlreadyAtTarget_whenUndone_thenSkippedAndNotMarkedUndone() = runTest {
        val repository = repository()
        system.put(OWNER, service, DEFAULT)
        val op = record(entry(DEFAULT, DISABLED).copy(installationStamp = null))

        assertThat(repository.undoOperation(op)).isEqualTo(empty.copy(skipped = 1))
        assertThat(requests).isEmpty()
        assertThat(undoneBy(repository, op)).isNull()
    }

    @Test
    fun givenCancelledConcreteIfwChangesFollowedByCombinedUnknown_whenUndoSince_thenSkippedNotMarkedUndone() = runTest {
        val repository = repository()
        system.put(OWNER, service, DEFAULT)
        store.setBlocked(PKG, mapOf(service to false))
        val opA = record(
            OperationEntry(0, service.key(), service.type, ControlState(DEFAULT, IfwBlock.NOT_BLOCKED), ControlState(DEFAULT, IfwBlock.BLOCKED)),
            timestamp = start + 1.seconds,
        )
        val opB = record(
            OperationEntry(0, service.key(), service.type, ControlState(DEFAULT, IfwBlock.BLOCKED), ControlState(DEFAULT, IfwBlock.NOT_BLOCKED)),
            timestamp = start + 2.seconds,
        )
        val opC = record(
            OperationEntry(
                0,
                service.key(),
                service.type,
                ControlState(DEFAULT, IfwBlock.NOT_BLOCKED),
                ControlState(DISABLED, IfwBlock.UNKNOWN),
                pmClaimToken = "tok-c",
                installationStamp = DEFAULT_STAMP,
            ),
            timestamp = start + 3.seconds,
        )
        val opD = record(
            OperationEntry(
                0,
                service.key(),
                service.type,
                ControlState(DISABLED, IfwBlock.NOT_BLOCKED),
                ControlState(DEFAULT, IfwBlock.NOT_BLOCKED),
                installationStamp = DEFAULT_STAMP,
            ),
            timestamp = start + 4.seconds,
        )

        assertThat(repository.undoSince(start)).isEqualTo(empty.copy(skipped = 1))
        assertThat(requests).isEmpty()
        assertThat(undoneBy(repository, opA)).isNull()
        assertThat(undoneBy(repository, opB)).isNull()
        assertThat(undoneBy(repository, opC)).isNull()
        assertThat(undoneBy(repository, opD)).isNull()
    }

    @Test
    fun givenUnknownToBlockedToUnknownIfwSequence_whenUndoSince_thenSkippedNotMarkedUndone() = runTest {
        val repository = repository()
        system.put(OWNER, service, DEFAULT)
        store.setBlocked(PKG, mapOf(service to false))
        val opA = record(
            OperationEntry(0, service.key(), service.type, ControlState(DEFAULT, IfwBlock.UNKNOWN), ControlState(DEFAULT, IfwBlock.BLOCKED)),
            timestamp = start + 1.seconds,
        )
        val opB = record(
            OperationEntry(0, service.key(), service.type, ControlState(DEFAULT, IfwBlock.BLOCKED), ControlState(DEFAULT, IfwBlock.UNKNOWN)),
            timestamp = start + 2.seconds,
        )

        assertThat(repository.undoSince(start)).isEqualTo(empty.copy(skipped = 1))
        assertThat(requests).isEmpty()
        assertThat(undoneBy(repository, opA)).isNull()
        assertThat(undoneBy(repository, opB)).isNull()
    }

    @Test
    fun givenUnknownToDisabledToUnknownPmSequence_whenUndoSince_thenSkippedNotMarkedUndone() = runTest {
        val repository = repository()
        system.put(OWNER, service, DEFAULT)
        val opA = record(
            entry(PmSetting.UNKNOWN, DISABLED).copy(pmClaimToken = "tok-a"),
            timestamp = start + 1.seconds,
        )
        val opB = record(
            entry(DISABLED, PmSetting.UNKNOWN),
            timestamp = start + 2.seconds,
        )

        assertThat(repository.undoSince(start)).isEqualTo(empty.copy(skipped = 1))
        assertThat(requests).isEmpty()
        assertThat(undoneBy(repository, opA)).isNull()
        assertThat(undoneBy(repository, opB)).isNull()
    }

    @Test
    fun givenCombinedBlockWherePostWriteStampUnavailable_whenUndone_thenPmRecordedUnknownAndOperationNotMarkedUndone() = runTest {
        system.install(installedApp(PKG), service)
        var stampReads = 0
        val statusRepo = components(
            backgroundScope,
            control = realControl(),
            readInstallationStamp = {
                stampReads++
                // Reads #1..#3 return install A; read #4 (postWriteStamp in afterPackage) temporarily fails; later reads recover.
                if (stampReads == 4) null else DEFAULT_STAMP
            },
        )
        val repository = LocalOperationHistoryRepository(history, statusRepo, recorder) { syncAdapters }

        recorder.withOperation(OperationSource.APP_DETAIL, PKG) { op ->
            statusRepo.control(
                ControlRequest(OWNER, listOf(service), ControlGoal.BLOCK, setOf(PACKAGE_MANAGER, INTENT_FIREWALL)),
                operation = op,
            ).toList()
        }

        val recordedOp = history.observeOperations().first().single()
        val recordedEntry = historyDb.operationHistoryDao().getEntries(recordedOp.id).single()
        assertThat(recordedEntry.afterPm).isEqualTo(PmSetting.UNKNOWN)
        assertThat(recordedEntry.afterIfw).isEqualTo(IfwBlock.BLOCKED)

        val undoResult = repository.undoOperation(recordedOp.id)
        assertThat(undoResult.skipped).isEqualTo(1)
        assertThat(undoneBy(repository, recordedOp.id)).isNull()
        assertThat(system.settings[OWNER to service.id]).isEqualTo(PmSetting.DISABLED)
    }

    @Test
    fun givenCombinedBlockWherePmWriteTookEffectBeforeChannelLost_whenUndone_thenPmRecordedUnknownAndOperationNotMarkedUndone() = runTest {
        system.install(installedApp(PKG), service)
        componentControl.apply = {
            flow {
                system.put(OWNER, service, DISABLED)
                store.setBlocked(PKG, mapOf(service to true))
                val outcome = ComponentOutcome(
                    service.key(),
                    ControlState(DISABLED, IfwBlock.BLOCKED),
                    ControlResult.PARTIAL,
                    mapOf(PACKAGE_MANAGER to ControlFailure.ChannelUnavailable),
                )
                emit(
                    ControlEvent.PackageDone(
                        PKG,
                        listOf(outcome),
                        pmWrites = emptySet(),
                        ifwWrites = setOf(service.id),
                        pmUncertainWrites = setOf(service.id),
                    ),
                )
            }
        }
        val statusRepo = components(backgroundScope, componentControl, readInstallationStamp = { DEFAULT_STAMP })
        val repository = LocalOperationHistoryRepository(history, statusRepo, recorder) { syncAdapters }

        recorder.withOperation(OperationSource.APP_DETAIL, PKG) { op ->
            statusRepo.control(
                ControlRequest(OWNER, listOf(service), ControlGoal.BLOCK, setOf(PACKAGE_MANAGER, INTENT_FIREWALL)),
                operation = op,
            ).toList()
        }

        val recordedOp = history.observeOperations().first().single()
        val recordedEntry = historyDb.operationHistoryDao().getEntries(recordedOp.id).single()
        assertThat(recordedEntry.afterPm).isEqualTo(PmSetting.UNKNOWN)
        assertThat(recordedEntry.afterIfw).isEqualTo(IfwBlock.BLOCKED)

        val undoResult = repository.undoOperation(recordedOp.id)
        assertThat(undoResult.skipped).isEqualTo(1)
        assertThat(undoneBy(repository, recordedOp.id)).isNull()
        assertThat(system.settings[OWNER to service.id]).isEqualTo(PmSetting.DISABLED)
    }

    @Test
    fun givenEarlierUncertainPmWriteFollowedByNormalUnblock_whenUndoSince_thenSkippedWithoutReblocking() = runTest {
        var pmWriteCalls = 0
        val repository = repository(control = realControl { pmWriteCalls++ })
        system.put(OWNER, service, DEFAULT)
        store.setBlocked(PKG, mapOf(service to true))
        val opA = record(
            OperationEntry(
                0,
                service.key(),
                service.type,
                ControlState(DEFAULT, IfwBlock.NOT_BLOCKED),
                ControlState(PmSetting.UNKNOWN, IfwBlock.BLOCKED),
                pmUncertain = true,
            ),
            timestamp = start + 1.seconds,
        )
        val opB = record(
            OperationEntry(
                0,
                service.key(),
                service.type,
                ControlState(DISABLED, IfwBlock.BLOCKED),
                ControlState(DEFAULT, IfwBlock.BLOCKED),
                installationStamp = DEFAULT_STAMP,
            ),
            timestamp = start + 2.seconds,
        )

        val result = repository.undoSince(start)

        assertThat(result.skipped).isEqualTo(1)
        assertThat(pmWriteCalls).isEqualTo(0)
        assertThat(system.settings[OWNER to service.id]).isEqualTo(DEFAULT)
        assertThat(undoneBy(repository, opA)).isNull()
        assertThat(undoneBy(repository, opB)).isNull()
    }

    @Test
    fun givenPmOnlyBatchWhereOneComponentReadsBackUnknown_whenUndone_thenUnknownEntryRecordedAndOperationNotMarkedUndone() = runTest {
        val other = declaration("OtherService", ComponentType.SERVICE)
        system.install(installedApp(PKG), service, other)
        componentControl.apply = { request ->
            flow {
                if (request.goal == ControlGoal.BLOCK) {
                    system.put(OWNER, service, DISABLED)
                    system.put(OWNER, other, DISABLED)
                    val serviceOutcome = ComponentOutcome(service.key(), ControlState(DISABLED, IfwBlock.NOT_BLOCKED), ControlResult.ACHIEVED, emptyMap())
                    val otherOutcome = ComponentOutcome(
                        other.key(),
                        ControlState(PmSetting.UNKNOWN, IfwBlock.NOT_BLOCKED),
                        ControlResult.FAILED,
                        mapOf(PACKAGE_MANAGER to ControlFailure.StateNotConfirmed),
                    )
                    emit(
                        ControlEvent.PackageDone(
                            PKG,
                            listOf(serviceOutcome, otherOutcome),
                            pmWrites = setOf(service.id),
                            pmUncertainWrites = setOf(other.id),
                        ),
                    )
                } else {
                    request.components.forEach { system.put(OWNER, it, DEFAULT) }
                    val outcomes = request.components.map {
                        ComponentOutcome(it.key(), ControlState(DEFAULT, IfwBlock.NOT_BLOCKED), ControlResult.ACHIEVED, emptyMap())
                    }
                    emit(ControlEvent.PackageDone(PKG, outcomes, pmWrites = request.components.mapTo(mutableSetOf()) { it.id }))
                }
            }
        }
        val statusRepo = components(backgroundScope, componentControl, readInstallationStamp = { DEFAULT_STAMP })
        val repository = LocalOperationHistoryRepository(history, statusRepo, recorder) { syncAdapters }

        recorder.withOperation(OperationSource.APP_DETAIL, PKG) { op ->
            statusRepo.control(
                ControlRequest(OWNER, listOf(service, other), ControlGoal.BLOCK, setOf(PACKAGE_MANAGER)),
                operation = op,
            ).toList()
        }

        val recordedOp = history.observeOperations().first().single()
        val entries = historyDb.operationHistoryDao().getEntries(recordedOp.id).associateBy { it.componentName }
        assertThat(entries.keys).containsExactly(service.id.className, other.id.className)
        assertThat(entries.getValue(other.id.className).afterPm).isEqualTo(PmSetting.UNKNOWN)
        assertThat(entries.getValue(other.id.className).pmUncertain).isTrue()

        val undoResult = repository.undoOperation(recordedOp.id)
        assertThat(undoResult.restored).isEqualTo(1)
        assertThat(undoResult.skipped).isEqualTo(1)
        assertThat(undoneBy(repository, recordedOp.id)).isNull()
    }

    @Test
    fun givenIfwWriteSucceededBeforeReplyLost_whenRecordedAndFollowedByUnblock_thenUndoSinceSkipsWithoutReblocking() = runTest {
        system.install(installedApp(PKG), service)
        componentControl.beforeIfw = mapOf(service.id to IfwBlock.NOT_BLOCKED)
        componentControl.apply = {
            flow {
                store.setBlocked(PKG, mapOf(service to true))
                val outcome = ComponentOutcome(
                    service.key(),
                    ControlState(DEFAULT, IfwBlock.BLOCKED),
                    ControlResult.FAILED,
                    mapOf(INTENT_FIREWALL to ControlFailure.WriteFailed("Reply lost")),
                )
                emit(
                    ControlEvent.PackageDone(
                        PKG,
                        listOf(outcome),
                        ifwWrites = emptySet(),
                        ifwUncertainWrites = setOf(service.id),
                    ),
                )
            }
        }
        val statusRepo = components(backgroundScope, componentControl, readInstallationStamp = { DEFAULT_STAMP })
        val repository = LocalOperationHistoryRepository(history, statusRepo, recorder) { syncAdapters }

        recorder.withOperation(OperationSource.APP_DETAIL, PKG) { op ->
            statusRepo.control(
                ControlRequest(OWNER, listOf(service), ControlGoal.BLOCK, setOf(INTENT_FIREWALL)),
                operation = op,
            ).toList()
        }
        val opA = history.observeOperations().first().single()
        val entryA = historyDb.operationHistoryDao().getEntries(opA.id).single()
        assertThat(entryA.afterIfw).isEqualTo(IfwBlock.UNKNOWN)
        assertThat(entryA.ifwUncertain).isTrue()

        store.setBlocked(PKG, mapOf(service to false))
        val opB = record(
            OperationEntry(0, service.key(), service.type, ControlState(DEFAULT, IfwBlock.BLOCKED), ControlState(DEFAULT, IfwBlock.NOT_BLOCKED)),
            timestamp = opA.timestamp + 1.seconds,
        )

        val undoResult = repository.undoSince(opA.timestamp)
        assertThat(undoResult.skipped).isEqualTo(1)
        assertThat(undoneBy(repository, opA.id)).isNull()
        assertThat(undoneBy(repository, opB)).isNull()
        assertThat(store.blocks(PKG, listOf(service)).getValue(service.id)).isEqualTo(IfwBlock.NOT_BLOCKED)
    }

    @Test
    fun givenUndoOfUnblockHitsUncertainPmWrite_whenUndone_thenFailedAndOriginalOperationNotMarkedUndone() = runTest {
        system.install(installedApp(PKG), service)
        system.put(OWNER, service, DEFAULT)
        val opA = record(entry(DISABLED, DEFAULT))
        componentControl.apply = {
            flow {
                system.put(OWNER, service, DISABLED)
                // Simulate PM write applying DISABLED with uncertain reply (pmWrites empty, pmUncertainWrites populated).
                val outcome = ComponentOutcome(service.key(), ControlState(DISABLED, IfwBlock.NOT_BLOCKED), ControlResult.ACHIEVED, emptyMap())
                emit(
                    ControlEvent.PackageDone(
                        PKG,
                        listOf(outcome),
                        pmWrites = emptySet(),
                        pmUncertainWrites = setOf(service.id),
                    ),
                )
            }
        }
        val statusRepo = components(backgroundScope, componentControl, readInstallationStamp = { DEFAULT_STAMP })
        val repository = LocalOperationHistoryRepository(history, statusRepo, recorder) { syncAdapters }

        val undoResult = repository.undoOperation(opA)

        assertThat(undoResult.failed).isEqualTo(1)
        assertThat(undoneBy(repository, opA)).isNull()
    }

    @Test
    fun givenOwnerIfwUncertainWriteAndWorkIfwUnblock_whenUndoSince_thenWorkUserSkipsWithoutReblocking() = runTest {
        system.install(installedApp(PKG, OWNER), service)
        system.install(installedApp(PKG, WORK), service)
        store.setBlocked(PKG, mapOf(service to false))
        val repository = repository(control = realControl())
        val opOwner = record(
            OperationEntry(
                0,
                service.key(OWNER),
                service.type,
                ControlState(DEFAULT, IfwBlock.NOT_BLOCKED),
                ControlState(DEFAULT, IfwBlock.UNKNOWN),
                ifwUncertain = true,
            ),
            timestamp = start + 1.seconds,
        )
        val opWork = record(
            OperationEntry(
                0,
                service.key(WORK),
                service.type,
                ControlState(DEFAULT, IfwBlock.BLOCKED),
                ControlState(DEFAULT, IfwBlock.NOT_BLOCKED),
            ),
            timestamp = start + 2.seconds,
        )

        val result = repository.undoSince(start)

        assertThat(result.skipped).isEqualTo(2)
        assertThat(store.blocks(PKG, listOf(service)).getValue(service.id)).isEqualTo(IfwBlock.NOT_BLOCKED)
        assertThat(undoneBy(repository, opOwner)).isNull()
        assertThat(undoneBy(repository, opWork)).isNull()
    }

    @Test
    fun givenStaleIfwCacheBlockedWhenUncertainReblockFollowedByUnblock_whenUndoSince_thenSkipsWithoutReblocking() = runTest {
        system.install(installedApp(PKG), service)
        // Stale cache says BLOCKED; external tool unblocked it, then Blocker re-blocked with lost reply (read-back BLOCKED == stale before).
        componentControl.beforeIfw = mapOf(service.id to IfwBlock.BLOCKED)
        componentControl.apply = {
            flow {
                store.setBlocked(PKG, mapOf(service to true))
                val outcome = ComponentOutcome(
                    service.key(),
                    ControlState(DEFAULT, IfwBlock.BLOCKED),
                    ControlResult.FAILED,
                    mapOf(INTENT_FIREWALL to ControlFailure.WriteFailed("Reply lost")),
                )
                emit(
                    ControlEvent.PackageDone(
                        PKG,
                        listOf(outcome),
                        ifwWrites = emptySet(),
                        ifwUncertainWrites = setOf(service.id),
                    ),
                )
            }
        }
        val statusRepo = components(backgroundScope, componentControl, readInstallationStamp = { DEFAULT_STAMP })
        val repository = LocalOperationHistoryRepository(history, statusRepo, recorder) { syncAdapters }

        recorder.withOperation(OperationSource.APP_DETAIL, PKG) { op ->
            statusRepo.control(
                ControlRequest(OWNER, listOf(service), ControlGoal.BLOCK, setOf(INTENT_FIREWALL)),
                operation = op,
            ).toList()
        }
        val opA = history.observeOperations().first().single()
        val entryA = historyDb.operationHistoryDao().getEntries(opA.id).single()
        assertThat(entryA.afterIfw).isEqualTo(IfwBlock.UNKNOWN)
        assertThat(entryA.ifwUncertain).isTrue()

        store.setBlocked(PKG, mapOf(service to false))
        val opB = record(
            OperationEntry(0, service.key(), service.type, ControlState(DEFAULT, IfwBlock.BLOCKED), ControlState(DEFAULT, IfwBlock.NOT_BLOCKED)),
            timestamp = opA.timestamp + 1.seconds,
        )

        val undoResult = repository.undoSince(opA.timestamp)
        assertThat(undoResult.skipped).isEqualTo(1)
        assertThat(undoneBy(repository, opA.id)).isNull()
        assertThat(undoneBy(repository, opB)).isNull()
        assertThat(store.blocks(PKG, listOf(service)).getValue(service.id)).isEqualTo(IfwBlock.NOT_BLOCKED)
    }

    @Test
    fun givenFirstUndoOfUnblockLeftUnconfirmedClaim_whenRetried_thenSkipsAndDoesNotMarkUndone() = runTest {
        system.install(installedApp(PKG), service)
        system.put(OWNER, service, DEFAULT)
        val opA = record(entry(DISABLED, DEFAULT))
        componentControl.apply = {
            flow {
                system.put(OWNER, service, DISABLED)
                val outcome = ComponentOutcome(service.key(), ControlState(DISABLED, IfwBlock.NOT_BLOCKED), ControlResult.ACHIEVED, emptyMap())
                emit(
                    ControlEvent.PackageDone(
                        PKG,
                        listOf(outcome),
                        pmWrites = emptySet(),
                        pmUncertainWrites = setOf(service.id),
                    ),
                )
            }
        }
        val statusRepo = components(backgroundScope, componentControl, readInstallationStamp = { DEFAULT_STAMP })
        val repository = LocalOperationHistoryRepository(history, statusRepo, recorder) { syncAdapters }

        assertThat(repository.undoOperation(opA).failed).isEqualTo(1)
        assertThat(pmBlocks.recordsFor(AppKey(PKG, OWNER)).single().isConfirmedOrLegacy).isFalse()

        // Retrying Undo sees current == DISABLED, but the unconfirmed claim must NOT allow ALREADY_AT_TARGET.
        val retry = repository.undoOperation(opA)
        assertThat(retry.skipped).isEqualTo(1)
        assertThat(undoneBy(repository, opA)).isNull()
    }

    private fun TestScope.repository(
        control: ComponentControl = componentControl,
        claimedWakeBlocks: suspend (UserId, Set<ComponentId>) -> List<ComponentId> = { _, _ -> emptyList() },
    ): LocalOperationHistoryRepository {
        system.install(installedApp(PKG), service)
        pmControl()
        return LocalOperationHistoryRepository(
            history,
            components(backgroundScope, control, readInstallationStamp = { DEFAULT_STAMP }, claimedWakeBlocks = claimedWakeBlocks),
            recorder,
        ) { syncAdapters }
    }

    private fun pmControl(
        failure: ControlFailure? = null,
        readBack: PmSetting? = null,
        beforePackage: suspend (String) -> Unit = {},
    ) {
        componentControl.apply = { request ->
            flow {
                requests += request
                assertThat(request.layers).containsExactly(PACKAGE_MANAGER)
                val next = when (request.goal) {
                    ControlGoal.BLOCK -> DISABLED
                    ControlGoal.UNBLOCK -> DEFAULT
                    ControlGoal.ENABLE_EXPLICIT -> ENABLED
                    ControlGoal.ENABLE -> error("Expected an exact PM goal")
                }
                for ((pkg, declarations) in request.components.groupBy { it.id.packageName }) {
                    beforePackage(pkg)
                    val outcomes = declarations.map { declaration ->
                        val before = pm(declaration, request.user)
                        assertThat(before).isEqualTo(request.expectedPm)
                        if (failure == null) system.put(request.user, declaration, readBack ?: next)
                        ComponentOutcome(
                            declaration.key(request.user),
                            clear.copy(pm = pm(declaration, request.user)),
                            if (failure == null) ControlResult.ACHIEVED else ControlResult.FAILED,
                            if (failure == null) emptyMap() else mapOf(PACKAGE_MANAGER to failure),
                        )
                    }
                    val written = outcomes.filter { it.state.pm == next && failure == null }.mapTo(mutableSetOf()) { it.key.id }
                    emit(ControlEvent.PackageDone(pkg, outcomes, pmWrites = written))
                }
            }
        }
    }

    private fun ComponentDeclaration.key(user: UserId = OWNER) = ComponentKey(id, user)

    private fun pm(declaration: ComponentDeclaration, user: UserId = OWNER) = system.settings[user to declaration.id] ?: DEFAULT

    private fun entry(before: PmSetting, after: PmSetting, component: ComponentDeclaration = service, user: UserId = OWNER) = OperationEntry(
        0,
        component.key(user),
        component.type,
        clear.copy(pm = before),
        clear.copy(pm = after),
        installationStamp = DEFAULT_STAMP.takeIf { before != after },
    )

    private companion object {
        const val DEFAULT_STAMP = "1000/default-sig"
    }

    private suspend fun record(
        vararg entries: OperationEntry,
        source: OperationSource = OperationSource.APP_DETAIL,
        timestamp: Instant = start,
    ) = history.insertOperation(OperationEntity(timestamp = timestamp, source = source), entries.map { it.asEntity() })

    private suspend fun undoneBy(repository: LocalOperationHistoryRepository, id: Long) = repository.observeOperations().first().single { it.id == id }.undoneByOperationId
}
