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

package li.mercury.blocker.sdkhook

import android.content.pm.ApplicationInfo
import com.merxury.blocker.core.sdkhook.contract.RuntimeApkFile
import com.merxury.blocker.core.sdkhook.contract.computeRuntimeTargetIdentity
import java.io.File

/**
 * Computes the runtime-verifiable target identity from [applicationInfo] via the shared contract
 * function [computeRuntimeTargetIdentity], binding both the target UID (Android profile) and its
 * validated base + split APK files.
 */
internal fun computeRuntimeTargetIdentity(applicationInfo: ApplicationInfo): String? {
    val uid = applicationInfo.uid
    if (uid <= 0) return null
    val base = applicationInfo.sourceDir?.takeIf { it.isNotBlank() } ?: return null
    val splits = applicationInfo.splitSourceDirs
    val rawPaths = buildList {
        add(base)
        if (splits != null) {
            for (split in splits) {
                if (split.isNullOrBlank()) return null
                add(split)
            }
        }
    }
    val seenPaths = hashSetOf<String>()
    val entries = rawPaths.map { path ->
        if (!seenPaths.add(path)) return null
        val file = File(path)
        if (!file.isFile) return null
        val length = file.length()
        val modified = file.lastModified()
        if (length <= 0L || modified <= 0L) return null
        RuntimeApkFile(name = file.name, length = length, lastModified = modified)
    }
    return computeRuntimeTargetIdentity(uid, entries)
}
