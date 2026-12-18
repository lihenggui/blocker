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

package com.merxury.blocker.core.domain.share

import com.merxury.blocker.core.data.device.ShareProbeSnapshot
import com.merxury.blocker.core.data.device.ShareTargetRepository
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.share.ShareApplyResult
import com.merxury.blocker.core.model.share.ShareInventory
import com.merxury.blocker.core.model.share.ShareTarget
import com.merxury.blocker.core.model.system.ReadResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/** Observes the projected Share Cleaner inventory for a user. */
class ObserveShareTargetsUseCase @Inject constructor(
    private val repository: ShareTargetRepository,
) {
    operator fun invoke(user: UserId): Flow<ShareInventory> = repository.observeSnapshot(user)
        .map(ShareTargetProjector::project)
        .distinctUntilChanged()
}

/** Refreshes the static manifest index, fixed share probes, and candidate PM settings for a user. */
class RefreshShareTargetsUseCase @Inject constructor(
    private val repository: ShareTargetRepository,
) {
    suspend operator fun invoke(user: UserId): ReadResult<ShareProbeSnapshot> = repository.refresh(user)
}

/** Plans and executes guarded PM-only hide or exact-restore share changes for a user. */
class ApplyShareChangesUseCase @Inject constructor(
    private val repository: ShareTargetRepository,
) {
    suspend fun hide(
        user: UserId,
        targets: List<ShareTarget>,
        allowSharedImpact: Boolean = false,
        isBatch: Boolean = targets.size > 1,
    ): ShareApplyResult {
        val plan = ShareChangePlanner.planHide(
            user = user,
            targets = targets,
            allowSharedImpact = allowSharedImpact,
            isBatch = isBatch,
        )
        return repository.applyChanges(user, plan)
    }

    suspend fun restore(
        user: UserId,
        targets: List<ShareTarget>,
    ): ShareApplyResult {
        val plan = ShareChangePlanner.planRestore(
            user = user,
            targets = targets,
        )
        return repository.applyChanges(user, plan)
    }
}
