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

package com.merxury.blocker.sync.autorule

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.merxury.blocker.core.data.repository.autorule.AutoBlockNotifier
import com.merxury.blocker.core.domain.autorule.AutoBlockEngine
import com.merxury.blocker.core.model.autorule.AutoBlockAppEvent
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.sync.R
import com.merxury.blocker.sync.workers.DelegatingWorker
import com.merxury.blocker.sync.workers.delegatedData
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import com.merxury.blocker.core.common.R as CommonR

internal const val AUTO_BLOCK_CHANNEL_ID = "AutoBlockNotificationChannel"
private const val AUTO_BLOCK_GROUP_KEY = "com.merxury.blocker.AUTO_BLOCK"
private const val NOTIFICATION_ID_BASE = 2400

@Singleton
internal class AndroidAutoBlockNotifier @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : AutoBlockNotifier {
    override fun notify(event: AutoBlockAppEvent) {
        if (!canPostNotifications(context)) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureChannel(context, manager)

        val notificationId = notificationIdFor(event.app)
        val title = formatTitle(event)
        val body = formatBody(event)

        val builder = NotificationCompat.Builder(context, AUTO_BLOCK_CHANNEL_ID)
            .setSmallIcon(CommonR.drawable.core_common_ic_blocker_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setGroup(AUTO_BLOCK_GROUP_KEY)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)

        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launchIntent ->
            val contentPending = PendingIntent.getActivity(
                context,
                notificationId,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.setContentIntent(contentPending)
        }

        if (event.operationId != null || event.blockedInitSdkIds.isNotEmpty()) {
            val undoIntent = Intent(context, AutoBlockUndoReceiver::class.java).apply {
                action = ACTION_UNDO_AUTO_BLOCK
                putExtra(EXTRA_NOTIFICATION_ID, notificationId)
                putExtra(EXTRA_PACKAGE_NAME, event.app.packageName)
                putExtra(EXTRA_USER_ID, event.app.userId.value)
                putExtra(EXTRA_APP_LABEL, event.appLabel)
                if (event.operationId != null) {
                    putExtra(EXTRA_OPERATION_ID, event.operationId)
                }
                putExtra(EXTRA_FIRST_INSTALL_TIME, event.firstInstallTimeMs)
                putStringArrayListExtra(EXTRA_BLOCKED_INIT_SDK_IDS, ArrayList(event.blockedInitSdkIds))
            }
            val undoPending = PendingIntent.getBroadcast(
                context,
                notificationId,
                undoIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                0,
                context.getString(R.string.sync_work_auto_block_action_undo),
                undoPending,
            )
        }

        manager.notify(notificationId, builder.build())
    }

    private fun formatTitle(event: AutoBlockAppEvent): String = when {
        event.componentsBlocked > 0 && event.blockedInitSdkIds.isNotEmpty() ->
            context.getString(
                R.string.sync_work_auto_block_title_both,
                event.appLabel,
                context.resources.getQuantityString(
                    R.plurals.sync_work_auto_block_component_count,
                    event.componentsBlocked,
                    event.componentsBlocked,
                ),
                context.resources.getQuantityString(
                    R.plurals.sync_work_auto_block_init_count,
                    event.blockedInitSdkIds.size,
                    event.blockedInitSdkIds.size,
                ),
            )

        event.componentsBlocked > 0 ->
            context.resources.getQuantityString(
                R.plurals.sync_work_auto_block_title_components,
                event.componentsBlocked,
                event.appLabel,
                event.componentsBlocked,
            )

        else ->
            context.resources.getQuantityString(
                R.plurals.sync_work_auto_block_title_init,
                event.blockedInitSdkIds.size,
                event.appLabel,
                event.blockedInitSdkIds.size,
            )
    }

    private fun formatBody(event: AutoBlockAppEvent): String {
        val rulesText = event.matchedRuleNames.joinToString(", ")
        val matchedLine = context.getString(R.string.sync_work_auto_block_matched_rules, rulesText)
        return if (event.outOfScopeInitSdkIds.isNotEmpty()) {
            "$matchedLine\n${context.getString(R.string.sync_work_auto_block_out_of_scope_hint)}"
        } else {
            matchedLine
        }
    }

