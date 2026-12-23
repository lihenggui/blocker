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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.merxury.blocker.core.data.repository.autorule.AutoRuleRepository
import com.merxury.blocker.core.data.repository.userdata.UserDataRepository
import com.merxury.blocker.core.di.ApplicationScope
import com.merxury.blocker.core.domain.autorule.AutoBlockEngine
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.privileged.PrivilegedChannel
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

@HiltWorker
class AutoBlockWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val engine: AutoBlockEngine,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (runAttemptCount >= MAX_RETRY_ATTEMPTS) return Result.failure()
        val targetPackage = inputData.getString(KEY_PACKAGE_NAME)?.takeIf { it.isNotBlank() }
        return try {
            val ok = engine.reconcile(targetPackage = targetPackage)
            if (ok) Result.success() else retryOrFail()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Auto-block worker failed for package=%s", targetPackage)
            retryOrFail()
        }
    }

    internal companion object {
        const val KEY_PACKAGE_NAME = "auto_block_package_name"
    }
}

/**
 * Coordinates automatic SDK blocking across live package installs/updates, channel readiness
 * transitions, foreground entry, and a periodic safety-net reconciliation. Scans installed apps
 * when the rules that block SDK initialization change.
 */
@Singleton
class AutoBlockWork @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val channel: PrivilegedChannel,
    private val autoRules: AutoRuleRepository,
    private val userData: UserDataRepository,
    @param:ApplicationScope private val scope: CoroutineScope,
) {
    private val initialized = AtomicBoolean(false)

    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<DelegatingWorker>(6, TimeUnit.HOURS)
                .setInitialDelay(6, TimeUnit.HOURS)
                .setInputData(AutoBlockWorker::class.delegatedData())
                .build(),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED)
                addDataScheme("package")
            }
            ContextCompat.registerReceiver(
                context,
                AutoBlockPackagesChangedReceiver(),
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        scope.launch {
            channel.state
                .map { (it as? ChannelState.Ready)?.identity }
                .distinctUntilChanged()
                .collect { identity ->
                    if (identity != null) {
                        enqueueAll(context, ExistingWorkPolicy.KEEP)
                    }
                }
        }
        scope.launch {
            combine(autoRules.rules, userData.userData) { rules, preferences ->
                if (preferences.autoBlockEnabled) {
                    rules.filter { it.blockInit }.mapTo(hashSetOf()) { it.ruleId }
                } else {
                    emptySet()
                }
            }
                .distinctUntilChanged()
                // The first value is what the previous process already enqueued a scan for.
                .drop(1)
                .collect { initRuleIds ->
                    if (initRuleIds.isNotEmpty()) AutoBlockBaselineWorker.enqueueInitScan(context)
                }
        }
    }

    fun onForeground() {
        enqueueAll(context, ExistingWorkPolicy.KEEP)
    }

    internal companion object {
        private const val PERIODIC_WORK = "auto-block-periodic"
        private const val RECONCILE_WORK = "auto-block-reconcile"
        private const val PACKAGE_WORK_PREFIX = "auto-block-pkg:"
        private const val PACKAGE_DEBOUNCE_MILLIS = 1_500L

        internal fun enqueueAll(
            context: Context,
            policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP,
        ) = WorkManager.getInstance(context).enqueueUniqueWork(
            RECONCILE_WORK,
            policy,
            OneTimeWorkRequestBuilder<DelegatingWorker>()
                .setInputData(AutoBlockWorker::class.delegatedData())
                .build(),
        )

        internal fun enqueuePackage(
            context: Context,
            packageName: String,
        ) = WorkManager.getInstance(context).enqueueUniqueWork(
            "$PACKAGE_WORK_PREFIX$packageName",
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<DelegatingWorker>()
                .setInitialDelay(PACKAGE_DEBOUNCE_MILLIS, TimeUnit.MILLISECONDS)
                .setInputData(
                    AutoBlockWorker::class.delegatedData {
                        putString(AutoBlockWorker.KEY_PACKAGE_NAME, packageName)
                    },
                )
                .build(),
        )
    }
}

class AutoBlockPackagesChangedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        when (action) {
            Intent.ACTION_PACKAGE_ADDED,
            Intent.ACTION_PACKAGE_REPLACED,
            Intent.ACTION_PACKAGE_FULLY_REMOVED,
            -> {
                if (action == Intent.ACTION_PACKAGE_ADDED && intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) {
                    // Wait for the paired ACTION_PACKAGE_REPLACED broadcast.
                    return
                }
                val packageName = intent.data?.takeIf { it.scheme == "package" }?.schemeSpecificPart
                    ?.takeIf { it.isNotBlank() } ?: return
                if (packageName == context.packageName) return
                val pending = goAsync()
                try {
                    AutoBlockWork.enqueuePackage(context, packageName)
                        .result
                        .addListener(pending::finish, Runnable::run)
                } catch (e: RuntimeException) {
                    pending.finish()
                    throw e
                }
            }

            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> {
                val pending = goAsync()
                try {
                    AutoBlockWork.enqueueAll(context, ExistingWorkPolicy.REPLACE)
                        .result
                        .addListener(pending::finish, Runnable::run)
                } catch (e: RuntimeException) {
                    pending.finish()
                    throw e
                }
            }
        }
    }
}
