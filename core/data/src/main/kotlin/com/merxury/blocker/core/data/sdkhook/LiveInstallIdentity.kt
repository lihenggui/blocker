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

package com.merxury.blocker.core.data.sdkhook

import android.content.pm.PackageManager
import com.merxury.blocker.core.data.device.packageSigners
import com.merxury.blocker.core.data.device.packageSigningFlags
import com.merxury.blocker.core.extension.getVersionCode
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.sdkhook.contract.RuntimeApkFile
import com.merxury.blocker.core.sdkhook.contract.computeRuntimeTargetIdentity
import com.merxury.blocker.core.system.PlatformPackages
import com.merxury.blocker.core.system.UserNotReachableException
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.IOException

/** What identifies the current installation of an app, so a stored choice never outlives it. */
internal data class LiveInstallIdentity(
    val signers: String,
    val firstInstallTimeMs: Long,
    val versionCode: Long,
    val runtimeTargetIdentity: String? = null,
)

internal suspend fun readLiveInstallIdentity(
    packages: PlatformPackages,
    app: AppKey,
): LiveInstallIdentity? = try {
    val info = packages.packageInfo(app.packageName, packageSigningFlags, app.userId)
    val signers = info.packageSigners
    if (signers.isBlank()) {
        null
    } else {
        val installed = info.applicationInfo
        val base = installed?.sourceDir?.takeIf { it.isNotBlank() }
        val runtimeIdentity = if (installed != null && base != null) {
            val paths = listOf(base) + installed.splitSourceDirs.orEmpty().sorted()
            if (paths.size <= 256 && paths.none { it.isBlank() } && paths.distinct().size == paths.size) {
                computeRuntimeTargetIdentity(
                    targetUid = installed.uid,
                    apkFiles = paths.map { path ->
                        val file = File(path)
                        RuntimeApkFile(name = file.name, length = file.length(), lastModified = file.lastModified())
                    },
                )
            } else {
                null
            }
        } else {
            null
        }
        LiveInstallIdentity(
            signers = signers,
            firstInstallTimeMs = info.firstInstallTime,
            versionCode = info.getVersionCode(),
            runtimeTargetIdentity = runtimeIdentity,
        )
    }
} catch (e: CancellationException) {
    throw e
} catch (_: PackageManager.NameNotFoundException) {
    null
} catch (_: UserNotReachableException) {
    null
} catch (_: IOException) {
    null
} catch (_: RuntimeException) {
    null
}
