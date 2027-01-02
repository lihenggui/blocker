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

package com.merxury.blocker.core.domain.control

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.data.device.ComponentStatusRepository
import com.merxury.blocker.core.data.device.PackageControlActivity
import com.merxury.blocker.core.data.history.OperationScope
import com.merxury.blocker.core.model.ComponentType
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
import com.merxury.blocker.core.testing.repository.device.FakeComponentStatusRepository
import com.merxury.blocker.core.testing.repository.device.FakeInstalledAppRepository
import com.merxury.blocker.core.testing.repository.device.fakeOperationRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** Which components the batches of every screen change, as each screen shows them in flight. */
@OptIn(ExperimentalCoroutinesApi::class)
class ComponentBatchRunnerTest {
    private val review = ReviewComponentBlockUseCase({ emptySet() }, FakeInstalledAppRepository()) { { error("Unexpected block confirmation") } }
    private val owner = UserId(0)
    private val work = UserId(10)
    private val receiver = ComponentId("com.a", "com.a.Receiver")
    private val service = ComponentId("com.b", "com.b.Service")

    @Test
    fun givenReservation_whenReleasedBeforeOrAfterStart_thenOnlyTheFirstActionTakesEffect() = runTest {
        val repository = FakeComponentStatusRepository()
        val runner = ComponentBatchRunner(repository, backgroundScope, PackageControlActivity(), fakeOperationRecorder(), review)
        val key = BatchKey.Search(owner)
        val declaration = ComponentDeclaration(service, ComponentType.SERVICE, exported = true, enabledInManifest = true)
        val layers = setOf(ControlLayer.INTENT_FIREWALL)
        val released = checkNotNull(runner.reserve(key, ControlGoal.BLOCK, listOf(service)))
        runner.release(released)
        runner.start(released, listOf(declaration), layers)
        runCurrent()
        assertThat(repository.requests).isEmpty()

        val started = checkNotNull(runner.reserve(key, ControlGoal.BLOCK, listOf(service)))
        val request = ControlRequest(owner, listOf(declaration), ControlGoal.BLOCK, layers)
        runner.start(started) { request }
        runner.release(started)
        runner.start(started, listOf(declaration), layers)
        assertThat(runner.current(key)).isSameInstanceAs(started)
        runCurrent()
        assertThat(repository.requests).containsExactly(request)
        assertThat(runner.current(key)).isNull()
    }

    @Test
    fun givenNoAccess_whenStarted_thenEveryComponentFailsWithoutARequest() = runTest {
        val repository = FakeComponentStatusRepository()
        val runner = ComponentBatchRunner(repository, backgroundScope, PackageControlActivity(), fakeOperationRecorder(), review)
        val key = BatchKey.Search(owner)
        val declarations = listOf(receiver to ComponentType.RECEIVER, service to ComponentType.SERVICE)
            .map { (id, type) -> ComponentDeclaration(id, type, exported = true, enabledInManifest = true) }
        val run = checkNotNull(runner.reserve(key, ControlGoal.BLOCK, listOf(receiver, service)))

        runner.start(run, declarations, layers = null)

        val outcomes = run.outcomes.await()
        assertThat(outcomes.map { it.key.id }).containsExactly(receiver, service)
        assertThat(outcomes.flatMap { it.failures.values }.toSet()).containsExactly(ControlFailure.ChannelUnavailable)
        assertThat(repository.requests).isEmpty()
        assertThat(runner.current(key)).isNull()
    }

    @Test
    fun givenDuplicateSyncService_whenReviewingBatch_thenNoEmptyBatchCanBeApproved() = runTest {
        val repository = FakeComponentStatusRepository()
        var shown: BlockWarning? = null
        val review = ReviewComponentBlockUseCase({ setOf(service) }, FakeInstalledAppRepository()) {
            { warning ->
                shown = warning
                true
            }
        }
        val runner = ComponentBatchRunner(repository, backgroundScope, PackageControlActivity(), fakeOperationRecorder(), review)
        val declaration = ComponentDeclaration(service, ComponentType.SERVICE, exported = true, enabledInManifest = true)
        val run = checkNotNull(runner.reserve(BatchKey.Search(owner), ControlGoal.BLOCK, listOf(service, service)))
        runner.start(run, listOf(declaration, declaration), setOf(ControlLayer.INTENT_FIREWALL))
        runCurrent()
        val warning = checkNotNull(shown)
        assertThat(warning.total).isEqualTo(1)
        assertThat(warning.canContinue).isFalse()
        assertThat(run.outcomes.isCancelled).isTrue()
        assertThat(repository.requests).isEmpty()
    }

