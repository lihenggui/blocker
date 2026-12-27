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

package com.merxury.blocker.sync.workers

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.merxury.blocker.core.domain.autorule.AutoBlockEngine
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * Updates the record of SDKs that installed apps already contain, so automatic rules can tell an
 * SDK added by an app update from one that was there before.
 */
@HiltWorker
class AutoBlockBaselineWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val engine: AutoBlockEngine,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (runAttemptCount >= MAX_RETRY_ATTEMPTS) return Result.failure()
        return try {
            if (inputData.getBoolean(KEY_CATALOG_CHANGED, false)) {
                if (engine.recordCatalogChange()) Result.success() else retryOrFail()
            } else {
                engine.resolveInitBaseline()
                Result.success()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Cannot update the auto-block baseline")
            retryOrFail()
        }
    }

    internal companion object {
        const val KEY_CATALOG_CHANGED = "auto_block_catalog_changed"
        const val CATALOG_WORK = "auto-block-baseline-catalog"
        const val INIT_SCAN_WORK = "auto-block-baseline-init"

        /** Records what the installed catalog newly recognizes, then scans for SDK initialization. */
        fun enqueueCatalogChange(context: Context) = WorkManager.getInstance(context)
            .beginUniqueWork(CATALOG_WORK, ExistingWorkPolicy.REPLACE, request(catalogChanged = true))
            .then(initScan())
            .enqueue()

        /** Scans installed apps after the rules that block SDK initialization changed. */
        fun enqueueInitScan(context: Context) = WorkManager.getInstance(context)
            .enqueueUniqueWork(INIT_SCAN_WORK, ExistingWorkPolicy.REPLACE, initScan())

        /** Scanning reads every APK, so it waits until the battery is not low. */
        private fun initScan() = request(
            catalogChanged = false,
            constraints = Constraints.Builder().setRequiresBatteryNotLow(true).build(),
        )

        private fun request(
            catalogChanged: Boolean,
            constraints: Constraints = Constraints.NONE,
        ): OneTimeWorkRequest = OneTimeWorkRequestBuilder<DelegatingWorker>()
            .setConstraints(constraints)
            .setInputData(AutoBlockBaselineWorker::class.delegatedData { putBoolean(KEY_CATALOG_CHANGED, catalogChanged) })
            .build()
    }
}
