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
import com.merxury.blocker.core.data.repository.catalog.SdkCatalogVersion
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.system.InstalledApp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import javax.inject.Inject

/**
 * In-memory [SdkCodeRepository] for unit tests. Defaults to [SdkCodeResult.Unavailable] until
 * tests supply a [handler] or [result].
 */
class FakeSdkCodeRepository @Inject constructor() : SdkCodeRepository {
    private val version = MutableStateFlow<SdkCatalogVersion?>(null)

    /** Result returned by [scan] when [handler] is null. */
    var result: SdkCodeResult = SdkCodeResult.Unavailable()

    /** Optional custom scan handler for tests that suspend or vary results per app. */
    var handler: (suspend (InstalledApp) -> SdkCodeResult)? = null

    /** Apps passed to [scan], in call order. */
    val scannedApps = mutableListOf<AppKey>()

    /** Pairs of (app, includeStartup) passed to [scan], in call order. */
    val scanRequests = mutableListOf<Pair<AppKey, Boolean>>()

    override val catalogVersion: Flow<SdkCatalogVersion?> = version

    override suspend fun scan(app: InstalledApp): SdkCodeResult = scan(app, includeStartup = true)

    override suspend fun scan(app: InstalledApp, includeStartup: Boolean): SdkCodeResult {
        scannedApps += app.key
        scanRequests += app.key to includeStartup
        return handler?.invoke(app) ?: result
    }

    override suspend fun reservedComponentClasses(): Set<String> = result.reservedComponentClasses

    fun sendCatalogVersion(catalogVersion: SdkCatalogVersion?) {
        version.value = catalogVersion
    }
}
