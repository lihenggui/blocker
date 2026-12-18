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

package com.merxury.blocker

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Guards strict separation between the main Blocker APK and the independent Blocker Extension Pack.
 * The main APK must never bundle Xposed/libxposed classes, module metadata, or Xposed manifest tags.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MainApkXposedIsolationTest {
    @Test
    fun givenMainAppClasspath_whenInspectingXposedSymbols_thenContainsZeroXposedArtifacts() {
        val loader = checkNotNull(MainApkXposedIsolationTest::class.java.classLoader)

        assertThat(loader.getResource("META-INF/xposed/module.prop")).isNull()
        assertThat(loader.getResource("META-INF/xposed/java_init.list")).isNull()
        assertThat(runCatching { Class.forName("io.github.libxposed.api.XposedModule", false, loader) }.isFailure).isTrue()
        assertThat(runCatching { Class.forName("io.github.libxposed.service.XposedService", false, loader) }.isFailure).isTrue()
        assertThat(runCatching { Class.forName("li.mercury.blocker.sdkhook.SdkInitHookModule", false, loader) }.isFailure).isTrue()
    }

    @Test
    fun givenMainAppManifest_whenInspectingMetaData_thenContainsNoXposedModuleMarkers() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appInfo = context.packageManager.getApplicationInfo(
            context.packageName,
            PackageManager.GET_META_DATA,
        )
        val metaKeys = appInfo.metaData?.keySet().orEmpty()
        assertThat(metaKeys.none { it.contains("xposed", ignoreCase = true) }).isTrue()
    }
}