    @Test
    fun givenBatchesOfTwoScreens_whenRunning_thenEveryComponentOfBothIsInFlightForItsUser() = runTest {
        val runner = ComponentBatchRunner(FakeComponentStatusRepository(), backgroundScope, PackageControlActivity(), fakeOperationRecorder(), review)

        runner.inFlight.test {
            assertThat(awaitItem()).isEmpty()
            val app = runner.reserve(BatchKey.App(AppKey("com.a", owner)), ControlGoal.BLOCK, listOf(receiver))!!
            assertThat(awaitItem()).containsExactly(ComponentKey(receiver, owner))
            val search = runner.reserve(BatchKey.Search(work), ControlGoal.UNBLOCK, listOf(receiver, service))!!
            assertThat(awaitItem()).containsExactly(ComponentKey(receiver, owner), ComponentKey(receiver, work), ComponentKey(service, work))

            assertThat(runner.isInFlight(ComponentKey(service, work))).isTrue()
            assertThat(runner.isInFlight(ComponentKey(service, owner))).isFalse()
            runner.release(app)
            assertThat(awaitItem()).containsExactly(ComponentKey(receiver, work), ComponentKey(service, work))
            runner.release(search)
            assertThat(awaitItem()).isEmpty()
        }
    }

    @Test
    fun givenBatchSpansThreeChunks_whenRunning_thenPackageStaysActiveUntilAllChunksFinish() = runTest {
        val activity = PackageControlActivity()
        val chunkLimit = ComponentBatchRunner.BATCH_LIMIT
        val components = List(2 * chunkLimit + 1) { index ->
            val id = ComponentId(receiver.packageName, "${receiver.packageName}.Receiver$index")
            ComponentDeclaration(id, ComponentType.RECEIVER, exported = false, enabledInManifest = true)
        }
        val chunkSizes = mutableListOf<Int>()
        val chunksFinishedAtIdle = CompletableDeferred<Int>()
        val repository = object : ComponentStatusRepository by FakeComponentStatusRepository() {
            override fun control(request: ControlRequest, operation: OperationScope) = flow {
                if (chunkSizes.isEmpty()) {
                    // Observe an idle transition before the next chunk can mark the package active again.
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        activity.awaitIdle(receiver.packageName)
                        chunksFinishedAtIdle.complete(chunkSizes.size)
                    }
                }
                emit(ControlEvent.Finished(achieved = request.components.size, partial = 0, failed = 0))
                chunkSizes += request.components.size
            }
        }
        val runner = ComponentBatchRunner(repository, backgroundScope, activity, fakeOperationRecorder(), review)
        val run = runner.reserve(BatchKey.Search(owner), ControlGoal.BLOCK, components.map { it.id })!!
        runner.start(run, components, setOf(ControlLayer.PACKAGE_MANAGER))
        run.outcomes.await()

