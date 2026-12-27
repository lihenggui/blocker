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

package com.merxury.blocker.ui

import android.util.Log
import androidx.compose.material3.adaptive.Posture
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.DarkMode
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.window.core.layout.WindowSizeClass.Companion.BREAKPOINTS_V1
import androidx.window.core.layout.computeWindowSizeClass
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import coil3.annotation.ExperimentalCoilApi
import coil3.compose.LocalAsyncImagePreviewHandler
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziOptions.CompareOptions
import com.github.takahirom.roborazzi.RoborazziOptions.RecordOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.merxury.blocker.R
import com.merxury.blocker.core.data.test.repository.FakeComponentDetailRepository
import com.merxury.blocker.core.data.test.repository.FakeGeneralRuleRepository
import com.merxury.blocker.core.data.test.repository.FakeOperationHistoryRepository
import com.merxury.blocker.core.data.test.repository.FakeUserDataRepository
import com.merxury.blocker.core.data.wake.WakeRepository
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.data.ControllerType
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.navigation.Navigator
import com.merxury.blocker.core.privileged.PrivilegedChannel
import com.merxury.blocker.core.privileged.di.PrivilegedChannelModule
import com.merxury.blocker.core.testing.controller.FakePrivilegedChannel
import com.merxury.blocker.core.testing.repository.device.FakeComponentStatusRepository
import com.merxury.blocker.core.testing.repository.device.FakeDeviceUserRepository
import com.merxury.blocker.core.testing.repository.device.FakeInstalledAppRepository
import com.merxury.blocker.feature.appdetail.api.navigation.AppDetailTabs
import com.merxury.blocker.feature.appdetail.api.navigation.navigateToAppDetail
import com.merxury.blocker.feature.history.api.navigation.navigateToHistory
import com.merxury.blocker.feature.history.api.navigation.navigateToHistoryOperation
import com.merxury.blocker.feature.settings.api.navigation.navigateToSettings
import com.merxury.blocker.feature.wake.api.navigation.navigateToWakeOverview
import com.merxury.blocker.uitesthiltmanifest.HiltComponentActivity
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import dagger.hilt.android.testing.UninstallModules
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File
import java.time.LocalDate
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject

/**
 * Generates and verifies Play Store / F-Droid Fastlane screenshots directly from [BlockerApp].
 *
 * Phone captures render at 400x720dp @ 480dpi (1200x2160 px, 1.8:1 <= 2:1, 24-bit RGB).
 * Tablet captures render at 1024x640dp @ 320dpi (2048x1280 px, 1.6:1 <= 2:1, 24-bit RGB).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = HiltTestApplication::class, qualifiers = "en-rUS-w1200dp-h1000dp-480dpi")
@LooperMode(LooperMode.Mode.PAUSED)
@HiltAndroidTest
@UninstallModules(PrivilegedChannelModule::class)
class FastlaneStoreScreenshotTest {

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<HiltComponentActivity>()

    @BindValue
    val privilegedChannel: PrivilegedChannel = FakePrivilegedChannel(ChannelState.Ready(PrivilegedIdentity.ROOT))

    @Inject
    lateinit var permissionMonitor: com.merxury.blocker.core.data.util.PermissionMonitor

    @Inject
    lateinit var deviceUsers: FakeDeviceUserRepository

    @Inject
    lateinit var installedApps: FakeInstalledAppRepository

    @Inject
    lateinit var componentStatus: FakeComponentStatusRepository

    @Inject
    lateinit var generalRules: FakeGeneralRuleRepository

    @Inject
    lateinit var componentDetails: FakeComponentDetailRepository

    @Inject
    lateinit var operationHistory: FakeOperationHistoryRepository

    @Inject
    lateinit var userData: FakeUserDataRepository

    @Inject
    lateinit var wakeRepository: WakeRepository

    @Before
    fun setUp() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        val config = Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            InstrumentationRegistry.getInstrumentation().context,
            config,
        )
        hiltRule.inject()
    }

    // region en-US phone screenshots

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h1000dp-480dpi")
    fun givenEnglishLocale_whenCapturingAppList_thenRecordsPhoneStoreScreenshot() {
        capturePhone("en-US", "1", chinese = false)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h1000dp-480dpi")
    fun givenEnglishLocale_whenCapturingAppDetail_thenRecordsPhoneStoreScreenshot() {
        capturePhone(
            localeDir = "en-US",
            fileName = "2",
            chinese = false,
            startNavigation = {
                it.navigateToAppDetail(
                    packageName = FastlaneStoreFixtures.FEATURED_PACKAGE,
                    tab = AppDetailTabs.Service.routeName,
                )
            },
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h1000dp-480dpi")
    fun givenEnglishLocale_whenCapturingBackgroundActivity_thenRecordsPhoneStoreScreenshot() {
        capturePhone(
            localeDir = "en-US",
            fileName = "3",
            chinese = false,
            startNavigation = { it.navigateToWakeOverview() },
            afterRender = { waitForText("QuickShop") },
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h1000dp-480dpi")
    fun givenEnglishLocale_whenCapturingGeneralRules_thenRecordsPhoneStoreScreenshot() {
        capturePhone(
            localeDir = "en-US",
            fileName = "4",
            chinese = false,
            afterRender = {
                tapNavTab(R.string.rules)
                waitForText("Firebase Analytics")
                composeTestRule.mainClock.advanceTimeBy(500)
            },
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h1000dp-480dpi")
    fun givenEnglishLocale_whenCapturingOperationHistory_thenRecordsPhoneStoreScreenshot() {
        capturePhone(
            localeDir = "en-US",
            fileName = "5",
            chinese = false,
            startNavigation = { it.navigateToHistory() },
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h1000dp-480dpi")
    fun givenEnglishLocale_whenCapturingDarkSettings_thenRecordsPhoneStoreScreenshot() {
        capturePhone(
            localeDir = "en-US",
            fileName = "6",
            chinese = false,
            darkMode = true,
            startNavigation = { it.navigateToSettings() },
        )
    }

    // endregion

    // region zh-CN phone screenshots

    @Test
    @Config(qualifiers = "zh-rCN-w1200dp-h1000dp-480dpi")
    fun givenSimplifiedChineseLocale_whenCapturingAppList_thenRecordsPhoneStoreScreenshot() {
        capturePhone("zh-CN", "1", chinese = true)
    }

    @Test
    @Config(qualifiers = "zh-rCN-w1200dp-h1000dp-480dpi")
    fun givenSimplifiedChineseLocale_whenCapturingAppDetail_thenRecordsPhoneStoreScreenshot() {
        capturePhone(
            localeDir = "zh-CN",
            fileName = "2",
            chinese = true,
            startNavigation = {
                it.navigateToAppDetail(
                    packageName = FastlaneStoreFixtures.FEATURED_PACKAGE,
                    tab = AppDetailTabs.Service.routeName,
                )
            },
        )
    }

    @Test
    @Config(qualifiers = "zh-rCN-w1200dp-h1000dp-480dpi")
    fun givenSimplifiedChineseLocale_whenCapturingBackgroundActivity_thenRecordsPhoneStoreScreenshot() {
        capturePhone(
            localeDir = "zh-CN",
            fileName = "3",
            chinese = true,
            startNavigation = { it.navigateToWakeOverview() },
            afterRender = { waitForText("轻购商城") },
        )
    }

    @Test
    @Config(qualifiers = "zh-rCN-w1200dp-h1000dp-480dpi")
    fun givenSimplifiedChineseLocale_whenCapturingGeneralRules_thenRecordsPhoneStoreScreenshot() {
        capturePhone(
            localeDir = "zh-CN",
            fileName = "4",
            chinese = true,
            afterRender = {
                tapNavTab(R.string.rules)
                waitForText("Firebase 统计分析")
                composeTestRule.mainClock.advanceTimeBy(500)
            },
        )
    }

    @Test
    @Config(qualifiers = "zh-rCN-w1200dp-h1000dp-480dpi")
    fun givenSimplifiedChineseLocale_whenCapturingOperationHistory_thenRecordsPhoneStoreScreenshot() {
        capturePhone(
            localeDir = "zh-CN",
            fileName = "5",
            chinese = true,
            startNavigation = { it.navigateToHistory() },
        )
    }

    @Test
    @Config(qualifiers = "zh-rCN-w1200dp-h1000dp-480dpi")
    fun givenSimplifiedChineseLocale_whenCapturingDarkSettings_thenRecordsPhoneStoreScreenshot() {
        capturePhone(
            localeDir = "zh-CN",
            fileName = "6",
            chinese = true,
            darkMode = true,
            startNavigation = { it.navigateToSettings() },
        )
    }

    // endregion

    // region en-US tablet screenshots

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h1000dp-320dpi")
    fun givenEnglishLocale_whenCapturingTabletApps_thenRecordsTenInchStoreScreenshot() {
        captureTablet(
            localeDir = "en-US",
            fileName = "1",
            chinese = false,
            startNavigation = {
                it.navigateToAppDetail(
                    packageName = FastlaneStoreFixtures.FEATURED_PACKAGE,
                    tab = AppDetailTabs.Service.routeName,
                )
            },
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h1000dp-320dpi")
    fun givenEnglishLocale_whenCapturingTabletHistory_thenRecordsTenInchStoreScreenshot() {
        captureTablet(
            localeDir = "en-US",
            fileName = "2",
            chinese = false,
            startNavigation = {
                it.navigateToHistory()
                it.navigateToHistoryOperation(1L)
            },
        )
    }

    // endregion

    private fun seed(chinese: Boolean) {
        Locale.setDefault(if (chinese) Locale.SIMPLIFIED_CHINESE else Locale.US)
        val historyToday = LocalDate.now(FastlaneStoreFixtures.displayZone)
        val wakeToday = LocalDate.now()
        deviceUsers.sendUsers(FastlaneStoreFixtures.deviceUsers())
        installedApps.sendApps(FastlaneStoreFixtures.apps(chinese))
        componentStatus.sendComponents(UserId.SYSTEM, FastlaneStoreFixtures.components())
        generalRules.sendRules(FastlaneStoreFixtures.rules(chinese))
        componentDetails.sendDetails(FastlaneStoreFixtures.componentDetails(chinese))
        val (operations, entries) = FastlaneStoreFixtures.history(historyToday)
        operationHistory.operations.value = operations
        operationHistory.entries.clear()
        operationHistory.entries.putAll(entries)
        val (findings, verdicts) = FastlaneStoreFixtures.wakeDetection(wakeToday)
        runBlocking {
            userData.setControllerType(ControllerType.IFW)
            userData.setShowServiceInfo(true)
            wakeRepository.saveDetection(
                from = wakeToday.toEpochDay(),
                through = wakeToday.toEpochDay(),
                findings = findings,
                verdicts = verdicts,
                firstKeptDay = wakeToday.minusDays(6).toEpochDay(),
            )
        }
    }

    private fun capturePhone(
        localeDir: String,
        fileName: String,
        chinese: Boolean,
        darkMode: Boolean = false,
        startNavigation: (Navigator) -> Unit = {},
        afterRender: () -> Unit = {},
    ) {
        captureStore(
            outputPath = "../fastlane/metadata/android/$localeDir/images/phoneScreenshots/$fileName.png",
            widthDp = 400f,
            heightDp = 720f,
            chinese = chinese,
            darkMode = darkMode,
            startNavigation = startNavigation,
            afterRender = afterRender,
        )
    }

    private fun captureTablet(
        localeDir: String,
        fileName: String,
        chinese: Boolean,
        darkMode: Boolean = false,
        startNavigation: (Navigator) -> Unit = {},
        afterRender: () -> Unit = {},
    ) {
        captureStore(
            outputPath = "../fastlane/metadata/android/$localeDir/images/tenInchScreenshots/$fileName.png",
            widthDp = 1024f,
            heightDp = 640f,
            chinese = chinese,
            darkMode = darkMode,
            startNavigation = startNavigation,
            afterRender = afterRender,
        )
    }

    @OptIn(ExperimentalCoilApi::class)
    private fun captureStore(
        outputPath: String,
        widthDp: Float,
        heightDp: Float,
        chinese: Boolean,
        darkMode: Boolean,
        startNavigation: (Navigator) -> Unit,
        afterRender: () -> Unit,
    ) {
        seed(chinese)
        composeTestRule.setContent {
            CompositionLocalProvider(
                LocalInspectionMode provides true,
                LocalAsyncImagePreviewHandler provides FastlaneStoreFixtures.imagePreviewHandler(),
            ) {
                DeviceConfigurationOverride(
                    override = DeviceConfigurationOverride.ForcedSize(DpSize(widthDp.dp, heightDp.dp))
                        then DeviceConfigurationOverride.DarkMode(darkMode),
                ) {
                    BlockerTheme(darkTheme = darkMode) {
                        val appState = rememberBlockerAppState(permissionMonitor = permissionMonitor)
                        LaunchedEffect(appState) {
                            startNavigation(Navigator(appState.navigationState))
                        }
                        BlockerApp(
                            appState = appState,
                            windowAdaptiveInfo = WindowAdaptiveInfo(
                                windowSizeClass = BREAKPOINTS_V1.computeWindowSizeClass(
                                    widthDp = widthDp,
                                    heightDp = heightDp,
                                ),
                                windowPosture = Posture(),
                            ),
                        )
                    }
                }
            }
        }
        composeTestRule.waitForIdle()
        afterRender()
        composeTestRule.waitForIdle()

        File(outputPath).parentFile?.mkdirs()
        composeTestRule.onRoot().captureRoboImage(
            filePath = outputPath,
            roborazziOptions = StoreRoborazziOptions,
        )
    }

    private fun tapNavTab(labelRes: Int) {
        val label = composeTestRule.activity.getString(labelRes)
        composeTestRule.onNode(
            hasTestTag("BlockerNavItem") and hasText(label) and hasClickAction(),
        ).performClick()
    }

    private fun waitForText(text: String) {
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodes(hasText(text, substring = true))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }

    private companion object {
        val StoreRoborazziOptions = RoborazziOptions(
            compareOptions = CompareOptions(changeThreshold = 0f),
            recordOptions = RecordOptions(resizeScale = 1.0),
        )
    }
}