    internal companion object {
        const val ACTION_UNDO_AUTO_BLOCK = "com.merxury.blocker.sync.action.UNDO_AUTO_BLOCK"
        const val EXTRA_NOTIFICATION_ID = "notification_id"
        const val EXTRA_PACKAGE_NAME = "package_name"
        const val EXTRA_USER_ID = "user_id"
        const val EXTRA_APP_LABEL = "app_label"
        const val EXTRA_OPERATION_ID = "operation_id"
        const val EXTRA_FIRST_INSTALL_TIME = "first_install_time"
        const val EXTRA_BLOCKED_INIT_SDK_IDS = "blocked_init_sdk_ids"

        fun notificationIdFor(app: AppKey): Int = NOTIFICATION_ID_BASE + ((app.packageName.hashCode() * 31 + app.userId.value) and 0x7FFF)

        fun canPostNotifications(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        fun ensureChannel(context: Context, manager: NotificationManager) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    AUTO_BLOCK_CHANNEL_ID,
                    context.getString(R.string.sync_work_auto_block_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = context.getString(R.string.sync_work_auto_block_channel_description)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }
}

/** Durable WorkManager worker executing notification Undo outside the broadcast timeout window. */
@HiltWorker
class AutoBlockUndoWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted params: WorkerParameters,
    private val engine: AutoBlockEngine,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val packageName = inputData.getString(AndroidAutoBlockNotifier.EXTRA_PACKAGE_NAME)
            ?.takeIf { it.isNotBlank() } ?: return Result.failure()
        val userId = inputData.getInt(AndroidAutoBlockNotifier.EXTRA_USER_ID, 0)
        val appLabel = inputData.getString(AndroidAutoBlockNotifier.EXTRA_APP_LABEL)
            ?.takeIf { it.isNotBlank() } ?: packageName
        val notificationId = inputData.getInt(AndroidAutoBlockNotifier.EXTRA_NOTIFICATION_ID, 0)
        val operationId = inputData.getLong(AndroidAutoBlockNotifier.EXTRA_OPERATION_ID, -1L)
            .takeIf { it >= 0L }
        val expectedFirstInstallTimeMs = inputData.getLong(AndroidAutoBlockNotifier.EXTRA_FIRST_INSTALL_TIME, 0L)
        val initSdkIds = inputData.getNullableStringArray(AndroidAutoBlockNotifier.EXTRA_BLOCKED_INIT_SDK_IDS)
            .orEmpty()
            .filterNotNull()
            .toSet()

        val undone = try {
            engine.undoAutoBlock(
                operationId = operationId,
                app = AppKey(packageName, UserId(userId)),
                blockedInitSdkIds = initSdkIds,
                expectedFirstInstallTimeMs = expectedFirstInstallTimeMs,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Failed to undo auto-block for %s", packageName)
            false
        }
        updateUndoNotification(context, notificationId, appLabel, undone)
        return Result.success()
    }

    private fun updateUndoNotification(
        context: Context,
        notificationId: Int,
        appLabel: String,
        undone: Boolean,
    ) {
        if (notificationId == 0 || !AndroidAutoBlockNotifier.canPostNotifications(context)) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        AndroidAutoBlockNotifier.ensureChannel(context, manager)
        val title = if (undone) {
            context.getString(R.string.sync_work_auto_block_undone_title, appLabel)
        } else {
            context.getString(R.string.sync_work_auto_block_undo_failed_title, appLabel)
        }
        val notification = NotificationCompat.Builder(context, AUTO_BLOCK_CHANNEL_ID)
            .setSmallIcon(CommonR.drawable.core_common_ic_blocker_notification)
            .setContentTitle(title)
            .setGroup(AUTO_BLOCK_GROUP_KEY)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        manager.notify(notificationId, notification)
    }
}

class AutoBlockUndoReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AndroidAutoBlockNotifier.ACTION_UNDO_AUTO_BLOCK) return
        val packageName = intent.getStringExtra(AndroidAutoBlockNotifier.EXTRA_PACKAGE_NAME)
            ?.takeIf { it.isNotBlank() } ?: return
        val userId = intent.getIntExtra(AndroidAutoBlockNotifier.EXTRA_USER_ID, 0)
        val appLabel = intent.getStringExtra(AndroidAutoBlockNotifier.EXTRA_APP_LABEL)
            ?.takeIf { it.isNotBlank() } ?: packageName
        val notificationId = intent.getIntExtra(AndroidAutoBlockNotifier.EXTRA_NOTIFICATION_ID, 0)
        val operationId = intent.takeIf { it.hasExtra(AndroidAutoBlockNotifier.EXTRA_OPERATION_ID) }
            ?.getLongExtra(AndroidAutoBlockNotifier.EXTRA_OPERATION_ID, -1L)
            ?: -1L
        val firstInstallTimeMs = intent.getLongExtra(AndroidAutoBlockNotifier.EXTRA_FIRST_INSTALL_TIME, 0L)
        val initSdkIds = intent.getStringArrayListExtra(AndroidAutoBlockNotifier.EXTRA_BLOCKED_INIT_SDK_IDS)
            .orEmpty()
            .toTypedArray()

        val workRequest = OneTimeWorkRequestBuilder<DelegatingWorker>()
            .setInputData(
                AutoBlockUndoWorker::class.delegatedData {
                    putString(AndroidAutoBlockNotifier.EXTRA_PACKAGE_NAME, packageName)
                    putInt(AndroidAutoBlockNotifier.EXTRA_USER_ID, userId)
                    putString(AndroidAutoBlockNotifier.EXTRA_APP_LABEL, appLabel)
                    putInt(AndroidAutoBlockNotifier.EXTRA_NOTIFICATION_ID, notificationId)
                    putLong(AndroidAutoBlockNotifier.EXTRA_OPERATION_ID, operationId)
                    putLong(AndroidAutoBlockNotifier.EXTRA_FIRST_INSTALL_TIME, firstInstallTimeMs)
                    putStringArray(AndroidAutoBlockNotifier.EXTRA_BLOCKED_INIT_SDK_IDS, initSdkIds)
                },
            )
            .build()

        val pending = goAsync()
        try {
            val result = WorkManager.getInstance(context)
                .enqueueUniqueWork(
                    "auto-block-undo:$userId:$packageName",
                    ExistingWorkPolicy.REPLACE,
                    workRequest,
                )
                .result
            if (pending != null) {
                result.addListener(pending::finish, Runnable::run)
            }
        } catch (e: RuntimeException) {
            pending?.finish()
            throw e
        }
    }
}
