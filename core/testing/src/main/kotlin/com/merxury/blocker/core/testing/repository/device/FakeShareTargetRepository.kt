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

package com.merxury.blocker.core.testing.repository.device

import com.merxury.blocker.core.data.device.ShareProbeSnapshot
import com.merxury.blocker.core.data.device.ShareTargetRepository
import com.merxury.blocker.core.data.device.ShareUserDataSnapshot
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.UnavailableReason
import com.merxury.blocker.core.model.share.ShareApplyResult
import com.merxury.blocker.core.model.share.ShareChangePlan
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.model.system.ReadResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/** In-memory [ShareTargetRepository] for tests. */
@Singleton
class FakeShareTargetRepository @Inject constructor() : ShareTargetRepository {
    private val snapshots = MutableStateFlow<Map<UserId, ShareUserDataSnapshot>>(emptyMap())
    var refreshHandler: (suspend (UserId) -> ReadResult<ShareProbeSnapshot>)? = null
    var applyHandler: (suspend (UserId, ShareChangePlan) -> ShareApplyResult)? = null
    val appliedPlans = mutableListOf<Pair<UserId, ShareChangePlan>>()

    fun setSnapshot(user: UserId, snapshot: ShareUserDataSnapshot) {
        snapshots.update { it + (user to snapshot) }
    }

    override suspend fun refresh(user: UserId): ReadResult<ShareProbeSnapshot> {
        refreshHandler?.let { return it(user) }
        return snapshots.value[user]?.probeSnapshot?.let { ReadResult.Success(it) }
            ?: ReadResult.Failure(ReadFailure.ChannelUnavailable)
    }

    override fun observeSnapshot(user: UserId): Flow<ShareUserDataSnapshot> = snapshots.map { map ->
        map[user] ?: ShareUserDataSnapshot(
            user = user,
            ownUser = UserId.SYSTEM,
            selfPackageName = "com.merxury.blocker",
            deviceUsers = emptyList(),
            channelState = ChannelState.Unavailable(UnavailableReason.NOT_CHECKED),
            installedApps = emptyMap(),
            packageManifests = emptyMap(),
            componentStatuses = emptyMap(),
            pmBlockRecords = emptyMap(),
            installationStamps = emptyMap(),
            probeSnapshot = null,
        )
    }

    override suspend fun applyChanges(user: UserId, plan: ShareChangePlan): ShareApplyResult {
        appliedPlans += user to plan
        applyHandler?.let { return it(user, plan) }
        return ShareApplyResult(outcomes = emptyList(), rejected = plan.rejected)
    }
}
