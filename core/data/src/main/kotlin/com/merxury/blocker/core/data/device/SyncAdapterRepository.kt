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

package com.merxury.blocker.core.data.device

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.model.component.ComponentId
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

const val SYNC_ADAPTER_ACTION = "android.content.SyncAdapter"

/** Look up the sync services visible to Blocker once per operation. IFW rules outlive PM changes and apply across users. */
fun interface SyncAdapterRepository {
    /** Null means Android denied the lookup. Callers must not add unverified service blocks. */
    suspend fun syncAdapters(): Set<ComponentId>?
}

internal class LocalSyncAdapterRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    @Dispatcher(IO) private val io: CoroutineDispatcher,
) : SyncAdapterRepository {
    override suspend fun syncAdapters(): Set<ComponentId>? = withContext(io) {
        val flags = PackageManager.GET_META_DATA or PackageManager.MATCH_DISABLED_COMPONENTS or
            PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE
        // A narrower retry could miss a service installed only in another profile.
        query(flags or PackageManager.MATCH_UNINSTALLED_PACKAGES)
    }

    private fun query(flags: Int): Set<ComponentId>? = try {
        context.packageManager.queryIntentServices(Intent(SYNC_ADAPTER_ACTION), flags)
            .mapNotNullTo(mutableSetOf()) { match ->
                val service = match.serviceInfo ?: return@mapNotNullTo null
                if (service.metaData?.containsKey(SYNC_ADAPTER_ACTION) != true) return@mapNotNullTo null
                ComponentId(service.packageName, service.name)
            }
    } catch (e: SecurityException) {
        Timber.w(e, "Cannot query sync adapters with flags %d", flags)
        null
    }
}
