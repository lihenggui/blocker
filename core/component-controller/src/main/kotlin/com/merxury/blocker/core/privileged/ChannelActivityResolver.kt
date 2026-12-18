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

package com.merxury.blocker.core.privileged

import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.privileged.CallFailure
import com.merxury.blocker.core.model.privileged.CallResult
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.share.ResolutionContext
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.model.system.ReadResult
import com.merxury.blocker.core.privileged.calls.QueryIntentActivities
import com.merxury.blocker.core.system.ActivityQueryResult
import com.merxury.blocker.core.system.ActivityResolver
import com.merxury.blocker.core.system.LocalActivityResolver
import com.merxury.blocker.core.utils.currentUserId
import javax.inject.Inject

/**
 * [ActivityResolver] that uses [LocalActivityResolver] for Blocker's own user (zero privileged IPC)
 * and routes cross-user queries through the ready [PrivilegedExecutor].
 */
internal class ChannelActivityResolver(
    private val channel: PrivilegedExecutor,
    private val local: ActivityResolver,
    private val ownUser: UserId,
) : ActivityResolver {

    @Inject
    constructor(
        channel: ActivePrivilegedChannel,
        local: LocalActivityResolver,
    ) : this(channel as PrivilegedExecutor, local as ActivityResolver, currentUserId())

    override suspend fun queryActivities(
        action: String,
        mimeType: String?,
        categories: Set<String>,
        flags: Int,
        user: UserId,
    ): ReadResult<ActivityQueryResult> {
        if (user == ownUser) {
            return local.queryActivities(action, mimeType, categories, flags, user)
        }
        if (channel.checkedState() !is ChannelState.Ready) {
            return ReadResult.Failure(ReadFailure.UserNotReachable(user))
        }
        val call = QueryIntentActivities(
            action = action,
            mimeType = mimeType,
            categories = categories.toList(),
            flags = flags,
            user = user,
        )
        return when (val result = channel.executeIfReady(call)) {
            is CallResult.Success -> ReadResult.Success(
                ActivityQueryResult(
                    matches = result.value.mapNotNull { it.toModel() },
                    context = ResolutionContext.PRIVILEGED_PM,
                ),
            )

            is CallResult.Failure -> when (result.reason) {
                is CallFailure.TargetNotFound,
                is CallFailure.NotPermitted,
                -> ReadResult.Failure(ReadFailure.UserNotReachable(user))

                else -> ReadResult.Failure(ReadFailure.ChannelUnavailable)
            }
        }
    }
}
