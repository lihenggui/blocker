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

package com.merxury.blocker.sync.workers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.data.device.SdkCodeResult
import com.merxury.blocker.core.data.device.SdkManifestCatalog
import com.merxury.blocker.core.data.device.SyncAdapterRepository
import com.merxury.blocker.core.data.history.OperationHistoryRepository
import com.merxury.blocker.core.domain.autorule.AutoBlockEngine
import com.merxury.blocker.core.domain.control.GetControlLayersUseCase
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.autorule.AutoBlockRule
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentStatus
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.history.Operation
import com.merxury.blocker.core.model.history.OperationEntry
import com.merxury.blocker.core.model.history.UndoResult
import com.merxury.blocker.core.model.system.AppEnabledSetting
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.testing.controller.FakePrivilegedChannel
import com.merxury.blocker.core.testing.repository.TestGeneralRuleRepository
import com.merxury.blocker.core.testing.repository.TestUserDataRepository
import com.merxury.blocker.core.testing.repository.autorule.FakeAutoRuleRepository
import com.merxury.blocker.core.testing.repository.defaultUserData
import com.merxury.blocker.core.testing.repository.device.FakeComponentStatusRepository
import com.merxury.blocker.core.testing.repository.device.FakeInstalledAppRepository
import com.merxury.blocker.core.testing.repository.device.FakeSdkCodeRepository
import com.merxury.blocker.core.testing.repository.device.FakeSelectedUserRepository
import com.merxury.blocker.core.testing.repository.device.fakeOperationRecorder
import com.merxury.blocker.core.testing.repository.sdkhook.FakeSdkHookRepository
import com.merxury.blocker.core.testing.util.TestAutoBlockNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class AutoBlockBaselineWorkerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val app = AppKey("com.example.old", UserId.SYSTEM)
    private val autoRules = FakeAutoRuleRepository()
    private val userData = TestUserDataRepository().apply { sendUserData(defaultUserData) }
    private val generalRules = TestGeneralRuleRepository()
    private val installedApps = FakeInstalledAppRepository()
    private val components = FakeComponentStatusRepository()
    private val sdkCode = FakeSdkCodeRepository().apply { manifestSnapshot = SdkManifestCatalog(catalogRevision = "rev-1") }
    private val channel = FakePrivilegedChannel()
    private val engine = createEngine()

    @Test
    fun givenCatalogRecognizesAnExistingSdk_whenCatalogWorkRuns_thenItIsRecorded() = runTest {
        generalRules.sendRuleList(listOf(rule(keyword = "com.unrelated")))
        installedApps.sendApps(listOf(installedApp()))
        components.sendComponents(UserId.SYSTEM, listOf(component("com.sdk.AdActivity")))
        engine.saveRules(listOf(AutoBlockRule(SDK, blockComponents = true, blockInit = false)))
        assertThat(autoRules.getPackageState(app)?.appliedRuleIds).isEmpty()

        generalRules.sendRuleList(listOf(rule(keyword = "com.sdk")))
        assertThat(worker(catalogChanged = true).doWork()).isEqualTo(Result.success())

        assertThat(autoRules.getPackageState(app)?.appliedRuleIds).containsExactly(SDK)
    }

    @Test
    fun givenCatalogCannotBeRead_whenCatalogWorkRuns_thenItRetries() = runTest {
        generalRules.sendRuleList(listOf(rule(keyword = "com.sdk")))
        installedApps.sendApps(listOf(installedApp()))
        engine.saveRules(listOf(AutoBlockRule(SDK, blockComponents = true, blockInit = false)))

        generalRules.sendRuleList(emptyList())

        assertThat(worker(catalogChanged = true).doWork()).isEqualTo(Result.retry())
    }

    @Test
    fun givenAppWithoutTheSdk_whenScanWorkRuns_thenTheAssumptionIsCleared() = runTest {
        generalRules.sendRuleList(listOf(rule(keyword = "com.sdk")))
        installedApps.sendApps(listOf(installedApp()))
        engine.saveRules(listOf(AutoBlockRule(SDK, blockComponents = false, blockInit = true)))
        assertThat(autoRules.getPackageState(app)?.appliedInitRuleIds).containsExactly(SDK)

        sdkCode.result = SdkCodeResult.Scanned(matches = emptyList(), supportedCount = 1, sequence = 1L, fresh = true)
        assertThat(worker(catalogChanged = false).doWork()).isEqualTo(Result.success())

        assertThat(autoRules.getPackageState(app)?.appliedInitRuleIds).isEmpty()
    }

    private fun worker(catalogChanged: Boolean) = TestListenableWorkerBuilder<AutoBlockBaselineWorker>(context)
        .setInputData(workDataOf(AutoBlockBaselineWorker.KEY_CATALOG_CHANGED to catalogChanged))
        .setWorkerFactory(
            object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) = AutoBlockBaselineWorker(appContext, workerParameters, engine)
            },
        )
        .build()

    private fun rule(keyword: String) = GeneralRule(id = SDK, name = "SDK", searchKeyword = listOf(keyword), hasInitControl = true)

    private fun installedApp() = InstalledApp(
        key = app,
        uid = 10001,
        label = "Old",
        versionName = "1.0",
        versionCode = 1L,
        isSystem = false,
        enabled = true,
        enabledSetting = AppEnabledSetting.ENABLED,
        apkPath = "/data/app/old/base.apk",
        dataDir = "/data/data/old",
        firstInstallTime = Instant.fromEpochMilliseconds(100L),
        lastUpdateTime = Instant.fromEpochMilliseconds(100L),
        minSdk = 26,
        targetSdk = 35,
    )

    private fun component(className: String) = ComponentStatus(
        declaration = ComponentDeclaration(ComponentId(app.packageName, className), ComponentType.ACTIVITY, exported = false, enabledInManifest = true),
        state = ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED),
    )

    private fun createEngine(): AutoBlockEngine {
        val dispatcher = UnconfinedTestDispatcher()
        return AutoBlockEngine(
            autoRules = autoRules,
            userData = userData,
            generalRules = generalRules,
            installedApps = installedApps,
            componentStatuses = components,
            syncAdapters = SyncAdapterRepository { emptySet() },
            sdkCode = sdkCode,
            sdkHooks = FakeSdkHookRepository(),
            layersFor = GetControlLayersUseCase(userData, channel),
            operationRecorder = fakeOperationRecorder(),
            operationHistory = object : OperationHistoryRepository {
                override fun observeOperations(): Flow<List<Operation>> = flowOf(emptyList())
                override suspend fun getEntries(operationId: Long): List<OperationEntry> = emptyList()
                override suspend fun undoOperation(id: Long): UndoResult = UndoResult(0, 0, 0, 0)
                override suspend fun undoSince(since: Instant): UndoResult = UndoResult(0, 0, 0, 0)
            },
            channel = channel,
            selectedUsers = FakeSelectedUserRepository(),
            notifier = TestAutoBlockNotifier(),
            appScope = CoroutineScope(SupervisorJob() + dispatcher),
            ioDispatcher = dispatcher,
        )
    }

    private companion object {
        const val SDK = "com.example.sdk"
    }
}
