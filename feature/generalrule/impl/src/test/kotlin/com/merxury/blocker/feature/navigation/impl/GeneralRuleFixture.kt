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

package com.merxury.blocker.feature.navigation.impl

import androidx.lifecycle.SavedStateHandle
import com.merxury.blocker.core.data.device.ComponentStatusRepository
import com.merxury.blocker.core.data.device.PackageControlActivity
import com.merxury.blocker.core.data.history.OperationScope
import com.merxury.blocker.core.domain.SearchGeneralRuleUseCase
import com.merxury.blocker.core.domain.control.ComponentBatchRunner
import com.merxury.blocker.core.domain.control.GetControlLayersUseCase
import com.merxury.blocker.core.domain.control.ReviewComponentBlockUseCase
import com.merxury.blocker.core.domain.rule.GeneralRuleMatcher
import com.merxury.blocker.core.domain.rule.SdkIndex
import com.merxury.blocker.core.domain.search.ComponentIndex
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentStatus
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UIDS_PER_USER
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ControlEvent
import com.merxury.blocker.core.model.control.ControlRequest
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.legacyGeneralRuleId
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.system.AppEnabledSetting
import com.merxury.blocker.core.model.system.DeviceUser
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.model.system.UserKind
import com.merxury.blocker.core.testing.controller.FakePrivilegedChannel
import com.merxury.blocker.core.testing.repository.TestCatalogRepository
import com.merxury.blocker.core.testing.repository.TestGeneralRuleRepository
import com.merxury.blocker.core.testing.repository.TestUserDataRepository
import com.merxury.blocker.core.testing.repository.defaultUserData
import com.merxury.blocker.core.testing.repository.device.FakeComponentStatusRepository
import com.merxury.blocker.core.testing.repository.device.FakeInstalledAppRepository
import com.merxury.blocker.core.testing.repository.device.FakeSdkCodeRepository
import com.merxury.blocker.core.testing.repository.device.FakeSelectedUserRepository
import com.merxury.blocker.core.testing.repository.device.fakeOperationRecorder
import com.merxury.blocker.feature.generalrule.impl.GeneralRulesViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.time.Instant

internal val OWNER = UserId(0)
internal val WORK = UserId(10)

/** The package name the view model is told Blocker has. */
internal const val SELF_PACKAGE = "com.merxury.blocker.test"

internal val ownerUser = DeviceUser(OWNER, name = "Owner", kind = UserKind.OWNER, parent = null, running = true)
internal val workUser = DeviceUser(WORK, name = "Work profile", kind = UserKind.WORK_PROFILE, parent = OWNER, running = true)

internal fun installedApp(packageName: String, user: UserId = OWNER, isSystem: Boolean = false) = InstalledApp(
    key = AppKey(packageName, user),
    uid = 10_000 + user.value * UIDS_PER_USER,
    label = packageName,
    versionName = "1.0",
    versionCode = 1,
    isSystem = isSystem,
    enabled = true,
    enabledSetting = AppEnabledSetting.DEFAULT,
    apkPath = "/data/app/$packageName/base.apk",
    dataDir = "/data/user/${user.value}/$packageName",
    firstInstallTime = Instant.fromEpochMilliseconds(1_000),
    lastUpdateTime = Instant.fromEpochMilliseconds(2_000),
    minSdk = 21,
    targetSdk = 34,
)

internal fun component(
    packageName: String,
    className: String,
    pm: PmSetting = PmSetting.DEFAULT,
    ifw: IfwBlock = IfwBlock.NOT_BLOCKED,
) = ComponentStatus(
    declaration = ComponentDeclaration(ComponentId(packageName, className), ComponentType.RECEIVER, exported = false, enabledInManifest = true),
    state = ControlState(pm, ifw),
)

internal fun rule(id: Int, vararg keywords: String) = GeneralRule(id = legacyGeneralRuleId(id), legacyRuleId = id, name = "Rule $id", searchKeyword = keywords.toList())

/**
 * Runs what is due once the cache has been read again: the rule matcher reads it at most every
 * 300 ms, so a change shows only after that.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.settle() {
    advanceTimeBy(1_000)
    runCurrent()
}

/** Sends each control request on once [gate] completes, as a slow device would. */
internal class GatedControl(private val delegate: FakeComponentStatusRepository) : ComponentStatusRepository by delegate {
    var gate: CompletableDeferred<Unit> = CompletableDeferred(Unit)

    override fun control(request: ControlRequest, operation: OperationScope): Flow<ControlEvent> = flow {
        gate.await()
        emitAll(delegate.control(request, operation))
    }
}

/**
 * The fakes behind a [GeneralRulesViewModel], with root ready and the catalog installed.
 */
internal class GeneralRuleFixture(dispatcher: CoroutineDispatcher) {
    val catalog = TestCatalogRepository()
    val selectedUsers = FakeSelectedUserRepository(OWNER)
    val installedApps = FakeInstalledAppRepository()
    private val review = ReviewComponentBlockUseCase({ emptySet() }, installedApps) { { error("Unexpected block confirmation") } }
    val components = FakeComponentStatusRepository()
    val channel = FakePrivilegedChannel(ChannelState.Ready(PrivilegedIdentity.ROOT))
    val rules = TestGeneralRuleRepository().apply { sendRuleList(emptyList()) }
    val sdkCode = FakeSdkCodeRepository()
    val userData = TestUserDataRepository().apply { sendUserData(defaultUserData) }

    /** The application's scope, which batches, indexing and matching run in. */
    val applicationScope = CoroutineScope(SupervisorJob() + dispatcher)
    val control = GatedControl(components)
    val batches = ComponentBatchRunner(control, applicationScope, PackageControlActivity(), fakeOperationRecorder(), review)
    val index = ComponentIndex(components, channel, applicationScope)
    val sdkIndex = SdkIndex(installedApps, sdkCode, userData, channel, selectedUsers, SELF_PACKAGE, dispatcher, applicationScope)
    private val matcher = GeneralRuleMatcher(components, installedApps, rules, sdkCode, sdkIndex, userData, selectedUsers, SELF_PACKAGE, dispatcher, applicationScope)

    val viewModel = GeneralRulesViewModel(
        selectedUsers = selectedUsers,
        catalog = catalog,
        searchRule = SearchGeneralRuleUseCase(rules, matcher),
        ruleMatcher = matcher,
        componentIndex = index,
        sdkIndex = sdkIndex,
        batches = batches,
        layersFor = GetControlLayersUseCase(userData, channel),
        channel = channel,
        savedStateHandle = SavedStateHandle(),
        cpuDispatcher = dispatcher,
        initialRuleId = "",
    )
}
