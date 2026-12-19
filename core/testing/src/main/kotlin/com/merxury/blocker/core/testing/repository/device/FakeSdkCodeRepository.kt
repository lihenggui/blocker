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

import com.merxury.blocker.core.data.device.SdkCodeRepository
import com.merxury.blocker.core.data.device.SdkCodeResult
import com.merxury.blocker.core.data.device.SdkManifestCatalog
import com.merxury.blocker.core.data.repository.catalog.SdkCatalogVersion
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.system.InstalledApp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject

/**
 * In-memory [SdkCodeRepository] for unit tests. Defaults to [SdkCodeResult.Unavailable] until
 * tests supply a [handler] or [result].
 */
class FakeSdkCodeRepository @Inject constructor() : SdkCodeRepository {
    private val version = MutableStateFlow<SdkCatalogVersion?>(null)
    private val cacheUpdates = MutableStateFlow(0L)

    /** Result returned by [scan] when [handler] is null. */
    var result: SdkCodeResult = SdkCodeResult.Unavailable()

    /** Optional custom scan handler for tests that suspend or vary results per app. */
    var handler: (suspend (InstalledApp) -> SdkCodeResult)? = null

    /** Optional custom DEX-ID scan handler for tests exercising [scanDexIds]. */
    var dexIdsHandler: (suspend (InstalledApp) -> Set<String>?)? = null

    /** Manifest ownership snapshot returned by [manifestCatalog]. */
    var manifestSnapshot: SdkManifestCatalog? = null

    /** Cached DEX matches returned by [cachedDexIds]. */
    val cachedDexMatches = mutableMapOf<AppKey, Set<String>>()

    /** Apps passed to [scan], in call order. */
    val scannedApps = mutableListOf<AppKey>()

    /** Apps passed to [scanDexIds], in call order. */
    val scannedDexApps = mutableListOf<AppKey>()

    /** Pairs of (app, includeStartup) passed to [scan], in call order. */
    val scanRequests = mutableListOf<Pair<AppKey, Boolean>>()

    override val catalogVersion: Flow<SdkCatalogVersion?> = version
    override val dexCacheUpdates: Flow<Long> = cacheUpdates.asStateFlow()

    override suspend fun scan(app: InstalledApp): SdkCodeResult = scan(app, includeStartup = true)

    override suspend fun scan(app: InstalledApp, includeStartup: Boolean): SdkCodeResult {
        scannedApps += app.key
        scanRequests += app.key to includeStartup
        return handler?.invoke(app) ?: result
    }

    override suspend fun scanDexIds(app: InstalledApp): Set<String>? {
        scannedDexApps += app.key
        val custom = dexIdsHandler
        if (custom != null) return custom(app)
        return super.scanDexIds(app)
    }

    override suspend fun cachedDexIds(user: UserId, apps: List<InstalledApp>): Map<AppKey, Set<String>> {
        val requested = apps.filter { it.key.userId == user }.mapTo(HashSet()) { it.key }
        return cachedDexMatches.filterKeys { it in requested }
    }

    override suspend fun manifestCatalog(): SdkManifestCatalog = manifestSnapshot
        ?: SdkManifestCatalog(
            catalogRevision = version.value?.revision,
            reservedComponentClasses = result.reservedComponentClasses,
        )

    override suspend fun reservedComponentClasses(): Set<String> = manifestSnapshot?.reservedComponentClasses
        ?: result.reservedComponentClasses

    fun sendCatalogVersion(catalogVersion: SdkCatalogVersion?) {
        version.value = catalogVersion
    }

    fun notifyDexCacheUpdated() {
        cacheUpdates.update { it + 1L }
    }
}
