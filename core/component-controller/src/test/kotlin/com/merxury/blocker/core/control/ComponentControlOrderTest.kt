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

import android.content.pm.PackageManager
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ControlLayer
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.control.ComponentWriteObserver
import com.merxury.blocker.core.model.control.ControlEvent
import com.merxury.blocker.core.model.control.ControlFailure
import com.merxury.blocker.core.model.control.ControlResult
import com.merxury.blocker.core.model.privileged.CallFailure
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.privileged.UnavailableReason
import com.merxury.blocker.core.model.system.ReadFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private val MAIN = declaration("Main")
private val SYNC = declaration("Sync", ComponentType.SERVICE)
private val OTHER_MAIN = declaration("Main", packageName = OTHER_PKG)
private val THIRD_MAIN = declaration("Main", packageName = "com.example.third")

/** Packages in order, one lock per package, duplicates and cancellation. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ComponentControlOrderTest {

    private val fixture = ControlFixture()

    @Test
    fun givenSeveralPackages_whenApply_thenOneEventPerPackageInRequestOrderThenFinished() = runTest {
        fixture.control.apply(block(PM_ONLY, OTHER_MAIN, MAIN, THIRD_MAIN, SYNC)).test {
            val first = awaitItem() as ControlEvent.PackageDone
            assertThat(first.packageName).isEqualTo(OTHER_PKG)
            assertThat(first.outcomes.map { it.key.id }).containsExactly(OTHER_MAIN.id)
            val second = awaitItem() as ControlEvent.PackageDone
            assertThat(second.packageName).isEqualTo(PKG)
            assertThat(second.outcomes.map { it.key.id }).containsExactly(MAIN.id, SYNC.id).inOrder()
            assertThat((awaitItem() as ControlEvent.PackageDone).packageName).isEqualTo(THIRD_MAIN.id.packageName)
            assertThat(awaitItem()).isEqualTo(ControlEvent.Finished(achieved = 4, partial = 0, failed = 0))
            awaitComplete()
        }
    }

    @Test
    fun givenDuplicates_whenApply_thenEachComponentInOneOutcome() = runTest {
        val events = fixture.run(block(PM_ONLY, MAIN, SYNC, MAIN, OTHER_MAIN, MAIN))

        assertThat(events.outcomes().map { it.key.id }).containsExactly(MAIN.id, SYNC.id, OTHER_MAIN.id).inOrder()
        assertThat(fixture.executor.calls.map { it.components.size }).containsExactly(2, 1)
        assertThat(events.last()).isEqualTo(ControlEvent.Finished(achieved = 3, partial = 0, failed = 0))
    }

    @Test
    fun givenNoComponents_whenApply_thenOnlyFinishedAndNoConnect() = runTest {
        fixture.channel.mutableState.value = ChannelState.Unavailable(UnavailableReason.NOT_CHECKED)

        fixture.control.apply(block(PM_ONLY)).test {
            assertThat(awaitItem()).isEqualTo(ControlEvent.Finished(0, 0, 0))
            awaitComplete()
        }
        assertThat(fixture.channel.connectCount).isEqualTo(0)
    }

    @Test
    fun givenBatchRefused_whenApplyingPmOneAtATime_thenReportsEachWriteAsItCompletes() = runTest {
        val held = CompletableDeferred<Unit>()
        val protected = declaration("Protected")
        fixture.system.protected += protected.id
        fixture.system.beforeSet = { call ->
            if (call.components.singleOrNull()?.className == SYNC.id.className) held.await()
        }
        val observer = WriteObserver()

        val applying = launch { fixture.control.apply(block(PM_ONLY, MAIN, SYNC, protected), observer).toList() }
        runCurrent()

        try {
            assertThat(applying.isActive).isTrue()
            assertThat(observer.writes).containsExactly(listOf(MAIN.id))
        } finally {
            held.complete(Unit)
        }
        applying.join()
        assertThat(observer.writes).containsExactly(listOf(MAIN.id), listOf(SYNC.id)).inOrder()
    }

    @Test
    fun givenAQueuedControlCannotStartWriting_whenItsReadFinishes_thenNothingIsWritten() = runTest {
        val held = CompletableDeferred<Unit>()
        fixture.system.beforeRead = { held.await() }
        val observer = WriteObserver()
        val applying = launch { fixture.control.apply(block(BOTH, MAIN), observer).toList() }
        runCurrent()

        observer.allowed = false
        held.complete(Unit)
        applying.join()

        assertThat(observer.writes).isEmpty()
        assertThat(fixture.executor.calls).isEmpty()
        assertThat(fixture.ifwWrites).isEmpty()
    }

    @Test
    fun givenOneExistingIfwBlock_whenApplyingAnother_thenReportsOnlyTheRuleThatChanged() = runTest {
        fixture.blockInIfw(MAIN)
        val observer = WriteObserver()

        fixture.control.apply(block(IFW_ONLY, MAIN, SYNC), observer).toList()

        assertThat(observer.writes).containsExactly(listOf(SYNC.id))
    }

    @Test
    fun givenTwoAppliesOnSamePackage_whenConcurrent_thenSecondStartsAfterFirstReadBack() = runTest {
        val held = CompletableDeferred<Unit>()
        fixture.system.beforeSet = { if (it.newState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED) held.await() }

        val blocking = launch { fixture.run(block(PM_ONLY, MAIN)) }
        runCurrent()
        val unblocking = launch { fixture.run(unblock(MAIN)) }
        runCurrent()
        assertThat(fixture.system.log).containsExactly("read $PKG", "set $PKG 1 DISABLED")
        held.complete(Unit)
        blocking.join()
        unblocking.join()

        assertThat(fixture.system.log).containsExactly(
            "read $PKG",
            "set $PKG 1 DISABLED",
            "read $PKG",
            "read $PKG",
            "set $PKG 1 DEFAULT",
            "read $PKG",
        ).inOrder()
        assertThat(fixture.pm(MAIN)).isEqualTo(PmSetting.DEFAULT)
    }

    @Test
    fun givenPackageLockHeldByAnotherFeature_whenApply_thenWaitsForItBeforeReading() = runTest {
        val held = CompletableDeferred<Unit>()
        val other = launch { fixture.locks.withLock(PKG) { held.await() } }
        runCurrent()

        val applying = launch { fixture.run(block(PM_ONLY, MAIN)) }
        runCurrent()
        assertThat(fixture.system.log).isEmpty()
        held.complete(Unit)
        other.join()
        applying.join()

        assertThat(fixture.system.log).containsExactly("read $PKG", "set $PKG 1 DISABLED", "read $PKG").inOrder()
    }

    @Test
    fun givenApplyHeldOnOnePackage_whenAnotherPackageApplied_thenItProceeds() = runTest {
        val held = CompletableDeferred<Unit>()
        fixture.system.beforeSet = { if (it.components.single().packageName == PKG) held.await() }

        val blocking = launch { fixture.run(block(PM_ONLY, MAIN)) }
        runCurrent()
        val other = fixture.run(block(PM_ONLY, OTHER_MAIN))

        assertThat(other.outcomeOf(OTHER_MAIN).result).isEqualTo(ControlResult.ACHIEVED)
        assertThat(blocking.isActive).isTrue()
        held.complete(Unit)
        blocking.join()
    }

    @Test
    fun givenRequestOverManyPackages_whenTwoRunConcurrently_thenBothFinish() = runTest {
        val first = launch { fixture.run(block(PM_ONLY, MAIN, OTHER_MAIN, THIRD_MAIN)) }
        val second = launch { fixture.run(block(PM_ONLY, THIRD_MAIN, OTHER_MAIN, MAIN)) }
        first.join()
        second.join()

        assertThat(listOf(MAIN, OTHER_MAIN, THIRD_MAIN).map { fixture.pm(it) }).containsExactly(PmSetting.DISABLED, PmSetting.DISABLED, PmSetting.DISABLED)
    }

    @Test
    fun givenCollectorStopsAfterFirstPackage_whenApply_thenNextPackageNotStarted() = runTest {
        val first = fixture.control.apply(block(PM_ONLY, MAIN, OTHER_MAIN)).first()

        assertThat((first as ControlEvent.PackageDone).packageName).isEqualTo(PKG)
        assertThat(fixture.system.log).containsExactly("read $PKG", "set $PKG 1 DISABLED", "read $PKG").inOrder()
        assertThat(fixture.pm(OTHER_MAIN)).isEqualTo(PmSetting.DEFAULT)
    }

    @Test
    fun givenCancelledWhileChanging_whenCollecting_thenPackageReadBackAndNoFurtherPackage() = runTest {
        val held = CompletableDeferred<Unit>()
        fixture.system.beforeSet = { held.await() }
        val events = mutableListOf<ControlEvent>()

        val job = launch { fixture.control.apply(block(PM_ONLY, MAIN, OTHER_MAIN)).toList(events) }
        runCurrent()
        job.cancel()
        held.complete(Unit)
        job.join()

        assertThat(fixture.system.log).containsExactly("read $PKG", "set $PKG 1 DISABLED", "read $PKG").inOrder()
        assertThat(fixture.pm(MAIN)).isEqualTo(PmSetting.DISABLED)
        assertThat(events).isEmpty()
    }

    @Test
    fun givenPmWriteCancelledAfterItStarts_whenWakeTakesTheLock_thenJournalAndReadBackAreAlreadyStored() = runTest {
        val readingBack = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        val persisted = mutableListOf<ControlEvent.PackageDone>()
        val journal = mutableSetOf<ComponentId>()
        val persistence = object : ComponentControlPersistence {
            override suspend fun beforePmBlock(app: AppKey, before: Map<ComponentId, PmSetting>) {
                journal += before.keys
            }

            override suspend fun afterPackage(event: ControlEvent.PackageDone, alreadyDisabled: Set<ComponentId>, before: Map<ComponentId, ControlState>) {
                persisted += event
            }
        }
        fixture.system.beforeSet = {
            assertThat(journal).containsExactly(MAIN.id)
            assertThat(persisted).isEmpty()
        }
        fixture.system.beforeRead = {
            if (fixture.pm(MAIN, WORK) == PmSetting.DISABLED) {
                readingBack.complete(Unit)
                reply.await()
            }
        }

        val control = launch { fixture.control.apply(block(PM_ONLY, MAIN, OTHER_MAIN, user = WORK), persistence = persistence).collect() }
        readingBack.await()
        control.cancel()
        val wake = async {
            fixture.locks.withLock(PKG) {
                assertThat(journal).containsExactly(MAIN.id)
                assertThat(persisted.single().pmWrites).containsExactly(MAIN.id)
                assertThat(persisted.single().outcomes.single().state.pm).isEqualTo(PmSetting.DISABLED)
            }
        }
        runCurrent()
        assertThat(wake.isCompleted).isFalse()
        reply.complete(Unit)
        wake.await()
        control.join()
        assertThat(fixture.pm(OTHER_MAIN, WORK)).isEqualTo(PmSetting.DEFAULT)
    }

    @Test
    fun givenOwnPackageInAnotherUser_whenBlockingWithFirewallOrBoth_thenOnlyThePmRequestTakesEffect() = runTest {
        val own = declaration("Main", packageName = "com.merxury.blocker.test")
        fixture.control.apply(block(IFW_ONLY, own, user = WORK)).test {
            val event = awaitItem() as ControlEvent.PackageDone
            assertThat(event.outcomes.single().result).isEqualTo(ControlResult.SKIPPED)
            assertThat(event.outcomes.single().failures.values).containsExactly(ControlFailure.FirewallProtectedComponent)
            assertThat((awaitItem() as ControlEvent.Finished).skipped).isEqualTo(1)
            awaitComplete()
        }

        val outcome = fixture.run(block(BOTH, own, user = WORK)).outcomeOf(own, WORK)

        assertThat(outcome.result).isEqualTo(ControlResult.ACHIEVED)
        assertThat(fixture.pm(own, WORK)).isEqualTo(PmSetting.DISABLED)
        assertThat(fixture.pm(own, OWNER)).isEqualTo(PmSetting.DEFAULT)
        assertThat(fixture.ifwWrites).isEmpty()
    }

    @Test
    fun givenCancelledBeforeChanging_whenWaitingForLock_thenNothingSent() = runTest {
        val held = CompletableDeferred<Unit>()
        fixture.system.beforeSet = { held.await() }

        val holder = launch { fixture.run(block(PM_ONLY, MAIN)) }
        runCurrent()
        val waiter = launch { fixture.run(block(PM_ONLY, SYNC)) }
        runCurrent()
        waiter.cancel()
        held.complete(Unit)
        holder.join()
        waiter.join()

        assertThat(fixture.executor.calls.flatMap { call -> call.components.map { it.className } }).containsExactly(MAIN.id.className)
        assertThat(fixture.pm(SYNC)).isEqualTo(PmSetting.DEFAULT)
    }

    @Test
    fun givenIdentityChangesDuringBeforePmBlock_whenBlocking_thenSkipsPmWrite() = runTest {
        var identityIntact = true
        val persistence = object : ComponentControlPersistence {
            override suspend fun canCommitPmWrite(app: AppKey): Boolean = identityIntact

            override suspend fun beforePmBlock(app: AppKey, before: Map<ComponentId, PmSetting>) {
                // Reinstall happens while persisting prepared block records.
                identityIntact = false
            }

            override suspend fun afterPackage(
                event: ControlEvent.PackageDone,
                alreadyDisabled: Set<ComponentId>,
                before: Map<ComponentId, ControlState>,
            ) = Unit
        }

        val events = fixture.control.apply(block(PM_ONLY, MAIN), persistence = persistence).toList()
        val done = events.filterIsInstance<ControlEvent.PackageDone>().single()

        assertThat(fixture.executor.calls).isEmpty()
        assertThat(done.pmWrites).isEmpty()
        assertThat(done.outcomes.single().result).isEqualTo(ControlResult.SKIPPED)
        assertThat(fixture.pm(MAIN)).isEqualTo(PmSetting.DEFAULT)
    }

    @Test
    fun givenIdentityChangesBetweenPerComponentPmWrites_whenBlocking_thenStopsBeforeMutatingRemainingComponents() = runTest {
        var identityIntact = true
        val protected = declaration("Protected")
        fixture.system.protected += protected.id
        val persistence = object : ComponentControlPersistence {
            override suspend fun canCommitPmWrite(app: AppKey): Boolean = identityIntact

            override suspend fun beforePmBlock(app: AppKey, before: Map<ComponentId, PmSetting>) = Unit

            override suspend fun afterPackage(
                event: ControlEvent.PackageDone,
                alreadyDisabled: Set<ComponentId>,
                before: Map<ComponentId, ControlState>,
            ) = Unit
        }
        fixture.system.beforeSet = { call ->
            if (call.components.singleOrNull()?.className == MAIN.id.className) {
                // Package is reinstalled immediately after the first per-component PM call.
                identityIntact = false
            }
        }

        val events = fixture.control.apply(block(PM_ONLY, MAIN, SYNC, protected), persistence = persistence).toList()
        val done = events.filterIsInstance<ControlEvent.PackageDone>().single()
        val byId = done.outcomes.associateBy { it.key.id }

        val singleCalls = fixture.executor.calls.filter { it.components.size == 1 }.map { it.components.single().className }
        assertThat(singleCalls).containsExactly(MAIN.id.className)
        assertThat(byId.getValue(SYNC.id).result).isEqualTo(ControlResult.SKIPPED)
        assertThat(done.pmWrites).doesNotContain(SYNC.id)
        assertThat(fixture.pm(SYNC)).isEqualTo(PmSetting.DEFAULT)
    }

    @Test
    fun givenComponentChangesDuringPerComponentGuardedBlock_whenBlocking_thenRecheckSkipsChangedComponent() = runTest {
        val protected = declaration("Protected")
        fixture.system.protected += protected.id
        fixture.system.beforeSet = { call ->
            if (call.components.singleOrNull()?.className == MAIN.id.className) {
                // App itself disables SYNC while MAIN is being written.
                fixture.system.settings[OWNER to SYNC.id] = PmSetting.DISABLED
            }
        }

        val request = block(PM_ONLY, MAIN, SYNC, protected).copy(expectedPm = PmSetting.DEFAULT)
        val events = fixture.control.apply(request).toList()
        val done = events.filterIsInstance<ControlEvent.PackageDone>().single()
        val byId = done.outcomes.associateBy { it.key.id }

        val singleCalls = fixture.executor.calls.filter { it.components.size == 1 }.map { it.components.single().className }
        assertThat(singleCalls).containsExactly(MAIN.id.className, protected.id.className)
        assertThat(byId.getValue(SYNC.id).result).isEqualTo(ControlResult.SKIPPED)
        assertThat(done.pmWrites).doesNotContain(SYNC.id)
        assertThat(fixture.pm(SYNC)).isEqualTo(PmSetting.DISABLED)
    }

    @Test
    fun givenAppSelfDisablesDuringCanCommitPmWrite_whenBlocking_thenPrivilegedCallSkipsWriteAndExcludesFromPmWrites() = runTest {
        var commitChecks = 0
        val persistence = object : ComponentControlPersistence {
            override suspend fun canCommitPmWrite(app: AppKey): Boolean {
                commitChecks++
                // During the final identity check right before the privileged write, the app disables MAIN itself.
                if (commitChecks == 2) {
                    fixture.system.settings[OWNER to MAIN.id] = PmSetting.DISABLED
                }
                return true
            }

            override suspend fun beforePmBlock(app: AppKey, before: Map<ComponentId, PmSetting>) = Unit

            override suspend fun afterPackage(
                event: ControlEvent.PackageDone,
                alreadyDisabled: Set<ComponentId>,
                before: Map<ComponentId, ControlState>,
            ) = Unit
        }

        val events = fixture.control.apply(block(PM_ONLY, MAIN), persistence = persistence).toList()
        val done = events.filterIsInstance<ControlEvent.PackageDone>().single()

        assertThat(commitChecks).isEqualTo(2)
        assertThat(fixture.executor.calls).isEmpty()
        assertThat(done.pmWrites).isEmpty()
        assertThat(fixture.pm(MAIN)).isEqualTo(PmSetting.DISABLED)
    }

    @Test
    fun givenAppSelfDisablesComponentDuringUnguardedPerComponentBlock_whenBlocking_thenSkipsWriteAndExcludesFromPmWrites() = runTest {
        val protected = declaration("Protected")
        fixture.system.protected += protected.id
        fixture.system.beforeSet = { call ->
            if (call.components.singleOrNull()?.className == MAIN.id.className) {
                // App itself disables SYNC before Blocker's unguarded BLOCK reaches it.
                fixture.system.settings[OWNER to SYNC.id] = PmSetting.DISABLED
            }
        }

        val events = fixture.control.apply(block(PM_ONLY, MAIN, SYNC, protected)).toList()
        val done = events.filterIsInstance<ControlEvent.PackageDone>().single()

        val singleCalls = fixture.executor.calls.filter { it.components.size == 1 }.map { it.components.single().className }
        assertThat(singleCalls).containsExactly(MAIN.id.className, protected.id.className)
        assertThat(done.pmWrites).containsExactly(MAIN.id)
        assertThat(fixture.pm(SYNC)).isEqualTo(PmSetting.DISABLED)
    }

    @Test
    fun givenAppChangesDisabledToEnabledDuringCanCommitPmWrite_whenUnblocking_thenPrivilegedCallPreservesEnabled() = runTest {
        val shippedOff = declaration("ShippedOff", enabledInManifest = false)
        fixture.system.settings[OWNER to shippedOff.id] = PmSetting.DISABLED
        var commitChecks = 0
        val persistence = object : ComponentControlPersistence {
            override suspend fun canCommitPmWrite(app: AppKey): Boolean {
                commitChecks++
                // During the final identity check right before UNBLOCK, the app explicitly enables the component.
                if (commitChecks == 2) {
                    fixture.system.settings[OWNER to shippedOff.id] = PmSetting.ENABLED
                }
                return true
            }

            override suspend fun beforePmBlock(app: AppKey, before: Map<ComponentId, PmSetting>) = Unit

            override suspend fun afterPackage(
                event: ControlEvent.PackageDone,
                alreadyDisabled: Set<ComponentId>,
                before: Map<ComponentId, ControlState>,
            ) = Unit
        }

        val events = fixture.control.apply(unblock(shippedOff, layers = PM_ONLY), persistence = persistence).toList()
        val done = events.filterIsInstance<ControlEvent.PackageDone>().single()

        assertThat(commitChecks).isEqualTo(2)
        assertThat(fixture.executor.calls).isEmpty()
        assertThat(done.pmWrites).isEmpty()
        assertThat(fixture.pm(shippedOff)).isEqualTo(PmSetting.ENABLED)
    }

    @Test
    fun givenMixedKnownAndUnknownUnblock_whenUnknownProtectedOrIdentityChanges_thenKnownWritePreservedAndGroupsIsolated() = runTest {
        fixture.system.settings[OWNER to MAIN.id] = PmSetting.DISABLED
        fixture.system.settings[OWNER to SYNC.id] = PmSetting.UNKNOWN
        fixture.system.protected += SYNC.id
        var identityIntact = true
        val persistence = object : ComponentControlPersistence {
            override suspend fun canCommitPmWrite(app: AppKey): Boolean = identityIntact

            override suspend fun beforePmBlock(app: AppKey, before: Map<ComponentId, PmSetting>) = Unit

            override suspend fun afterPackage(
                event: ControlEvent.PackageDone,
                alreadyDisabled: Set<ComponentId>,
                before: Map<ComponentId, ControlState>,
            ) = Unit
        }
        fixture.system.beforeSet = { call ->
            if (call.components.singleOrNull()?.className == MAIN.id.className) {
                // Reinstall happens between the known group and the unknown group.
                identityIntact = false
            }
        }

        val events = fixture.control.apply(unblock(MAIN, SYNC, layers = PM_ONLY), persistence = persistence).toList()
        val done = events.filterIsInstance<ControlEvent.PackageDone>().single()
        val byId = done.outcomes.associateBy { it.key.id }

        assertThat(fixture.executor.calls.flatMap { call -> call.components.map { it.className } })
            .containsExactly(MAIN.id.className)
        assertThat(done.pmWrites).containsExactly(MAIN.id)
        assertThat(byId.getValue(SYNC.id).result).isEqualTo(ControlResult.SKIPPED)
    }

    @Test
    fun givenDispatchedPmWriteFailsWithChannelUnavailableAfterApplying_whenBlockingWithBoth_thenReportsPmUncertainWrite() = runTest {
        fixture.system.beforeSet = {
            // Simulate root daemon applying DISABLED and crashing before returning the reply.
            fixture.system.put(OWNER, SYNC.id, PmSetting.DISABLED)
            fixture.system.callFailure = CallFailure.ChannelUnavailable
        }

        val events = fixture.control.apply(block(BOTH, SYNC)).toList()
        val done = events.filterIsInstance<ControlEvent.PackageDone>().single()

        assertThat(done.pmWrites).isEmpty()
        assertThat(done.pmUncertainWrites).containsExactly(SYNC.id)
        assertThat(done.ifwWrites).containsExactly(SYNC.id)
    }

    @Test
    fun givenBatchPmWriteFailsWithSystemErrorAfterApplying_whenBlocking_thenDoesNotRetryPerComponentAndReportsPmUncertainWrites() = runTest {
        fixture.system.beforeSet = { call ->
            // Simulate batch applying DISABLED to both components and failing with SystemError before reply.
            call.components.forEach { fixture.system.put(OWNER, ComponentId(it.packageName, it.className), PmSetting.DISABLED) }
            fixture.system.callFailure = CallFailure.SystemError("Reply lost")
        }

        val events = fixture.control.apply(block(BOTH, MAIN, SYNC)).toList()
        val done = events.filterIsInstance<ControlEvent.PackageDone>().single()

        assertThat(fixture.executor.calls).hasSize(1)
        assertThat(done.pmWrites).isEmpty()
        assertThat(done.pmUncertainWrites).containsExactly(MAIN.id, SYNC.id)
        assertThat(done.ifwWrites).containsExactly(MAIN.id, SYNC.id)
    }

    @Test
    fun givenPmWriteSucceedsButReadBackIsUnknown_whenBlocking_thenReportsPmUncertainWrite() = runTest {
        var reads = 0
        fixture.system.beforeRead = {
            reads++
            if (reads == 2) {
                fixture.system.readFailure = ReadFailure.ChannelUnavailable
            }
        }

        val events = fixture.control.apply(block(PM_ONLY, MAIN)).toList()
        val done = events.filterIsInstance<ControlEvent.PackageDone>().single()

        assertThat(done.pmWrites).isEmpty()
        assertThat(done.pmUncertainWrites).containsExactly(MAIN.id)
    }

    @Test
    fun givenWriteObserverRejectsCanCommitPmWrite_whenBlockingPmOnly_thenAbortsBeforePmDispatchAndSkips() = runTest {
        val seenIdentities = mutableListOf<PrivilegedIdentity?>()
        val observer = WriteObserver().apply {
            onCanCommit = { identity ->
                seenIdentities += identity
                identity == PrivilegedIdentity.ROOT
            }
        }
        fixture.channel.mutableState.value = ChannelState.Ready(PrivilegedIdentity.SHELL)

        val events = fixture.control.apply(block(PM_ONLY, MAIN), observer).toList()
        val done = events.filterIsInstance<ControlEvent.PackageDone>().single()

        assertThat(seenIdentities).containsExactly(PrivilegedIdentity.SHELL)
        assertThat(fixture.executor.calls).isEmpty()
        assertThat(observer.writes).isEmpty()
        assertThat(done.outcomes.single().result).isEqualTo(ControlResult.SKIPPED)
        assertThat(done.outcomes.single().failures[ControlLayer.PACKAGE_MANAGER]).isEqualTo(ControlFailure.StateNotConfirmed)
    }
}

private class WriteObserver : ComponentWriteObserver {
    var allowed = true
    var onCanCommit: (PrivilegedIdentity?) -> Boolean = { true }
    val writes = mutableListOf<List<ComponentId>>()

    override fun canStart(): Boolean = allowed

    override suspend fun canCommitPmWrite(app: AppKey, identity: PrivilegedIdentity?): Boolean = onCanCommit(identity)

    override fun onWrite(components: Collection<ComponentId>) {
        writes += components.toList()
    }
}
