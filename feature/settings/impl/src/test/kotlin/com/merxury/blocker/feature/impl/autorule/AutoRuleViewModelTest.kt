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

package com.merxury.blocker.feature.impl.autorule

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.data.device.SdkManifestCatalog
import com.merxury.blocker.core.data.device.SyncAdapterRepository
import com.merxury.blocker.core.data.history.OperationHistoryRepository
import com.merxury.blocker.core.domain.autorule.AutoBlockEngine
import com.merxury.blocker.core.domain.control.GetControlLayersUseCase
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.history.Operation
import com.merxury.blocker.core.model.history.OperationEntry
import com.merxury.blocker.core.model.history.UndoResult
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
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
import com.merxury.blocker.core.testing.util.MainDispatcherRule
import com.merxury.blocker.core.testing.util.TestAutoBlockNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class AutoRuleViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val autoRuleRepository = FakeAutoRuleRepository()
    private val userDataRepository = TestUserDataRepository().apply { sendUserData(defaultUserData) }
    private val generalRuleRepository = TestGeneralRuleRepository()
    private val installedAppRepository = FakeInstalledAppRepository()
    private val sdkCodeRepository = FakeSdkCodeRepository()
    private val sdkHookRepository = FakeSdkHookRepository()
    private val selectedUsers = FakeSelectedUserRepository()
    private val channel = FakePrivilegedChannel()

    private lateinit var viewModel: AutoRuleViewModel

    @Before
    fun setup() {
        sdkCodeRepository.manifestSnapshot = SdkManifestCatalog(
            catalogRevision = "cat-1",
            exclusiveComponentOwners = mapOf(
                "component:activity:com.bytedance.sdk.openadsdk.TTAdActivity" to "com.bytedance.pangle",
                "component:service:cn.jpush.android.service.PushService" to "cn.jpush.android",
            ),
        )
        val engine = AutoBlockEngine(
            autoRules = autoRuleRepository,
            userData = userDataRepository,
            generalRules = generalRuleRepository,
            installedApps = installedAppRepository,
            componentStatuses = FakeComponentStatusRepository(),
            syncAdapters = SyncAdapterRepository { emptySet() },
            sdkCode = sdkCodeRepository,
            sdkHooks = sdkHookRepository,
            layersFor = GetControlLayersUseCase(userDataRepository, channel),
            operationRecorder = fakeOperationRecorder(),
            operationHistory = object : OperationHistoryRepository {
                override fun observeOperations(): Flow<List<Operation>> = flowOf(emptyList())
                override suspend fun getEntries(operationId: Long): List<OperationEntry> = emptyList()
                override suspend fun undoOperation(id: Long): UndoResult = UndoResult(0, 0, 0, 0)
                override suspend fun undoSince(since: Instant): UndoResult = UndoResult(0, 0, 0, 0)
            },
            channel = channel,
            selectedUsers = selectedUsers,
            notifier = TestAutoBlockNotifier(),
            appScope = CoroutineScope(SupervisorJob() + mainDispatcherRule.testDispatcher),
            ioDispatcher = mainDispatcherRule.testDispatcher,
        )
        generalRuleRepository.sendRuleList(
            listOf(
                GeneralRule(
                    id = "com.bytedance.pangle",
                    name = "Pangle",
                    company = "ByteDance",
                    category = "advertising",
                    declaredComponentCount = 10,
                    hasInitControl = true,
                    safeToBlock = true,
                ),
                GeneralRule(
                    id = "cn.jpush.android",
                    name = "JPush",
                    company = "Aurora",
                    category = "push",
                    declaredComponentCount = 6,
                    hasInitControl = true,
                    safeToBlock = false,
                    sideEffect = "Push notifications will stop working.",
                ),
                GeneralRule(
                    id = "com.appsflyer",
                    name = "AppsFlyer",
                    category = "analytics",
                    declaredComponentCount = 0,
                    hasInitControl = true,
                    safeToBlock = true,
                ),
                GeneralRule(
                    id = "com.unrated.sdk",
                    name = "Unrated SDK",
                    category = "analytics",
                    searchKeyword = listOf("com.unrated."),
                    declaredComponentCount = 2,
                    hasInitControl = false,
                    safeToBlock = null,
                ),
                GeneralRule(
                    id = "com.shared.only",
                    name = "Shared Only",
                    category = "push",
                    declaredComponentCount = 1,
                    hasInitControl = true,
                    safeToBlock = true,
                ),
            ),
        )
        viewModel = AutoRuleViewModel(
            autoRuleRepository = autoRuleRepository,
            userDataRepository = userDataRepository,
            generalRuleRepository = generalRuleRepository,
            sdkCodeRepository = sdkCodeRepository,
            sdkHookRepository = sdkHookRepository,
            autoBlockEngine = engine,
            selectedUsers = selectedUsers,
            cpuDispatcher = mainDispatcherRule.testDispatcher,
            ioDispatcher = mainDispatcherRule.testDispatcher,
        )
    }

    @Test
    fun givenExtensionNotInstalled_whenTogglingInit_thenShowsExtensionRequiredDialog() = runTest {
        val job = launch(UnconfinedTestDispatcher()) { viewModel.uiState.collect() }
        sdkHookRepository.defaultStatus = SdkHookExtensionStatus.NotInstalled
        viewModel.refreshExtensionStatus()

        val pangle = viewModel.uiState.value.rules.first { it.ruleId == "com.bytedance.pangle" }
        viewModel.onToggleCapability(pangle, AutoRuleCapability.INIT)

        assertThat(viewModel.uiState.value.dialog)
            .isEqualTo(AutoRuleDialog.ExtensionRequired(SdkHookExtensionStatus.NotInstalled))
        job.cancel()
    }

    @Test
    fun givenRiskyRule_whenToggled_thenRequiresConfirmationBeforePersisting() = runTest {
        val job = launch(UnconfinedTestDispatcher()) { viewModel.uiState.collect() }
        val jpush = viewModel.uiState.value.rules.first { it.ruleId == "cn.jpush.android" }

        viewModel.onToggleCapability(jpush, AutoRuleCapability.COMPONENTS)
        assertThat(viewModel.uiState.value.dialog).isInstanceOf(AutoRuleDialog.RiskConfirmation::class.java)
        assertThat(autoRuleRepository.getRules()).isEmpty()

        viewModel.confirmRiskyRule()
        assertThat(viewModel.uiState.value.dialog).isNull()
        assertThat(autoRuleRepository.getRules().map { it.ruleId }).containsExactly("cn.jpush.android")
        assertThat(viewModel.uiState.value.autoBlockEnabled).isTrue()
        job.cancel()
    }

    @Test
    fun givenCategorySelected_whenSelectSafeClicked_thenSelectsOnlySafeRulesInThatCategory() = runTest {
        val job = launch(UnconfinedTestDispatcher()) { viewModel.uiState.collect() }
        sdkHookRepository.defaultStatus = SdkHookExtensionStatus.Ready
        viewModel.refreshExtensionStatus()

        viewModel.selectSafeInCurrentCategory()

        val saved = autoRuleRepository.getRules().associateBy { it.ruleId }
        assertThat(saved.keys).containsExactly("com.bytedance.pangle", "com.appsflyer", "com.shared.only")
        assertThat(saved.getValue("com.bytedance.pangle").blockComponents).isTrue()
        assertThat(saved.getValue("com.bytedance.pangle").blockInit).isTrue()
        assertThat(saved.getValue("com.appsflyer").blockComponents).isFalse()
        assertThat(saved.getValue("com.appsflyer").blockInit).isTrue()
        // Shared-only SDK has no controllable components, only init control.
        assertThat(saved.getValue("com.shared.only").blockComponents).isFalse()
        assertThat(saved.getValue("com.shared.only").blockInit).isTrue()
        // Unrated (safeToBlock == null) rule is NOT selected by Select safe.
        assertThat(saved).doesNotContainKey("com.unrated.sdk")
        job.cancel()
    }

    @Test
    fun givenExportedJson_whenImported_thenRestoresRulesAndEnablesAutoBlock() = runTest {
        val job = launch(UnconfinedTestDispatcher()) { viewModel.uiState.collect() }
        val raw = """
            {
              "schemaVersion": 1,
              "rules": [
                { "ruleId": "com.bytedance.pangle", "blockComponents": true, "blockInit": false }
              ]
            }
        """.trimIndent()

        viewModel.importRulesJson(raw)

        assertThat(autoRuleRepository.getRules().map { it.ruleId }).containsExactly("com.bytedance.pangle")
        assertThat(viewModel.uiState.value.autoBlockEnabled).isTrue()
        assertThat(viewModel.uiState.value.message?.message).isEqualTo(AutoRuleMessage.ImportSuccess(1))
        job.cancel()
    }

    @Test
    fun givenUnknownCatalogRuleInImport_whenImported_thenRemainsVisibleAndRemovable() = runTest {
        val job = launch(UnconfinedTestDispatcher()) { viewModel.uiState.collect() }
        val raw = """
            {
              "schemaVersion": 1,
              "rules": [
                { "ruleId": "com.future.sdk", "blockComponents": true, "blockInit": false }
              ]
            }
        """.trimIndent()

        viewModel.importRulesJson(raw)

        val row = viewModel.uiState.value.rules.firstOrNull { it.ruleId == "com.future.sdk" }
        assertThat(row).isNotNull()
        assertThat(row?.blockComponents).isTrue()

        viewModel.onToggleCapability(row!!, AutoRuleCapability.COMPONENTS)
        assertThat(autoRuleRepository.getRules()).isEmpty()
        job.cancel()
    }

    @Test
    fun givenBaselineRefreshFailure_whenEnablingSwitch_thenPostsBaselineFailedMessage() = runTest {
        val job = launch(UnconfinedTestDispatcher()) { viewModel.uiState.collect() }
        installedAppRepository.refreshFailure = com.merxury.blocker.core.model.system.ReadFailure.ChannelUnavailable

        viewModel.setAutoBlockEnabled(true)

        assertThat(viewModel.uiState.value.autoBlockEnabled).isFalse()
        assertThat(viewModel.uiState.value.message?.message).isEqualTo(AutoRuleMessage.BaselineFailed)
        job.cancel()
    }

    @Test
    fun givenInstalledAppsCannotBeRead_whenTogglingRule_thenSelectionIsRevertedWithAMessage() = runTest {
        val job = launch(UnconfinedTestDispatcher()) { viewModel.uiState.collect() }
        installedAppRepository.refreshFailure = com.merxury.blocker.core.model.system.ReadFailure.ChannelUnavailable
        val pangle = viewModel.uiState.value.rules.first { it.ruleId == "com.bytedance.pangle" }

        viewModel.onToggleCapability(pangle, AutoRuleCapability.COMPONENTS)

        assertThat(viewModel.uiState.value.selectedCount).isEqualTo(0)
        assertThat(viewModel.uiState.value.message?.message).isEqualTo(AutoRuleMessage.BaselineFailed)
        assertThat(autoRuleRepository.getRules()).isEmpty()
        job.cancel()
    }

    @Test
    fun givenSelectedRule_whenToggledOffAndCleared_thenStoredAndShownRulesAgree() = runTest {
        val job = launch(UnconfinedTestDispatcher()) { viewModel.uiState.collect() }
        fun row(id: String) = viewModel.uiState.value.rules.first { it.ruleId == id }

        viewModel.onToggleCapability(row("com.bytedance.pangle"), AutoRuleCapability.COMPONENTS)
        viewModel.onToggleCapability(row("com.unrated.sdk"), AutoRuleCapability.COMPONENTS)
        assertThat(viewModel.uiState.value.selectedCount).isEqualTo(2)

        viewModel.onToggleCapability(row("com.bytedance.pangle"), AutoRuleCapability.COMPONENTS)
        assertThat(autoRuleRepository.getRules().map { it.ruleId }).containsExactly("com.unrated.sdk")
        assertThat(viewModel.uiState.value.selectedCount).isEqualTo(1)

        viewModel.clearCurrentCategory()
        assertThat(autoRuleRepository.getRules()).isEmpty()
        assertThat(viewModel.uiState.value.selectedCount).isEqualTo(0)
        job.cancel()
    }
}
