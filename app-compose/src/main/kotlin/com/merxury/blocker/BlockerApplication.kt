/*
 * Copyright 2025 Blocker
 * Copyright 2022 The Android Open Source Project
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

package com.merxury.blocker

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.StrictMode
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.SingletonImageLoader
import com.merxury.blocker.core.data.device.DeviceUserMonitor
import com.merxury.blocker.core.data.device.PackageChangeMonitor
import com.merxury.blocker.core.data.device.PmBlockRecordSeeder
import com.merxury.blocker.core.data.repository.userdata.UserDataRepository
import com.merxury.blocker.core.di.ApplicationScope
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.logging.CrashLogHandler
import com.merxury.blocker.core.logging.ReleaseTree
import com.merxury.blocker.core.model.preference.RuleServerProvider.GITHUB
import com.merxury.blocker.core.model.preference.RuleServerProvider.GITLAB
import com.merxury.blocker.core.utils.AppDebugChecker
import com.merxury.blocker.sync.initializers.Sync
import com.merxury.blocker.sync.workers.AutoBlockWork
import com.merxury.blocker.sync.workers.WakeWork
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.lsposed.hiddenapibypass.HiddenApiBypass
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject

/**
 * [Application] class for Blocker
 */
@HiltAndroidApp
class BlockerApplication :
    Application(),
    SingletonImageLoader.Factory,
    Configuration.Provider {
    @Inject
    lateinit var wakeWork: WakeWork

    @Inject
    lateinit var autoBlockWork: AutoBlockWork

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var userDataRepository: UserDataRepository

    @Inject
    lateinit var imageLoader: dagger.Lazy<ImageLoader>

    @Inject
    lateinit var profileVerifierLogger: ProfileVerifierLogger

    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    @Inject
    lateinit var releaseTree: ReleaseTree

    @Inject
    lateinit var crashLogHandler: CrashLogHandler

    @Inject
    lateinit var appDebugChecker: AppDebugChecker

    @Inject
    lateinit var pmBlockRecordSeeder: PmBlockRecordSeeder

    @Inject
    @Dispatcher(IO)
    lateinit var ioDispatcher: CoroutineDispatcher

    @Inject
    lateinit var deviceUserMonitor: DeviceUserMonitor

    @Inject
    lateinit var packageChangeMonitor: PackageChangeMonitor

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        if (appDebugChecker.isDebugMode()) {
            Timber.plant(Timber.DebugTree())
            // Log main thread policy violations.
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            detectUnbufferedIo()
                        }
                        detectDiskWrites()
                        detectCustomSlowCalls()
                        detectNetwork()
                        penaltyLog()
                    }
                    .build(),
            )
        }
        releaseTree.start()
        Timber.plant(releaseTree)
        crashLogHandler.install()
        initAppSettings()
        addApiExemptions()
        packageChangeMonitor.start()
        profileVerifierLogger()
        Sync.initialize(context = this, wakeWork = wakeWork, autoBlockWork = autoBlockWork)
    }

    override fun newImageLoader(context: Context): ImageLoader = imageLoader.get()

    private fun initAppSettings() {
        deviceUserMonitor.start()
        applicationScope.launch(ioDispatcher) {
            removeLegacyDebloaterDatabase(this@BlockerApplication)
            removeLegacyGeneralRuleDatabase(this@BlockerApplication)
            pmBlockRecordSeeder.seedOnce()
        }
        applicationScope.launch {
            val userData = userDataRepository.userData.first()
            if (!userData.isFirstTimeInitializationCompleted) {
                setDefaultRuleProvider()
                userDataRepository.setIsFirstTimeInitializationCompleted(true)
            }
        }
    }

    private suspend fun setDefaultRuleProvider() {
        // Set default server provider for first time run
        val locale = Locale.getDefault()
        if (locale.language == "zh" && locale.country == "CN") {
            // Set default server provider to GitLab for Chinese users
            Timber.i("Set default server provider to GitLab")
            userDataRepository.setRuleServerProvider(GITLAB)
        } else {
            Timber.i("Set default server provider to GitHub")
            userDataRepository.setRuleServerProvider(GITHUB)
        }
    }

    private fun addApiExemptions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Timber.i("Add hidden API exemptions")
            HiddenApiBypass.addHiddenApiExemptions("")
        }
    }
}

/** Deletes the obsolete manifest cache left by versions that used a separate database. */
internal fun removeLegacyDebloaterDatabase(context: Context) {
    val file = context.getDatabasePath("share_target")
    SQLiteDatabase.deleteDatabase(file)
    if (file.exists()) Timber.w("Cannot delete the old debloater database")
}

/** Deletes the obsolete rule cache after the app switches to catalog storage. */
internal fun removeLegacyGeneralRuleDatabase(context: Context) {
    val database = "general_rule"
    if (!context.deleteDatabase(database) && context.getDatabasePath(database).exists()) {
        Timber.w("Cannot delete the old general rule database")
    }
}
