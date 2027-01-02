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

package com.merxury.blocker.core.domain.autorule

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.data.device.SdkCodeResult
import com.merxury.blocker.core.data.device.SdkManifestCatalog
import com.merxury.blocker.core.data.device.SyncAdapterRepository
import com.merxury.blocker.core.data.history.OperationHistoryRepository
import com.merxury.blocker.core.domain.control.GetControlLayersUseCase
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.autorule.AutoBlockRule
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ComponentStatus
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.data.ControllerType
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.history.Operation
import com.merxury.blocker.core.model.history.OperationEntry
import com.merxury.blocker.core.model.history.UndoResult
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.privileged.UnavailableReason
import com.merxury.blocker.core.model.sdk.SdkDexCoverage
import com.merxury.blocker.core.model.sdk.SdkEntryPoint
import com.merxury.blocker.core.model.sdk.SdkEvidence
import com.merxury.blocker.core.model.sdk.SdkHookAppState
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.model.sdk.SdkInitialization
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkStartup
import com.merxury.blocker.core.model.system.AppEnabledSetting
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.model.system.ReadFailure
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.coroutines.CoroutineContext
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class AutoBlockEngineTest {
    private val autoRules = FakeAutoRuleRepository()
    private val userData = TestUserDataRepository().apply { sendUserData(defaultUserData) }
    private val generalRules = TestGeneralRuleRepository()
    private val installedApps = FakeInstalledAppRepository()
    private val componentStatuses = FakeComponentStatusRepository()
    private val sdkCode = FakeSdkCodeRepository().apply {
        manifestSnapshot = SdkManifestCatalog(catalogRevision = "test-rev")
    }
    private val sdkHooks = FakeSdkHookRepository()
    private val channel = FakePrivilegedChannel()
    private val selectedUsers = FakeSelectedUserRepository()
    private val notifier = TestAutoBlockNotifier()
    private var syncAdapterSet: Set<ComponentId>? = emptySet()
    private var undoCalls = mutableListOf<Long>()
    private var undoResult = UndoResult(restored = 1, alreadyAtTarget = 0, skipped = 0, failed = 0)

    private fun createEngine(
        dispatcher: CoroutineDispatcher = UnconfinedTestDispatcher(),
        clockMillis: () -> Long = { 5_000L },
    ): AutoBlockEngine {
        val recorder = fakeOperationRecorder()
        val historyRepo = object : OperationHistoryRepository {
            override fun observeOperations(): Flow<List<Operation>> = flowOf(emptyList())
            override suspend fun getEntries(operationId: Long): List<OperationEntry> = emptyList()
            override suspend fun undoOperation(id: Long): UndoResult {
                undoCalls += id
                return undoResult
            }
            override suspend fun undoSince(since: Instant): UndoResult = UndoResult(0, 0, 0, 0)
        }
        return AutoBlockEngine(
            autoRules = autoRules,
            userData = userData,
            generalRules = generalRules,
            installedApps = installedApps,
            componentStatuses = componentStatuses,
            syncAdapters = SyncAdapterRepository { syncAdapterSet },
            sdkCode = sdkCode,
            sdkHooks = sdkHooks,
            layersFor = GetControlLayersUseCase(userData, channel),
            operationRecorder = recorder,
            operationHistory = historyRepo,
            channel = channel,
            selectedUsers = selectedUsers,
            notifier = notifier,
            appScope = CoroutineScope(SupervisorJob() + dispatcher),
            ioDispatcher = dispatcher,
            nowMillis = clockMillis,
        )
    }

    @Test
    fun givenNewAppMatchingRule_whenReconciled_thenBlocksComponentsAndNotifies() = runTest {
        userData.setAutoBlockEnabled(true)
        userData.setControllerType(ControllerType.PM)
        generalRules.sendRuleList(listOf(pangleRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = true, blockInit = false)

        val app = app("com.example.reader", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(app))
        val adActivity = component(app.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(adActivity))

        val ok = createEngine().reconcile(targetPackage = app.key.packageName)

        assertThat(ok).isTrue()
        val updated = componentStatuses.component(ComponentKey(adActivity.declaration.id, UserId.SYSTEM)).first()
        assertThat(updated?.state?.pm).isEqualTo(PmSetting.DISABLED)
        assertThat(notifier.events).hasSize(1)
        assertThat(notifier.events.single().componentsBlocked).isEqualTo(1)
        assertThat(autoRules.getPackageState(app.key)?.appliedRuleIds).containsExactly(PANGLE_ID)
    }

    @Test
    fun givenShizukuAsRoot_whenReconciled_thenBlocksThroughTheFirewall() = runTest {
        userData.setAutoBlockEnabled(true)
        userData.setControllerType(ControllerType.SHIZUKU)
        generalRules.sendRuleList(listOf(pangleRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = true, blockInit = false)
        val app = app("com.example.reader", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(app))
        val adActivity = component(app.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(adActivity))

        assertThat(createEngine().reconcile(targetPackage = app.key.packageName)).isTrue()

        assertThat(stateOf(adActivity)).isEqualTo(ControlState(PmSetting.DEFAULT, IfwBlock.BLOCKED))
    }

    @Test
    fun givenShizukuAndOnlyInitRules_whenAppliedToInstalledApps_thenNoAccessIsRequested() = runTest {
        userData.setControllerType(ControllerType.SHIZUKU)
        generalRules.sendRuleList(listOf(pangleRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = false, blockInit = true)
        installedApps.sendApps(listOf(app("com.example.reader", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)))

        createEngine().applyToInstalledApps()

        assertThat(channel.connectCount).isEqualTo(0)
    }

    @Test
    fun givenAppUpdateAddingNewSdk_whenReconciled_thenRespectsResetOldSdkAndBlocksNewSdk() = runTest {
        userData.setAutoBlockEnabled(true)
        userData.setControllerType(ControllerType.PM)
        generalRules.sendRuleList(listOf(pangleRule(), gdtRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = true, blockInit = false)
        autoRules.setRule(GDT_ID, blockComponents = true, blockInit = false)

        val engine = createEngine()
        val appV1 = app("com.example.reader", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(appV1))
        val pangleComp = component(appV1.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(pangleComp))
        engine.reconcile(targetPackage = appV1.key.packageName)

        // User manually resets Pangle back to DEFAULT, then app updates to v2 and newly adds GDT.
        val appV2 = app("com.example.reader", firstInstall = 100L, lastUpdate = 200L, versionCode = 2L)
        installedApps.sendApps(listOf(appV2))
        val resetPangle = pangleComp.copy(state = ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED))
        val gdtComp = component(appV2.key, "com.qq.e.ads.ADActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(resetPangle, gdtComp))

        engine.reconcile(targetPackage = appV2.key.packageName)

        assertThat(componentStatuses.component(ComponentKey(resetPangle.declaration.id, UserId.SYSTEM)).first()?.state?.pm).isEqualTo(PmSetting.DEFAULT)
        assertThat(componentStatuses.component(ComponentKey(gdtComp.declaration.id, UserId.SYSTEM)).first()?.state?.pm).isEqualTo(PmSetting.DISABLED)
        assertThat(autoRules.getPackageState(appV2.key)?.appliedRuleIds).containsExactly(PANGLE_ID, GDT_ID)
    }

    @Test
    fun givenExistingApps_whenBaselineSeeded_thenExistingAppsAreNotBlockedRetroactively() = runTest {
        userData.setAutoBlockEnabled(true)
        userData.setControllerType(ControllerType.PM)
        generalRules.sendRuleList(listOf(pangleRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = true, blockInit = false)

        val oldApp = app("com.example.old", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(oldApp))
        val oldAd = component(oldApp.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(oldAd))

        val engine = createEngine()
        assertThat(engine.enableWithBaseline()).isTrue()
        engine.reconcile()

        assertThat(componentStatuses.component(ComponentKey(oldAd.declaration.id, UserId.SYSTEM)).first()?.state?.pm).isEqualTo(PmSetting.DEFAULT)
        assertThat(notifier.events).isEmpty()
    }

    @Test
    fun givenUnavailableChannel_whenReconciled_thenDoesNotAdvanceBaselineAndRetriesLater() = runTest {
        userData.setAutoBlockEnabled(true)
        userData.setControllerType(ControllerType.PM)
        generalRules.sendRuleList(listOf(pangleRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = true, blockInit = false)

        val app = app("com.example.newapp", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(app))
        val adComp = component(app.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(adComp))

        channel.setState(ChannelState.Unavailable(UnavailableReason.DENIED))
        val engine = createEngine()
        assertThat(engine.reconcile()).isFalse()
        assertThat(autoRules.getPackageState(app.key)).isNull()

        channel.setState(ChannelState.Ready(PrivilegedIdentity.ROOT))
        assertThat(engine.reconcile()).isTrue()
        assertThat(componentStatuses.component(ComponentKey(adComp.declaration.id, UserId.SYSTEM)).first()?.state?.pm).isEqualTo(PmSetting.DISABLED)
    }

    @Test
    fun givenSyncAdapterAndSystemApp_whenReconciled_thenBothAreSkipped() = runTest {
        userData.setAutoBlockEnabled(true)
        userData.setControllerType(ControllerType.IFW)
        generalRules.sendRuleList(listOf(pangleRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = true, blockInit = false)

        val systemApp = app("com.android.sys", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L, isSystem = true)
        val userApp = app("com.example.user", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L, isSystem = false)
        installedApps.sendApps(listOf(systemApp, userApp))

        val sysComp = component(systemApp.key, "com.bytedance.sdk.openadsdk.SysService", ComponentType.SERVICE)
        val syncComp = component(userApp.key, "com.bytedance.sdk.openadsdk.SyncService", ComponentType.SERVICE)
        val regularComp = component(userApp.key, "com.bytedance.sdk.openadsdk.AdActivity", ComponentType.ACTIVITY)
        syncAdapterSet = setOf(syncComp.declaration.id)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(sysComp, syncComp, regularComp))

        createEngine().reconcile()

        assertThat(componentStatuses.component(ComponentKey(sysComp.declaration.id, UserId.SYSTEM)).first()?.state?.ifw).isEqualTo(IfwBlock.NOT_BLOCKED)
        assertThat(componentStatuses.component(ComponentKey(syncComp.declaration.id, UserId.SYSTEM)).first()?.state?.ifw).isEqualTo(IfwBlock.NOT_BLOCKED)
        assertThat(componentStatuses.component(ComponentKey(regularComp.declaration.id, UserId.SYSTEM)).first()?.state?.ifw).isEqualTo(IfwBlock.BLOCKED)
    }

    @Test
    fun givenInitRuleAndActiveExtension_whenReconciled_thenBlocksSdkInitAndCanUndo() = runTest {
        userData.setAutoBlockEnabled(true)
        userData.setControllerType(ControllerType.PM)
        generalRules.sendRuleList(listOf(pangleRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = false, blockInit = true)
        sdkHooks.defaultStatus = SdkHookExtensionStatus.Ready

        val app = app("com.example.initapp", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(app))
        val sdkMatch = hookableMatch(app.key, PANGLE_ID)
        sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(sdkMatch),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
            startupScanned = true,
            dexCoverage = SdkDexCoverage.COMPLETE,
            runtimeTargetIdentity = "uid:1000|base.apk:123:456",
            targetSigners = "abcd",
            firstInstallTimeMs = 100L,
        )

        val engine = createEngine()
        assertThat(engine.reconcile(targetPackage = app.key.packageName)).isTrue()
        assertThat(sdkHooks.getBlockedSdkIds(app.key)).containsExactly(PANGLE_ID)
        assertThat(notifier.events).hasSize(1)
        assertThat(notifier.events.single().blockedInitSdkIds).containsExactly(PANGLE_ID)

        val undone = engine.undoAutoBlock(operationId = 7L, app = app.key, blockedInitSdkIds = setOf(PANGLE_ID))
        assertThat(undone).isTrue()
        assertThat(undoCalls).containsExactly(7L)
        assertThat(sdkHooks.getBlockedSdkIds(app.key)).isEmpty()
    }

    @Test
    fun givenAppUpdateWithExistingBlockedInit_whenReconciled_thenRefreshesInitHookForNewApk() = runTest {
        userData.setAutoBlockEnabled(false)
        sdkHooks.defaultStatus = SdkHookExtensionStatus.Ready
        val app = app("com.example.hooked", firstInstall = 100L, lastUpdate = 200L, versionCode = 2L)
        installedApps.sendApps(listOf(app))
        sdkHooks.setAppState(app.key, SdkHookAppState(status = SdkHookExtensionStatus.Ready, blockedSdkIds = setOf(PANGLE_ID)))
        sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(hookableMatch(app.key, PANGLE_ID)),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
            startupScanned = true,
        )

        createEngine().reconcile(targetPackage = app.key.packageName)

        assertThat(sdkHooks.refreshCalls).contains(app.key)
    }

    @Test
    fun givenPmModeWithSyncAdapter_whenReconciled_thenSyncAdapterIsExcluded() = runTest {
        userData.setAutoBlockEnabled(true)
        userData.setControllerType(ControllerType.PM)
        generalRules.sendRuleList(listOf(pangleRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = true, blockInit = false)

        val userApp = app("com.example.pmuser", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(userApp))
        val syncComp = component(userApp.key, "com.bytedance.sdk.openadsdk.SyncService", ComponentType.SERVICE)
        syncAdapterSet = setOf(syncComp.declaration.id)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(syncComp))

        createEngine().reconcile()

        assertThat(componentStatuses.component(ComponentKey(syncComp.declaration.id, UserId.SYSTEM)).first()?.state?.pm)
            .isEqualTo(PmSetting.DEFAULT)
    }

    @Test
    fun givenComponentRefreshFailure_whenReconciled_thenDefersWithoutAdvancingBaseline() = runTest {
        userData.setAutoBlockEnabled(true)
        userData.setControllerType(ControllerType.PM)
        generalRules.sendRuleList(listOf(pangleRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = true, blockInit = false)

        val app = app("com.example.stale", firstInstall = 100L, lastUpdate = 200L, versionCode = 2L)
        installedApps.sendApps(listOf(app))
        val adComp = component(app.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(adComp))
        componentStatuses.refreshFailure = ReadFailure.ChannelUnavailable

        val ok = createEngine().reconcile(targetPackage = app.key.packageName)

        assertThat(ok).isFalse()
        assertThat(autoRules.getPackageState(app.key)).isNull()
    }

    @Test
    fun givenComponentBlockedButInitOutOfScope_whenReconciled_thenTracksCapabilitiesIndependently() = runTest {
        userData.setAutoBlockEnabled(true)
        userData.setControllerType(ControllerType.PM)
        generalRules.sendRuleList(listOf(pangleRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = true, blockInit = true)
        sdkHooks.defaultStatus = SdkHookExtensionStatus.OutOfScope

        val app = app("com.example.split", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(app))
        val adComp = component(app.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(adComp))
        sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(hookableMatch(app.key, PANGLE_ID)),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
            startupScanned = true,
            dexCoverage = SdkDexCoverage.COMPLETE,
            runtimeTargetIdentity = "uid:1000|base.apk:123:456",
            targetSigners = "abcd",
            firstInstallTimeMs = 100L,
        )

        createEngine().reconcile(targetPackage = app.key.packageName)

        val state = autoRules.getPackageState(app.key)
        assertThat(state?.appliedRuleIds).containsExactly(PANGLE_ID)
        assertThat(state?.appliedInitRuleIds).isEmpty()
    }

    @Test
    fun givenSkippedUndoEntries_whenUndoingAutoBlock_thenReportsFailure() = runTest {
        undoResult = UndoResult(restored = 0, alreadyAtTarget = 0, skipped = 2, failed = 0)
        val ok = createEngine().undoAutoBlock(
            operationId = 9L,
            app = AppKey("com.example.reader", UserId.SYSTEM),
            blockedInitSdkIds = emptySet(),
        )
        assertThat(ok).isFalse()
    }

    @Test
    fun givenRefreshFailure_whenEnablingWithBaseline_thenDoesNotEnableAutoBlock() = runTest {
        installedApps.refreshFailure = ReadFailure.ChannelUnavailable
        userData.setAutoBlockEnabled(false)

        val ok = createEngine().enableWithBaseline()

        assertThat(ok).isFalse()
        assertThat(userData.userData.first().autoBlockEnabled).isFalse()
    }

    @Test
    fun givenUnavailableSdkCatalog_whenReconciling_thenDefersWithoutWritingOrCheckpointing() = runTest {
        userData.setAutoBlockEnabled(true)
        generalRules.sendRuleList(listOf(pangleRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = true, blockInit = false)
        sdkCode.manifestSnapshot = SdkManifestCatalog()

        val app = app("com.example.nocat", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(app))
        val adComp = component(app.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(adComp))

        val ok = createEngine().reconcile(targetPackage = app.key.packageName)

        assertThat(ok).isFalse()
        assertThat(componentStatuses.requests).isEmpty()
        assertThat(autoRules.getPackageState(app.key)).isNull()
    }

    @Test
    fun givenFreshInstallWhereComponentsSucceedAndInitFails_whenRetriedAfterRestore_thenDoesNotReblockComponents() = runTest {
        userData.setAutoBlockEnabled(true)
        generalRules.sendRuleList(listOf(pangleRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = true, blockInit = true)
        sdkHooks.defaultStatus = SdkHookExtensionStatus.Ready
        sdkCode.result = SdkCodeResult.Unavailable()

        val app = app("com.example.partial", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(app))
        val adComp = component(app.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(adComp))

        val engine = createEngine()
        assertThat(engine.reconcile(targetPackage = app.key.packageName)).isFalse()
        assertThat(componentStatuses.requests).hasSize(1)

        // User restores the component before the retry runs; init scan now succeeds.
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(adComp))
        sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(hookableMatch(app.key, PANGLE_ID)),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
            startupScanned = true,
            dexCoverage = SdkDexCoverage.COMPLETE,
            runtimeTargetIdentity = "uid:1000|base.apk:123:456",
            targetSigners = "abcd",
            firstInstallTimeMs = 100L,
        )

        assertThat(engine.reconcile(targetPackage = app.key.packageName)).isTrue()
        // Component must NOT be blocked a second time, while SDK init completes.
        assertThat(componentStatuses.requests).hasSize(1)
        assertThat(sdkHooks.getBlockedSdkIds(app.key)).containsExactly(PANGLE_ID)
    }

    @Test
    fun givenExtensionInitiallyUnavailable_whenExtensionRecovers_thenAppliesDeferredInitWithoutReblockingComponents() = runTest {
        userData.setAutoBlockEnabled(true)
        generalRules.sendRuleList(listOf(pangleRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = true, blockInit = true)
        sdkHooks.defaultStatus = SdkHookExtensionStatus.NotActive

        val app = app("com.example.deferred", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(app))
        val adComp = component(app.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(adComp))
        sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(hookableMatch(app.key, PANGLE_ID)),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
            startupScanned = true,
            dexCoverage = SdkDexCoverage.COMPLETE,
            runtimeTargetIdentity = "uid:1000|base.apk:123:456",
            targetSigners = "abcd",
            firstInstallTimeMs = 100L,
        )

        val engine = createEngine()
        assertThat(engine.reconcile(targetPackage = app.key.packageName)).isTrue()
        assertThat(componentStatuses.requests).hasSize(1)
        assertThat(sdkHooks.getBlockedSdkIds(app.key)).isEmpty()

        // Extension becomes active later; next reconcile finishes SDK init without touching components again.
        sdkHooks.defaultStatus = SdkHookExtensionStatus.Ready
        assertThat(engine.reconcile(targetPackage = app.key.packageName)).isTrue()
        assertThat(componentStatuses.requests).hasSize(1)
        assertThat(sdkHooks.getBlockedSdkIds(app.key)).containsExactly(PANGLE_ID)
    }

    @Test
    fun givenSyncAdapterLookupFailure_whenReconciling_thenFailsClosedAndRetriesWhenRecovered() = runTest {
        userData.setAutoBlockEnabled(true)
        generalRules.sendRuleList(listOf(pangleRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = true, blockInit = false)
        syncAdapterSet = null

        val app = app("com.example.svc", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(app))
        val svc = component(app.key, "com.bytedance.sdk.openadsdk.AdService", ComponentType.SERVICE)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(svc))

        val engine = createEngine()
        assertThat(engine.reconcile(targetPackage = app.key.packageName)).isFalse()
        assertThat(componentStatuses.requests).isEmpty()

        // Lookup recovers: ordinary service is now blocked on retry.
        syncAdapterSet = emptySet()
        assertThat(engine.reconcile(targetPackage = app.key.packageName)).isTrue()
        assertThat(componentStatuses.requests).hasSize(1)
    }

    @Test
    fun givenChannelUnavailableAndInitRuleActive_whenReconciling_thenStillAppliesInitHook() = runTest {
        userData.setAutoBlockEnabled(true)
        generalRules.sendRuleList(listOf(pangleRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = true, blockInit = true)
        channel.setState(ChannelState.Unavailable(UnavailableReason.NOT_CHECKED))
        sdkHooks.defaultStatus = SdkHookExtensionStatus.Ready

        val app = app("com.example.initonly", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(app))
        sdkCode.result = SdkCodeResult.Scanned(
            matches = listOf(hookableMatch(app.key, PANGLE_ID)),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
            startupScanned = true,
            dexCoverage = SdkDexCoverage.COMPLETE,
            runtimeTargetIdentity = "uid:1000|base.apk:123:456",
            targetSigners = "abcd",
            firstInstallTimeMs = 100L,
        )

        val ok = createEngine().reconcile(targetPackage = app.key.packageName)

        assertThat(ok).isFalse() // Components remain pending until channel is ready
        assertThat(sdkHooks.getBlockedSdkIds(app.key)).containsExactly(PANGLE_ID)
    }

    @Test
    fun givenReinstalledAppWithDifferentInstallTime_whenStaleUndoArrives_thenDoesNotClearNewInstallInitHook() = runTest {
        val app = app("com.example.reinstalled", firstInstall = 9_999L, lastUpdate = 9_999L, versionCode = 2L)
        installedApps.sendApps(listOf(app))
        sdkHooks.defaultStatus = SdkHookExtensionStatus.Ready
        val scan = SdkCodeResult.Scanned(
            matches = listOf(hookableMatch(app.key, PANGLE_ID)),
            supportedCount = 1,
            sequence = 1L,
            fresh = true,
            startupScanned = true,
            dexCoverage = SdkDexCoverage.COMPLETE,
            runtimeTargetIdentity = "uid:1000|base.apk:123:456",
            targetSigners = "abcd",
            firstInstallTimeMs = 9_999L,
        )
        sdkCode.result = scan
        sdkHooks.setSdkBlocked(app, scan, scan.matches.single(), blocked = true)

        val ok = createEngine().undoAutoBlock(
            operationId = null,
            app = app.key,
            blockedInitSdkIds = setOf(PANGLE_ID),
            expectedFirstInstallTimeMs = 100L,
        )

        assertThat(ok).isFalse()
        assertThat(sdkHooks.getBlockedSdkIds(app.key)).containsExactly(PANGLE_ID)
    }

    @Test
    fun givenInitOnlyRuleAndReinstallWhilePaused_whenResuming_thenRefreshesBaselineWithoutMarkingComponentApplied() = runTest {
        generalRules.sendRuleList(listOf(pangleRule()))
        autoRules.setRule(PANGLE_ID, blockComponents = false, blockInit = true)
        val appV1 = app("com.example.paused", firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(appV1))
        val adComp = component(appV1.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(adComp))

        val engine = createEngine()
        assertThat(engine.enableWithBaseline()).isTrue()
        assertThat(autoRules.getPackageState(appV1.key)?.appliedRuleIds).isEmpty()

        // Pause, reinstall app, and resume.
        userData.setAutoBlockEnabled(false)
        val appReinstalled = app("com.example.paused", firstInstall = 500L, lastUpdate = 500L, versionCode = 2L)
        installedApps.sendApps(listOf(appReinstalled))
        assertThat(engine.enableWithBaseline()).isTrue()

        val state = autoRules.getPackageState(appReinstalled.key)
        assertThat(state?.firstInstallTime).isEqualTo(500L)
        assertThat(state?.versionCode).isEqualTo(2L)
        assertThat(state?.appliedRuleIds).isEmpty()
    }

    @Test
    fun givenActiveRule_whenAnotherRuleIsSavedAndOldAppUpdates_thenExistingSdkIsNotBlocked() = runTest {
        generalRules.sendRuleList(listOf(pangleRule(), gdtRule()))
        val oldApp = app(OLD_APP, firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(oldApp))
        val pangle = component(oldApp.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        val gdt = component(oldApp.key, "com.qq.e.ads.ADActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(pangle, gdt))
        val engine = createEngine()

        assertThat(engine.saveRules(listOf(componentRule(PANGLE_ID)))).isTrue()
        assertThat(engine.saveRules(listOf(componentRule(GDT_ID)))).isTrue()
        installedApps.sendApps(listOf(updated(oldApp)))
        assertThat(engine.reconcile(targetPackage = OLD_APP)).isTrue()

        assertThat(stateOf(pangle)).isEqualTo(pangle.state)
        assertThat(stateOf(gdt)).isEqualTo(gdt.state)
        assertThat(notifier.events).isEmpty()
    }

    @Test
    fun givenSecondRuleSaved_whenUpdateAddsItsSdk_thenOnlyTheAddedSdkIsBlocked() = runTest {
        userData.setControllerType(ControllerType.PM)
        generalRules.sendRuleList(listOf(pangleRule(), gdtRule()))
        val oldApp = app(OLD_APP, firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(oldApp))
        val pangle = component(oldApp.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(pangle))
        val engine = createEngine()
        engine.saveRules(listOf(componentRule(PANGLE_ID)))
        engine.saveRules(listOf(componentRule(GDT_ID)))

        val gdt = component(oldApp.key, "com.qq.e.ads.ADActivity", ComponentType.ACTIVITY)
        installedApps.sendApps(listOf(updated(oldApp)))
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(pangle, gdt))
        engine.reconcile(targetPackage = OLD_APP)

        assertThat(stateOf(pangle)).isEqualTo(pangle.state)
        assertThat(stateOf(gdt)?.pm).isEqualTo(PmSetting.DISABLED)
    }

    @Test
    fun givenInstalledAppStillPending_whenAnotherRuleIsSaved_thenOnlyTheEarlierRuleIsApplied() = runTest {
        userData.setControllerType(ControllerType.PM)
        generalRules.sendRuleList(listOf(pangleRule(), gdtRule()))
        val engine = createEngine()
        engine.saveRules(listOf(componentRule(PANGLE_ID)))

        // The app is installed while privileged access is missing, so it waits to be evaluated.
        val newApp = app("com.example.waiting", firstInstall = 300L, lastUpdate = 300L, versionCode = 1L)
        installedApps.sendApps(listOf(newApp))
        val pangle = component(newApp.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        val gdt = component(newApp.key, "com.qq.e.ads.ADActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(pangle, gdt))
        channel.setState(ChannelState.Unavailable(UnavailableReason.DENIED))
        assertThat(engine.reconcile()).isFalse()
        engine.saveRules(listOf(componentRule(GDT_ID)))
        channel.setState(ChannelState.Ready(PrivilegedIdentity.ROOT))
        assertThat(engine.reconcile()).isTrue()

        assertThat(stateOf(pangle)?.pm).isEqualTo(PmSetting.DISABLED)
        assertThat(stateOf(gdt)).isEqualTo(gdt.state)
    }

    @Test
    fun givenInstalledAppsCannotBeRead_whenSavingFirstRule_thenNothingIsSaved() = runTest {
        generalRules.sendRuleList(listOf(pangleRule()))
        installedApps.refreshFailure = ReadFailure.ChannelUnavailable

        assertThat(createEngine().saveRules(listOf(componentRule(PANGLE_ID)))).isFalse()

        assertThat(autoRules.getRules()).isEmpty()
        assertThat(userData.userData.first().autoBlockEnabled).isFalse()
    }

    @Test
    fun givenComponentsCannotBeRead_whenOldAppUpdates_thenItIsAssumedToContainTheSdk() = runTest {
        generalRules.sendRuleList(listOf(pangleRule()))
        val oldApp = app(OLD_APP, firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(oldApp))
        componentStatuses.refreshFailure = ReadFailure.ChannelUnavailable
        val engine = createEngine()
        assertThat(engine.saveRules(listOf(componentRule(PANGLE_ID)))).isTrue()

        componentStatuses.refreshFailure = null
        installedApps.sendApps(listOf(updated(oldApp)))
        val pangle = component(oldApp.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(pangle))
        engine.reconcile(targetPackage = OLD_APP)

        assertThat(stateOf(pangle)).isEqualTo(pangle.state)
    }

    @Test
    fun givenImportedRules_whenOldAppUpdates_thenExistingSdkIsNotBlocked() = runTest {
        generalRules.sendRuleList(listOf(pangleRule(), gdtRule()))
        val oldApp = app(OLD_APP, firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(oldApp))
        val gdt = component(oldApp.key, "com.qq.e.ads.ADActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(gdt))
        val engine = createEngine()
        engine.saveRules(listOf(componentRule(PANGLE_ID)))

        assertThat(engine.replaceRules(listOf(componentRule(GDT_ID)))).isTrue()
        installedApps.sendApps(listOf(updated(oldApp)))
        assertThat(engine.reconcile(targetPackage = OLD_APP)).isTrue()

        assertThat(autoRules.getRules().map { it.ruleId }).containsExactly(GDT_ID)
        assertThat(stateOf(gdt)).isEqualTo(gdt.state)
    }

    @Test
    fun givenCatalogRecognizesExistingSdk_whenOldAppUpdates_thenItIsNotBlocked() = runTest {
        generalRules.sendRuleList(listOf(pangleRule().copy(searchKeyword = listOf("com.unrelated"))))
        val oldApp = app(OLD_APP, firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(oldApp))
        val pangle = component(oldApp.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(pangle))
        val engine = createEngine()
        engine.saveRules(listOf(componentRule(PANGLE_ID)))
        assertThat(autoRules.getPackageState(oldApp.key)?.appliedRuleIds).isEmpty()

        generalRules.sendRuleList(listOf(pangleRule()))
        assertThat(engine.recordCatalogChange()).isTrue()
        installedApps.sendApps(listOf(updated(oldApp)))
        assertThat(engine.reconcile(targetPackage = OLD_APP)).isTrue()

        assertThat(stateOf(pangle)).isEqualTo(pangle.state)
    }

    @Test
    fun givenAppWaitingForEvaluation_whenCatalogChanges_thenItsRulesAreStillApplied() = runTest {
        userData.setControllerType(ControllerType.PM)
        generalRules.sendRuleList(listOf(pangleRule()))
        val engine = createEngine()
        val oldApp = app(OLD_APP, firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(oldApp))
        engine.saveRules(listOf(componentRule(PANGLE_ID)))

        val pangle = component(oldApp.key, "com.bytedance.sdk.openadsdk.TTAdActivity", ComponentType.ACTIVITY)
        installedApps.sendApps(listOf(updated(oldApp)))
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(pangle))
        generalRules.sendRuleList(listOf(pangleRule().copy(searchKeyword = listOf("com.bytedance.sdk"))))
        assertThat(engine.recordCatalogChange()).isTrue()
        assertThat(engine.reconcile(targetPackage = OLD_APP)).isTrue()

        assertThat(stateOf(pangle)?.pm).isEqualTo(PmSetting.DISABLED)
    }

    @Test
    fun givenInitRuleSavedBeforeScan_whenOldAppUpdates_thenInitIsNotBlocked() = runTest {
        generalRules.sendRuleList(listOf(pangleRule()))
        sdkHooks.defaultStatus = SdkHookExtensionStatus.Ready
        val oldApp = app(OLD_APP, firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(oldApp))
        sdkCode.result = scanOf(hookableMatch(oldApp.key, PANGLE_ID))
        val engine = createEngine()

        assertThat(engine.saveRules(listOf(initRule(PANGLE_ID)))).isTrue()
        installedApps.sendApps(listOf(updated(oldApp)))
        engine.reconcile(targetPackage = OLD_APP)

        assertThat(sdkHooks.getBlockedSdkIds(oldApp.key)).isEmpty()
        assertThat(notifier.events).isEmpty()
    }

    @Test
    fun givenScanFoundNoInit_whenUpdateAddsTheSdk_thenInitIsBlocked() = runTest {
        generalRules.sendRuleList(listOf(pangleRule()))
        sdkHooks.defaultStatus = SdkHookExtensionStatus.Ready
        val oldApp = app(OLD_APP, firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(oldApp))
        sdkCode.result = scanOf()
        val engine = createEngine()
        engine.saveRules(listOf(initRule(PANGLE_ID)))
        engine.resolveInitBaseline()

        installedApps.sendApps(listOf(updated(oldApp)))
        sdkCode.result = scanOf(hookableMatch(oldApp.key, PANGLE_ID))
        engine.reconcile(targetPackage = OLD_APP)

        assertThat(sdkHooks.getBlockedSdkIds(oldApp.key)).containsExactly(PANGLE_ID)
    }

    @Test
    fun givenIncompleteScan_whenResolvingInitBaseline_thenSdkIsStillAssumedPresent() = runTest {
        generalRules.sendRuleList(listOf(pangleRule()))
        val oldApp = app(OLD_APP, firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(oldApp))
        val engine = createEngine()
        engine.saveRules(listOf(initRule(PANGLE_ID)))

        sdkCode.result = scanOf().copy(dexCoverage = SdkDexCoverage.PARTIAL)
        engine.resolveInitBaseline()
        assertThat(autoRules.getPackageState(oldApp.key)?.appliedInitRuleIds).containsExactly(PANGLE_ID)

        sdkCode.result = SdkCodeResult.Unavailable()
        engine.resolveInitBaseline()
        assertThat(autoRules.getPackageState(oldApp.key)?.appliedInitRuleIds).containsExactly(PANGLE_ID)
    }

    @Test
    fun givenAppCacheIsStale_whenSavingAnotherRule_thenTheInstalledVersionIsRecorded() = runTest {
        generalRules.sendRuleList(listOf(pangleRule(), gdtRule()))
        val engine = createEngine()
        val updatedApp = app(OLD_APP, firstInstall = 100L, lastUpdate = 200L, versionCode = 2L)
        installedApps.sendApps(listOf(updatedApp.copy(versionCode = 1L, lastUpdateTime = Instant.fromEpochMilliseconds(100L))))
        val unrelated = component(updatedApp.key, "com.example.old.MainActivity", ComponentType.ACTIVITY)
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(unrelated))
        engine.saveRules(listOf(componentRule(PANGLE_ID)))

        // The caches still describe version 1 when the rule for an SDK in version 2 is saved.
        val newApp = app("com.example.unseen", firstInstall = 200L, lastUpdate = 200L, versionCode = 1L)
        installedApps.appsOnRefresh = listOf(updatedApp, newApp)
        val gdt = component(updatedApp.key, "com.qq.e.ads.ADActivity", ComponentType.ACTIVITY)
        val unseenGdt = component(newApp.key, "com.qq.e.ads.ADActivity", ComponentType.ACTIVITY)
        componentStatuses.onRefresh = { componentStatuses.sendComponents(UserId.SYSTEM, listOf(unrelated, gdt, unseenGdt)) }
        assertThat(engine.saveRules(listOf(componentRule(GDT_ID)))).isTrue()
        assertThat(engine.reconcile()).isTrue()

        assertThat(stateOf(gdt)).isEqualTo(gdt.state)
        assertThat(stateOf(unseenGdt)).isEqualTo(unseenGdt.state)
    }

    @Test
    fun givenCatalogChangesDuringScan_whenScanFindsNoSdk_thenItsResultIsDropped() = runTest {
        generalRules.sendRuleList(listOf(pangleRule()))
        val oldApp = app(OLD_APP, firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(oldApp))
        val engine = createEngine()
        engine.saveRules(listOf(initRule(PANGLE_ID)))
        sdkCode.handler = {
            sdkCode.manifestSnapshot = SdkManifestCatalog(catalogRevision = "new-rev")
            engine.recordCatalogChange()
            scanOf()
        }

        engine.resolveInitBaseline()

        assertThat(autoRules.getPackageState(oldApp.key)?.appliedInitRuleIds).containsExactly(PANGLE_ID)
    }

    @Test
    fun givenComponentRuleSavedDuringScan_whenScanFindsNoSdk_thenBothResultsAreKept() = runTest {
        generalRules.sendRuleList(listOf(pangleRule(), gdtRule()))
        val oldApp = app(OLD_APP, firstInstall = 100L, lastUpdate = 100L, versionCode = 1L)
        installedApps.sendApps(listOf(oldApp))
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(component(oldApp.key, "com.qq.e.ads.ADActivity", ComponentType.ACTIVITY)))
        val engine = createEngine()
        engine.saveRules(listOf(initRule(PANGLE_ID)))
        sdkCode.handler = {
            engine.saveRules(listOf(componentRule(GDT_ID)))
            scanOf()
        }

        engine.resolveInitBaseline()

        val state = autoRules.getPackageState(oldApp.key)
        assertThat(state?.appliedInitRuleIds).isEmpty()
        assertThat(state?.appliedRuleIds).containsExactly(GDT_ID)
    }

    @Test
    fun givenRuleTurnedOnThenOff_whenBackgroundWorkIsReordered_thenItStaysOff() = runTest {
        generalRules.sendRuleList(listOf(pangleRule()))
        val background = LastInFirstOutDispatcher()
        val engine = createEngine(dispatcher = background)

        val on = launch(UnconfinedTestDispatcher(testScheduler)) { engine.saveRules(listOf(componentRule(PANGLE_ID))) }
        val off = launch(UnconfinedTestDispatcher(testScheduler)) {
            engine.saveRules(listOf(AutoBlockRule(PANGLE_ID, blockComponents = false, blockInit = false)))
        }
        background.runAll()

        assertThat(on.isCompleted && off.isCompleted).isTrue()
        assertThat(autoRules.getRules()).isEmpty()
    }

    @Test
    fun givenInitAppliedButComponentsFailed_whenRetriedWithoutExtension_thenEvaluationCompletes() = runTest {
        generalRules.sendRuleList(listOf(pangleRule()))
        val engine = createEngine()
        engine.saveRules(listOf(AutoBlockRule(PANGLE_ID, blockComponents = true, blockInit = true)))
        val newApp = app("com.example.partial", firstInstall = 300L, lastUpdate = 300L, versionCode = 1L)
        installedApps.sendApps(listOf(newApp))
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(component(newApp.key, "com.bytedance.sdk.openadsdk.AdService", ComponentType.SERVICE)))
        sdkHooks.defaultStatus = SdkHookExtensionStatus.Ready
        sdkCode.result = scanOf(hookableMatch(newApp.key, PANGLE_ID))
        syncAdapterSet = null
        assertThat(engine.reconcile()).isFalse()
        assertThat(sdkHooks.getBlockedSdkIds(newApp.key)).containsExactly(PANGLE_ID)

        syncAdapterSet = emptySet()
        sdkHooks.defaultStatus = SdkHookExtensionStatus.NotActive
        assertThat(engine.reconcile()).isTrue()

        assertThat(autoRules.getPackageState(newApp.key)?.versionCode).isEqualTo(1L)
    }

    @Test
    fun givenReinstalledAppWithOldHook_whenAnotherRuleIsSavedBeforeEvaluation_thenTheHookIsStillReconciled() = runTest {
        generalRules.sendRuleList(listOf(pangleRule(), gdtRule()))
        sdkHooks.defaultStatus = SdkHookExtensionStatus.Ready
        val engine = createEngine()
        engine.saveRules(listOf(initRule(PANGLE_ID)))
        val reinstalled = app("com.example.reinstalled", firstInstall = 500L, lastUpdate = 500L, versionCode = 1L)
        val scan = scanOf(hookableMatch(reinstalled.key, PANGLE_ID))
        sdkHooks.setSdkBlocked(reinstalled, scan, scan.matches.single(), blocked = true)
        sdkCode.result = scan
        installedApps.sendApps(listOf(reinstalled))
        componentStatuses.sendComponents(UserId.SYSTEM, listOf(component(reinstalled.key, "com.qq.e.ads.ADActivity", ComponentType.ACTIVITY)))
        engine.saveRules(listOf(componentRule(GDT_ID)))

        assertThat(engine.reconcile()).isTrue()

        assertThat(sdkHooks.refreshCalls).containsExactly(reinstalled.key)
        assertThat(autoRules.getPackageState(reinstalled.key)?.versionCode).isEqualTo(1L)
    }

    /** Runs the most recently queued work first. */
    private class LastInFirstOutDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun runAll() {
            while (queue.isNotEmpty()) queue.removeLast().run()
        }
    }

    private fun componentRule(id: String) = AutoBlockRule(id, blockComponents = true, blockInit = false)

    private fun initRule(id: String) = AutoBlockRule(id, blockComponents = false, blockInit = true)

    private fun updated(app: InstalledApp) = app.copy(
        versionCode = app.versionCode + 1,
        lastUpdateTime = Instant.fromEpochMilliseconds(app.lastUpdateTime.toEpochMilliseconds() + 100L),
    )

    private suspend fun stateOf(component: ComponentStatus) = componentStatuses.component(ComponentKey(component.declaration.id, UserId.SYSTEM)).first()?.state

    private fun scanOf(vararg matches: SdkMatch) = SdkCodeResult.Scanned(
        matches = matches.toList(),
        supportedCount = 1,
        sequence = 1L,
        fresh = true,
    )

    private fun pangleRule() = GeneralRule(
        id = PANGLE_ID,
        name = "Pangle",
        searchKeyword = listOf("com.bytedance.sdk.openadsdk"),
        declaredComponentCount = 1,
        hasInitControl = true,
    )

    private fun gdtRule() = GeneralRule(
        id = GDT_ID,
        name = "Tencent Ads",
        searchKeyword = listOf("com.qq.e.ads"),
        declaredComponentCount = 1,
        hasInitControl = false,
    )

    private fun app(
        packageName: String,
        firstInstall: Long,
        lastUpdate: Long,
        versionCode: Long,
        isSystem: Boolean = false,
    ) = InstalledApp(
        key = AppKey(packageName, UserId.SYSTEM),
        uid = 10001,
        label = packageName,
        versionName = "1.0",
        versionCode = versionCode,
        isSystem = isSystem,
        enabled = true,
        enabledSetting = AppEnabledSetting.ENABLED,
        apkPath = "/data/app/$packageName/base.apk",
        dataDir = "/data/data/$packageName",
        firstInstallTime = Instant.fromEpochMilliseconds(firstInstall),
        lastUpdateTime = Instant.fromEpochMilliseconds(lastUpdate),
        minSdk = 26,
        targetSdk = 35,
    )

    private fun component(app: AppKey, className: String, type: ComponentType) = ComponentStatus(
        declaration = ComponentDeclaration(
            id = ComponentId(app.packageName, className),
            type = type,
            exported = false,
            enabledInManifest = true,
        ),
        state = ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED),
    )

    private fun hookableMatch(app: AppKey, sdkId: String) = SdkMatch(
        app = app,
        rule = SdkRule(
            id = sdkId,
            name = "Pangle",
            category = "advertising",
            match = emptyList(),
        ),
        evidence = SdkEvidence.CODE,
        dexCoverage = SdkDexCoverage.COMPLETE,
        metadataReadable = true,
        startupMetadataReadable = true,
        callers = emptyList(),
        callersTruncated = false,
        apkSetRevision = "rev-1",
        recognitionRevision = "cat-1",
        initialization = listOf(
            SdkInitialization(
                route = SdkStartup.EXPLICIT,
                entryPoint = SdkEntryPoint.StaticMethod("Lcom/bytedance/sdk/openadsdk/TTAdSdk;->init(Landroid/content/Context;)V"),
                concrete = true,
            ),
        ),
    )

    private companion object {
        const val OLD_APP = "com.example.old"
        const val PANGLE_ID = "com.bytedance.pangle"
        const val GDT_ID = "com.qq.e.ads"
    }
}
