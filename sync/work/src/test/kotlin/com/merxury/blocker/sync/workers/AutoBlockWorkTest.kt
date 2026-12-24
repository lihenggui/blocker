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

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.privileged.UnavailableReason
import com.merxury.blocker.core.testing.controller.FakePrivilegedChannel
import com.merxury.blocker.core.testing.repository.TestUserDataRepository
import com.merxury.blocker.core.testing.repository.autorule.FakeAutoRuleRepository
import com.merxury.blocker.core.testing.repository.defaultUserData
import com.merxury.blocker.sync.autorule.AndroidAutoBlockNotifier
import com.merxury.blocker.sync.autorule.AutoBlockUndoReceiver
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@OptIn(ExperimentalCoroutinesApi::class)
class AutoBlockWorkTest {
    private val context get() = RuntimeEnvironment.getApplication() as Application
    private val channel = FakePrivilegedChannel(ChannelState.Unavailable(UnavailableReason.NOT_CHECKED))
    private val autoRules = FakeAutoRuleRepository()
    private val userData = TestUserDataRepository().apply { sendUserData(defaultUserData) }
    private val receivedPackages = mutableListOf<String?>()

    @After
    fun tearDown() {
        WorkManager.getInstance(context).cancelAllWork().result.get()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun TestScope.initializeWork(work: AutoBlockWork = AutoBlockWork(context, channel, autoRules, userData, backgroundScope)): WorkManager {
        val factory = object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters,
            ): ListenableWorker = object : ListenableWorker(appContext, workerParameters) {
                override fun startWork() = androidx.concurrent.futures.CallbackToFutureAdapter.getFuture { completer ->
                    receivedPackages += workerParameters.inputData.getString(AutoBlockWorker.KEY_PACKAGE_NAME)
                    completer.set(Result.success())
                    "auto-block-test"
                }
            }
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setWorkerFactory(factory).build(),
        )
        work.initialize()
        runCurrent()
        return WorkManager.getInstance(context)
    }

    @Test
    fun givenInitializedAutoBlockWork_whenPackageAddedOrReplaced_thenSchedulesPerPackageWork() = runTest {
        val workManager = initializeWork()

        context.sendBroadcast(Intent(Intent.ACTION_PACKAGE_ADDED, Uri.parse("package:com.example.fresh")))
        shadowOf(Looper.getMainLooper()).idle()

        val infos = workManager.getWorkInfosForUniqueWork("auto-block-pkg:com.example.fresh").get()
        assertThat(infos).hasSize(1)
        assertThat(infos.single().state).isEqualTo(WorkInfo.State.ENQUEUED)

        // EXTRA_REPLACING on PACKAGE_ADDED is skipped in favor of PACKAGE_REPLACED.
        context.sendBroadcast(
            Intent(Intent.ACTION_PACKAGE_ADDED, Uri.parse("package:com.example.updating"))
                .putExtra(Intent.EXTRA_REPLACING, true),
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(workManager.getWorkInfosForUniqueWork("auto-block-pkg:com.example.updating").get()).isEmpty()

        context.sendBroadcast(Intent(Intent.ACTION_PACKAGE_REPLACED, Uri.parse("package:com.example.updating")))
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(workManager.getWorkInfosForUniqueWork("auto-block-pkg:com.example.updating").get()).hasSize(1)
    }

    @Test
    fun givenChannelBecomesReady_whenIdle_thenEnqueuesReconciliation() = runTest {
        initializeWork()
        assertThat(receivedPackages).isEmpty()

        channel.setState(ChannelState.Ready(PrivilegedIdentity.ROOT))
        runCurrent()

        assertThat(receivedPackages).containsExactly(null)
    }

    @Test
    fun givenInitRuleAdded_whenAutoBlockIsEnabled_thenSchedulesAnInitScan() = runTest {
        val workManager = initializeWork()
        fun scans() = workManager.getWorkInfosForUniqueWork(AutoBlockBaselineWorker.INIT_SCAN_WORK).get()

        autoRules.setRule("sdk-components", blockComponents = true, blockInit = false)
        autoRules.setRule("sdk-init", blockComponents = false, blockInit = true)
        runCurrent()
        assertThat(scans()).isEmpty()

        userData.setAutoBlockEnabled(true)
        runCurrent()
        assertThat(scans()).hasSize(1)
    }

    @Test
    fun givenInitRuleAlreadySaved_whenInitialized_thenNoScanIsScheduled() = runTest {
        autoRules.setRule("sdk-init", blockComponents = false, blockInit = true)
        userData.setAutoBlockEnabled(true)

        val workManager = initializeWork()

        assertThat(workManager.getWorkInfosForUniqueWork(AutoBlockBaselineWorker.INIT_SCAN_WORK).get()).isEmpty()
    }

    @Test
    fun givenUndoBroadcast_whenReceived_thenEnqueuesUniqueUndoWork() = runTest {
        val workManager = initializeWork()
        val intent = Intent(AndroidAutoBlockNotifier.ACTION_UNDO_AUTO_BLOCK).apply {
            putExtra(AndroidAutoBlockNotifier.EXTRA_PACKAGE_NAME, "com.example.undo")
            putExtra(AndroidAutoBlockNotifier.EXTRA_USER_ID, 0)
            putExtra(AndroidAutoBlockNotifier.EXTRA_APP_LABEL, "Undo App")
            putExtra(AndroidAutoBlockNotifier.EXTRA_NOTIFICATION_ID, 2500)
            putExtra(AndroidAutoBlockNotifier.EXTRA_OPERATION_ID, 42L)
            putStringArrayListExtra(
                AndroidAutoBlockNotifier.EXTRA_BLOCKED_INIT_SDK_IDS,
                arrayListOf("sdk-init"),
            )
        }

        AutoBlockUndoReceiver().onReceive(context, intent)
        shadowOf(Looper.getMainLooper()).idle()

        val infos = workManager.getWorkInfosForUniqueWork("auto-block-undo:0:com.example.undo").get()
        assertThat(infos).hasSize(1)
    }
}
