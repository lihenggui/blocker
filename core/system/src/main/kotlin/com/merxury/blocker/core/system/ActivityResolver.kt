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

package com.merxury.blocker.core.system

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.share.ResolutionContext
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.model.system.ReadResult
import com.merxury.blocker.core.model.system.ResolvedActivityMatch
import com.merxury.blocker.core.utils.currentUserId
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/** Result of querying PackageManager for activities matching an Intent in one user. */
data class ActivityQueryResult(
    val matches: List<ResolvedActivityMatch>,
    val context: ResolutionContext,
)

/**
 * Resolves activities matching an Intent for a target [UserId], returning lightweight trimmed
 * [ResolvedActivityMatch] DTOs rather than full `ResolveInfo` / `ActivityInfo` graphs.
 */
interface ActivityResolver {
    suspend fun queryActivities(
        action: String,
        mimeType: String? = null,
        categories: Set<String> = emptySet(),
        flags: Int = PackageManager.MATCH_DEFAULT_ONLY,
        user: UserId,
    ): ReadResult<ActivityQueryResult>
}

/**
 * [ActivityResolver] over the app's own [PackageManager]; fast path for Blocker's own user
 * without privileged IPC. Returns [ReadFailure.UserNotReachable] for any other user.
 */
class LocalActivityResolver @Inject constructor(
    @ApplicationContext private val context: Context,
    @Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
) : ActivityResolver {

    private val ownUser = currentUserId()
    private val pm: PackageManager = context.packageManager

    @SuppressLint("QueryPermissionsNeeded", "WrongConstant")
    override suspend fun queryActivities(
        action: String,
        mimeType: String?,
        categories: Set<String>,
        flags: Int,
        user: UserId,
    ): ReadResult<ActivityQueryResult> = withContext(ioDispatcher) {
        if (user != ownUser) {
            return@withContext ReadResult.Failure(ReadFailure.UserNotReachable(user))
        }
        try {
            val intent = Intent(action)
            categories.forEach(intent::addCategory)
            if (mimeType != null) intent.type = mimeType
            val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, flags)
            }
            ReadResult.Success(
                ActivityQueryResult(
                    matches = raw.toResolvedActivityMatches(user),
                    context = ResolutionContext.LOCAL_PM,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            Timber.e(e, "Local queryIntentActivities failed for action=%s mime=%s", action, mimeType)
            ReadResult.Failure(ReadFailure.ChannelUnavailable)
        }
    }
}

/** Trims a list of Android [ResolveInfo] entries into deduplicated [ResolvedActivityMatch] DTOs. */
fun List<ResolveInfo>.toResolvedActivityMatches(user: UserId): List<ResolvedActivityMatch> {
    val seen = LinkedHashMap<ComponentId, ResolvedActivityMatch>()
    for (info in this) {
        val activity = info.activityInfo ?: continue
        val packageName = activity.packageName?.takeIf { it.isNotBlank() } ?: continue
        val id = ComponentId.resolve(packageName, activity.name ?: "") ?: continue
        if (id in seen) continue
        val rawTarget = activity.targetActivity?.takeIf { it.isNotBlank() }
        val target = if (rawTarget != null) {
            ComponentId.resolve(packageName, rawTarget) ?: continue
        } else {
            null
        }
        val labelRes = if (info.labelRes != 0) info.labelRes else activity.labelRes
        val iconRes = if (info.icon != 0) info.icon else activity.icon
        val nonLocalized = (info.nonLocalizedLabel ?: activity.nonLocalizedLabel)?.toString()
        seen[id] = ResolvedActivityMatch(
            id = id,
            user = user,
            aliasTarget = target,
            exported = activity.exported,
            permission = activity.permission?.takeIf { it.isNotBlank() },
            labelRes = labelRes,
            iconRes = iconRes,
            nonLocalizedLabel = nonLocalized,
            resolvePackageName = info.resolvePackageName?.takeIf { it.isNotBlank() },
        )
    }
    return seen.values.toList()
}
