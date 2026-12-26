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

package com.merxury.blocker.core.domain.sdkhook

import com.merxury.blocker.core.data.device.SdkCodeResult
import com.merxury.blocker.core.data.sdkhook.SdkHookRepository
import com.merxury.blocker.core.domain.applist.ReadRunningPackagesUseCase
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.model.sdk.SdkHookToggleResult
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.model.system.InstalledApp
import javax.inject.Inject

/** Allows or blocks an SDK's initialization. Blocking asks for the scope if the app is not in it. */
class SetSdkInitUseCase @Inject constructor(
    private val sdkHookRepository: SdkHookRepository,
    private val readRunningPackages: ReadRunningPackagesUseCase,
) {
    /** Returns null if [requestScope] does, which means the user cancelled. */
    suspend operator fun invoke(
        app: InstalledApp,
        scan: SdkCodeResult.Scanned,
        match: SdkMatch,
        allow: Boolean,
        requestScope: suspend () -> SdkHookExtensionStatus?,
    ): SdkHookToggleResult? {
        var result = sdkHookRepository.setSdkBlocked(app, scan, match, blocked = !allow)
        // Allowing does not ask, because the scope would re-apply the app's other blocks.
        if (!allow && result == SdkHookToggleResult.BlockedByStatus(SdkHookExtensionStatus.OutOfScope)) {
            val status = requestScope() ?: return null
            if (status != SdkHookExtensionStatus.Ready) return SdkHookToggleResult.BlockedByStatus(status)
            result = sdkHookRepository.setSdkBlocked(app, scan, match, blocked = true)
        }
        return if (result == SdkHookToggleResult.Applied && isStopped(app.key)) {
            SdkHookToggleResult.AppliedToStoppedApp
        } else {
            result
        }
    }

    /** False if the running apps cannot be read, so the user is still told to restart. */
    private suspend fun isStopped(app: AppKey): Boolean = readRunningPackages(app.userId)?.contains(app.packageName) == false
}
