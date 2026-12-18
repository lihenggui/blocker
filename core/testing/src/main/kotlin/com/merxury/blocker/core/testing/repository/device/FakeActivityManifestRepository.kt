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

import com.merxury.blocker.core.data.device.ActivityManifestRepository
import com.merxury.blocker.core.data.device.UserManifestIndexSummary
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.manifest.ActivityIntentSummary
import com.merxury.blocker.core.model.manifest.ActivityManifestScan
import com.merxury.blocker.core.model.manifest.PackageActivityManifest
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.model.system.ReadResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/** In-memory [ActivityManifestRepository] for tests. */
@Singleton
class FakeActivityManifestRepository @Inject constructor() : ActivityManifestRepository {
    private val manifestsByApp = MutableStateFlow<Map<AppKey, PackageActivityManifest>>(emptyMap())
    var ensureIndexedHandler: (suspend (AppKey, Boolean) -> ReadResult<PackageActivityManifest>)? = null
    var ensureUserIndexedHandler: (suspend (UserId, Boolean) -> ReadResult<UserManifestIndexSummary>)? = null

    fun setPackageManifest(manifest: PackageActivityManifest, users: Set<UserId> = setOf(UserId(0))) {
        manifestsByApp.update { current ->
            val updated = current.toMutableMap()
            users.forEach { user ->
                updated[AppKey(manifest.scan.packageName, user)] = manifest
            }
            updated
        }
    }

    override suspend fun ensureIndexed(app: AppKey, force: Boolean): ReadResult<PackageActivityManifest> {
        ensureIndexedHandler?.let { return it(app, force) }
        val manifest = manifestsByApp.value[app]
            ?: return ReadResult.Failure(ReadFailure.PackageNotFound(app))
        return ReadResult.Success(manifest)
    }

    override suspend fun ensureUserIndexed(
        user: UserId,
        force: Boolean,
    ): ReadResult<UserManifestIndexSummary> {
        ensureUserIndexedHandler?.let { return it(user, force) }
        val count = manifestsByApp.value.keys.count { it.userId == user }
        return ReadResult.Success(UserManifestIndexSummary(0, count, 0, 0, 0))
    }

    override fun observeActivitiesByActionMask(
        user: UserId,
        actionMask: Long,
    ): Flow<List<ActivityIntentSummary>> = manifestsByApp.map { map ->
        map.entries
            .filter { it.key.userId == user }
            .flatMap { it.value.activities }
            .filter { (it.actionMask and actionMask) != 0L }
            .sortedWith(compareBy({ it.id.packageName }, { it.id.className }))
    }

    override fun observePackageManifestsForActionMask(
        user: UserId,
        actionMask: Long,
    ): Flow<Map<String, PackageActivityManifest>> = manifestsByApp.map { map ->
        map.entries
            .filter { it.key.userId == user }
            .filter { entry -> entry.value.activities.any { (it.actionMask and actionMask) != 0L } }
            .associate { it.key.packageName to it.value }
    }

    override suspend fun getPackageManifestsForUser(
        user: UserId,
        packageNames: Collection<String>,
    ): Map<String, PackageActivityManifest> {
        val wanted = packageNames.toSet()
        return manifestsByApp.value.entries
            .filter { it.key.userId == user && it.key.packageName in wanted }
            .associate { it.key.packageName to it.value }
    }

    override fun observePackageActivitiesForActionMask(
        user: UserId,
        actionMask: Long,
    ): Flow<Map<String, List<ActivityIntentSummary>>> = manifestsByApp.map { map ->
        map.entries
            .filter { it.key.userId == user }
            .filter { entry -> entry.value.activities.any { (it.actionMask and actionMask) != 0L } }
            .associate { it.key.packageName to it.value.activities }
    }

    override fun observeUserScans(user: UserId): Flow<Map<String, ActivityManifestScan>> = manifestsByApp.map { map ->
        map.entries
            .filter { it.key.userId == user }
            .associate { it.key.packageName to it.value.scan }
    }

    override fun observePackageManifest(app: AppKey): Flow<PackageActivityManifest?> = manifestsByApp.map { it[app] }

    override suspend fun getPackageActivitiesForUser(
        user: UserId,
        packageNames: Collection<String>,
    ): Map<String, List<ActivityIntentSummary>> {
        val wanted = packageNames.toSet()
        return manifestsByApp.value.entries
            .filter { it.key.userId == user && it.key.packageName in wanted }
            .associate { it.key.packageName to it.value.activities }
    }
}