        assertThat(chunkSizes).containsExactly(chunkLimit, chunkLimit, 1).inOrder()
        assertThat(chunksFinishedAtIdle.isCompleted).isTrue()
        assertThat(chunksFinishedAtIdle.await()).isEqualTo(3)
    }

    @Test
    fun givenInterleavedPackagesExceedingChunkLimit_whenRunning_thenEachPackageIsSentInSingleChunk() = runTest {
        val packageCount = 30
        val componentsPerPackage = 10 // 300 total > BATCH_LIMIT (200)
        // Interleave components across packages, as general-rule matching produces.
        val components = buildList {
            for (componentIndex in 0 until componentsPerPackage) {
                for (packageIndex in 0 until packageCount) {
                    val pkg = "com.example.app$packageIndex"
                    val id = ComponentId(pkg, "$pkg.Service$componentIndex")
                    add(ComponentDeclaration(id, ComponentType.SERVICE, exported = false, enabledInManifest = true))
                }
            }
        }
        val chunkPackages = mutableListOf<Set<String>>()
        val repository = object : ComponentStatusRepository by FakeComponentStatusRepository() {
            override fun control(request: ControlRequest, operation: OperationScope) = flow {
                chunkPackages += request.components.mapTo(mutableSetOf()) { it.id.packageName }
                emit(ControlEvent.Finished(achieved = request.components.size, partial = 0, failed = 0))
            }
        }
        val runner = ComponentBatchRunner(repository, backgroundScope, PackageControlActivity(), fakeOperationRecorder(), review)
        val run = runner.reserve(BatchKey.GeneralRules(owner), ControlGoal.BLOCK, components.map { it.id })!!
        runner.start(run, components, setOf(ControlLayer.INTENT_FIREWALL))
        run.outcomes.await()

        assertThat(chunkPackages).hasSize(2)
        // No package appears in more than one chunk.
        assertThat(chunkPackages[0].intersect(chunkPackages[1])).isEmpty()
        assertThat(chunkPackages[0].size + chunkPackages[1].size).isEqualTo(packageCount)
    }

    @Test
    fun givenReservedBatch_whenPreparationCompletes_thenSendPreparedComponentsAndReturnTheirOutcomes() = runTest {
        val repository = FakeComponentStatusRepository()
        val runner = ComponentBatchRunner(repository, backgroundScope, PackageControlActivity(), fakeOperationRecorder(), review)
        val key = BatchKey.Search(owner)
        val run = runner.reserve(key, ControlGoal.BLOCK, listOf(receiver, service))!!
        val prepared = CompletableDeferred<ControlRequest>()
        runner.start(run) { prepared.await() }
        runCurrent()

        assertThat(repository.requests).isEmpty()
        assertThat(run.step.value.pending).containsExactly(receiver, service)

        val request = request()
        prepared.complete(request)
        runCurrent()

        assertThat(repository.requests).containsExactly(request)
        assertThat(run.outcomes.await().map { it.key }).containsExactly(ComponentKey(receiver, owner))
        assertThat(runner.current(key)).isNull()
    }

    @Test
    fun givenReservedBatch_whenPreparationThrows_thenOutcomesFailAndReservationIsReleased() = runTest {
        val repository = FakeComponentStatusRepository()
        val runner = ComponentBatchRunner(repository, backgroundScope, PackageControlActivity(), fakeOperationRecorder(), review)
        val key = BatchKey.Search(owner)
        val run = runner.reserve(key, ControlGoal.BLOCK, listOf(receiver))!!
        val failure = IllegalStateException("Cannot prepare batch")

        runner.start(run) { throw failure }
        runCurrent()

        assertThat(runCatching { run.outcomes.await() }.exceptionOrNull()).hasMessageThat().isEqualTo(failure.message)
        assertThat(repository.requests).isEmpty()
        assertThat(runner.current(key)).isNull()
    }

    @Test
    fun givenBatchHasNotStarted_whenItsScopeIsCancelled_thenOutcomesAreCancelledWithoutAnEmptyList() = runTest {
        val job = Job()
        val scope = CoroutineScope(job + StandardTestDispatcher(testScheduler))
        val runner = ComponentBatchRunner(FakeComponentStatusRepository(), scope, PackageControlActivity(), fakeOperationRecorder(), review)
        val key = BatchKey.Search(owner)
        val run = runner.reserve(key, ControlGoal.BLOCK, listOf(receiver))!!
        val preparing = CompletableDeferred<Unit>()
        runner.start(run) {
            preparing.complete(Unit)
            request()
        }

        job.cancel()
        runCurrent()

        assertThat(preparing.isCompleted).isFalse()
        assertThat(runCatching { run.outcomes.await() }.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        assertThat(runner.current(key)).isNull()
    }

    @Test
    fun givenBatchIsPreparing_whenItsScopeIsCancelled_thenOutcomesAreCancelledWithoutSendingARequest() = runTest {
        val job = Job()
        val scope = CoroutineScope(job + StandardTestDispatcher(testScheduler))
        val repository = FakeComponentStatusRepository()
        val runner = ComponentBatchRunner(repository, scope, PackageControlActivity(), fakeOperationRecorder(), review)
        val key = BatchKey.Search(owner)
        val run = runner.reserve(key, ControlGoal.BLOCK, listOf(receiver))!!
        val preparing = CompletableDeferred<Unit>()
        runner.start(run) {
            preparing.complete(Unit)
            awaitCancellation()
        }
        runCurrent()
        assertThat(preparing.isCompleted).isTrue()

        job.cancel()
        runCurrent()

        assertThat(runCatching { run.outcomes.await() }.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        assertThat(repository.requests).isEmpty()
        assertThat(runner.current(key)).isNull()
    }

    @Test
    fun givenBatchHasCollectedAnOutcome_whenItsScopeIsCancelled_thenOutcomesAreCancelledWithoutPartialResults() = runTest {
        val job = Job()
        val scope = CoroutineScope(job + StandardTestDispatcher(testScheduler))
        val reported = CompletableDeferred<Unit>()
        val repository = object : ComponentStatusRepository by FakeComponentStatusRepository() {
            override fun control(request: ControlRequest, operation: OperationScope) = flow {
                val outcome = ComponentOutcome(
                    ComponentKey(receiver, owner),
                    ControlState(PmSetting.DISABLED, IfwBlock.NOT_BLOCKED),
                    ControlResult.ACHIEVED,
                    emptyMap(),
                )
                emit(ControlEvent.PackageDone(receiver.packageName, listOf(outcome)))
                reported.complete(Unit)
                awaitCancellation()
            }
        }
        val runner = ComponentBatchRunner(repository, scope, PackageControlActivity(), fakeOperationRecorder(), review)
        val key = BatchKey.Search(owner)
        val run = runner.reserve(key, ControlGoal.BLOCK, listOf(receiver))!!
        runner.start(run) { request() }
        runCurrent()
        assertThat(reported.isCompleted).isTrue()

        job.cancel()
        runCurrent()

        assertThat(runCatching { run.outcomes.await() }.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        assertThat(runner.current(key)).isNull()
    }

    @Test
    fun givenExpectedPmAndWriteObserver_whenBatchIsChunked_thenEveryChunkPreservesExpectedPmAndObserver() = runTest {
        val repository = FakeComponentStatusRepository()
        val chunkLimit = ComponentBatchRunner.BATCH_LIMIT
        val components = List(chunkLimit + 5) { index ->
            ComponentDeclaration(
                ComponentId(receiver.packageName, "${receiver.packageName}.Share$index"),
                ComponentType.ACTIVITY,
                exported = true,
                enabledInManifest = true,
            )
        }
        val skippedId = components.last().id
        val seenByObserver = mutableSetOf<ComponentId>()
        val observer = object : ComponentWriteObserver {
            override suspend fun selectPmChanges(app: AppKey, components: Set<ComponentId>): Set<ComponentId> {
                seenByObserver += components
                return components - skippedId
            }

            override fun canStart() = true
            override fun onWrite(components: Collection<ComponentId>) = Unit
        }
        val runner = ComponentBatchRunner(repository, backgroundScope, PackageControlActivity(), fakeOperationRecorder(), review)
        val run = checkNotNull(runner.reserve(BatchKey.Search(owner), ControlGoal.BLOCK, components.map { it.id }))
        runner.start(run, writeObserver = observer) {
            ControlRequest(owner, components, ControlGoal.BLOCK, setOf(ControlLayer.PACKAGE_MANAGER), expectedPm = PmSetting.DEFAULT)
        }
        runCurrent()

        val outcomes = run.outcomes.await()
        assertThat(repository.requests).hasSize(2)
        assertThat(repository.requests.map { it.expectedPm }).containsExactly(PmSetting.DEFAULT, PmSetting.DEFAULT)
        assertThat(seenByObserver).containsExactlyElementsIn(components.map { it.id })
        assertThat(outcomes.single { it.key.id == skippedId }.result).isEqualTo(ControlResult.SKIPPED)
        assertThat(outcomes.count { it.result == ControlResult.ACHIEVED }).isEqualTo(components.size - 1)
    }

    private fun request() = ControlRequest(
        owner,
        listOf(ComponentDeclaration(receiver, ComponentType.RECEIVER, exported = false, enabledInManifest = true)),
        ControlGoal.BLOCK,
        setOf(ControlLayer.PACKAGE_MANAGER),
    )
}
