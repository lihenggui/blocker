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

package com.merxury.blocker.core.datastore

import androidx.datastore.core.DataStore
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** Persisted user intent for SDK initialization blocking on one target app. */
data class StoredSdkHookIntent(
    val app: AppKey,
    val targetSignersSha256: String,
    val firstInstallTimeMs: Long,
    val blockedSdkIds: Set<String>,
)

@Singleton
class SdkHookPreferencesDataSource @Inject constructor(
    private val sdkHookPreferences: DataStore<SdkHookPreferences>,
) {
    fun observeIntent(app: AppKey): Flow<StoredSdkHookIntent?> = sdkHookPreferences.data.map { prefs ->
        prefs.appIntentsMap[storageKey(app)]?.toStored(app)
    }

    fun observeAllIntents(): Flow<Map<AppKey, StoredSdkHookIntent>> = sdkHookPreferences.data.map { prefs ->
        buildMap(prefs.appIntentsMap.size) {
            prefs.appIntentsMap.values.forEach { entry ->
                val app = AppKey(entry.packageName, UserId(entry.userId))
                put(app, entry.toStored(app))
            }
        }
    }

    suspend fun getIntent(app: AppKey): StoredSdkHookIntent? = sdkHookPreferences.data.first().appIntentsMap[storageKey(app)]?.toStored(app)

    suspend fun saveIntent(intent: StoredSdkHookIntent) {
        val key = storageKey(intent.app)
        sdkHookPreferences.updateData { current ->
            val builder = current.toBuilder()
            if (intent.blockedSdkIds.isEmpty()) {
                builder.removeAppIntents(key)
            } else {
                builder.putAppIntents(
                    key,
                    AppSdkHookIntent.newBuilder()
                        .setPackageName(intent.app.packageName)
                        .setUserId(intent.app.userId.value)
                        .setTargetSignersSha256(intent.targetSignersSha256)
                        .setFirstInstallTimeMs(intent.firstInstallTimeMs)
                        .addAllBlockedSdkIds(intent.blockedSdkIds.sorted())
                        .build(),
                )
            }
            builder.build()
        }
    }

    suspend fun clearIntent(app: AppKey) {
        val key = storageKey(app)
        sdkHookPreferences.updateData { current ->
            if (!current.containsAppIntents(key)) {
                current
            } else {
                current.toBuilder().removeAppIntents(key).build()
            }
        }
    }

    private fun AppSdkHookIntent.toStored(app: AppKey): StoredSdkHookIntent = StoredSdkHookIntent(
        app = app,
        targetSignersSha256 = targetSignersSha256,
        firstInstallTimeMs = firstInstallTimeMs,
        blockedSdkIds = blockedSdkIdsList.toSet(),
    )

    private fun storageKey(app: AppKey): String = "${app.userId.value}:${app.packageName}"
}
