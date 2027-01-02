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

package com.merxury.blocker

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.merxury.blocker.core.data.device.PackageControlActivity
import com.merxury.blocker.core.domain.control.BatchKey
import com.merxury.blocker.core.domain.control.ComponentBatchRunner
import com.merxury.blocker.core.domain.control.ControlComponentUseCase
import com.merxury.blocker.core.domain.control.GetControlLayersUseCase
import com.merxury.blocker.core.domain.control.ReviewComponentBlockUseCase
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ComponentStatus
import com.merxury.blocker.core.model.component.ControlLayer
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.history.OperationSource
import com.merxury.blocker.core.testing.controller.FakePrivilegedChannel
import com.merxury.blocker.core.testing.repository.TestUserDataRepository
import com.merxury.blocker.core.testing.repository.defaultUserData
import com.merxury.blocker.core.testing.repository.device.FakeComponentStatusRepository
import com.merxury.blocker.core.testing.repository.device.FakeInstalledAppRepository
import com.merxury.blocker.core.testing.repository.device.fakeOperationRecorder
import kotlinx.coroutines.CoroutineScope

/** Real app hosts and control paths, with no writes to the device. */
internal class BlockConfirmationFixture(scope: CoroutineScope) {
    private val confirmations = BlockConfirmationQueue()
    private val users = TestUserDataRepository().apply { sendUserData(defaultUserData) }
    private val factory = viewModelFactory {
        initializer { MainActivityViewModel(users, confirmations) }
    }

    fun viewModel(store: ViewModelStore): MainActivityViewModel = ViewModelProvider.create(store, factory)[MainActivityViewModel::class]

    val sync = ComponentDeclaration(ComponentId("test.app", "test.app.Backup"), ComponentType.SERVICE, exported = true, enabledInManifest = true)
    val other = sync.copy(id = ComponentId("test.app", "test.app.Other"))
    val layers = setOf(ControlLayer.INTENT_FIREWALL)
    val components = FakeComponentStatusRepository().apply {
        val state = ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED)
        sendComponents(UserId.SYSTEM, listOf(ComponentStatus(sync, state), ComponentStatus(other, state)))
    }
    private val review = ReviewComponentBlockUseCase({ setOf(sync.id) }, FakeInstalledAppRepository(), confirmations)
    private val single = ControlComponentUseCase(components, GetControlLayersUseCase(users, FakePrivilegedChannel()), fakeOperationRecorder(), review)
    val runner = ComponentBatchRunner(components, scope, PackageControlActivity(), fakeOperationRecorder(), review)

    suspend fun blockOne() = single(ComponentKey(sync.id, UserId.SYSTEM), ControlGoal.BLOCK, OperationSource.APP_DETAIL, sync.id.packageName)

    fun reserve(key: BatchKey) = checkNotNull(runner.reserve(key, ControlGoal.BLOCK, listOf(sync.id, other.id)))
}
