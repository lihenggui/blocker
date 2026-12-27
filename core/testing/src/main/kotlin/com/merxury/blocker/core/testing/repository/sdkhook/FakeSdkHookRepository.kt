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

package com.merxury.blocker.core.testing.repository.sdkhook

import com.merxury.blocker.core.data.device.SdkCodeResult
import com.merxury.blocker.core.data.sdkhook.SdkHookRepository
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.sdk.SdkHookAppState
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.model.sdk.SdkHookToggleResult
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.model.system.InstalledApp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/** In-memory [SdkHookRepository] for unit and UI tests. */
class FakeSdkHookRepository @Inject constructor() : SdkHookRepository {
    private val states = ConcurrentHashMap<AppKey, MutableStateFlow<SdkHookAppState>>()
    private val allStates = MutableStateFlow<Map<AppKey, SdkHookAppState>>(emptyMap())

    var defaultStatus: SdkHookExtensionStatus = SdkHookExtensionStatus.NotInstalled
    var toggleHandler: (suspend (InstalledApp, SdkCodeResult.Scanned, SdkMatch, Boolean) -> SdkHookToggleResult)? = null
    var refreshHandler: (suspend (InstalledApp, SdkCodeResult.Scanned?) -> SdkHookExtensionStatus)? = null

    /** Answers a scope request. If null, the request is refused. */
    var scopeHandler: (suspend (AppKey) -> SdkHookExtensionStatus)? = null
    val scopeRequests = mutableListOf<AppKey>()
    val refreshCalls = mutableListOf<AppKey>()
    val toggleCalls = mutableListOf<Triple<AppKey, String, Boolean>>()

    override fun observeAppState(app: AppKey): Flow<SdkHookAppState> = stateFor(app)

    override fun observeAllAppStates(): Flow<Map<AppKey, SdkHookAppState>> = allStates

    override suspend fun probeExtensionStatus(): SdkHookExtensionStatus = defaultStatus

    override suspend fun getBlockedSdkIds(app: AppKey): Set<String> = states[app]?.value?.blockedSdkIds.orEmpty()

    override suspend fun refreshAndReconcile(
        app: InstalledApp,
        scan: SdkCodeResult.Scanned?,
    ): SdkHookExtensionStatus {
        refreshCalls += app.key
        refreshHandler?.let { handler ->
            val status = handler(app, scan)
            updateAppState(app.key) { it.copy(status = status) }
            return status
        }
        val current = stateFor(app.key).value.status
        val next = if (current == SdkHookExtensionStatus.Unknown) defaultStatus else current
        updateAppState(app.key) { it.copy(status = next) }
        return next
    }

    override suspend fun setSdkBlocked(
        app: InstalledApp,
        scan: SdkCodeResult.Scanned,
        match: SdkMatch,
        blocked: Boolean,
    ): SdkHookToggleResult {
        toggleCalls += Triple(app.key, match.sdkId, blocked)
        toggleHandler?.let { return it(app, scan, match, blocked) }
        val status = stateFor(app.key).value.status.let {
            if (it == SdkHookExtensionStatus.Unknown) defaultStatus else it
        }
        updateAppState(app.key) { it.copy(status = status) }
        val canAllow = !blocked && status == SdkHookExtensionStatus.OutOfScope
        if (status != SdkHookExtensionStatus.Ready && !canAllow) {
            return SdkHookToggleResult.BlockedByStatus(status)
        }
        updateAppState(app.key) { current ->
            val next = if (blocked) current.blockedSdkIds + match.sdkId else current.blockedSdkIds - match.sdkId
            current.copy(blockedSdkIds = next)
        }
        return SdkHookToggleResult.Applied
    }

    override suspend fun requestScope(app: AppKey): SdkHookExtensionStatus {
        scopeRequests += app
        val status = scopeHandler?.invoke(app) ?: stateFor(app).value.status
        updateAppState(app) { it.copy(status = status) }
        return status
    }

    fun setAppState(app: AppKey, state: SdkHookAppState) {
        stateFor(app).value = state
        allStates.update { it + (app to state) }
    }

    private fun updateAppState(app: AppKey, transform: (SdkHookAppState) -> SdkHookAppState) {
        val flow = stateFor(app)
        flow.update(transform)
        allStates.update { it + (app to flow.value) }
    }

    private fun stateFor(app: AppKey): MutableStateFlow<SdkHookAppState> = states.computeIfAbsent(app) { MutableStateFlow(SdkHookAppState(status = defaultStatus)) }
}
