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

package com.merxury.blocker.core.model.system

import com.merxury.blocker.core.model.component.ComponentId
import java.security.MessageDigest
import kotlin.time.Instant

/**
 * One split APK belonging to an installed package.
 *
 * [publicPath] is preferred (`splitPublicSourceDirs`) with [fallbackPath] (`splitSourceDirs`)
 * tried if the public path differs and cannot be opened.
 */
data class InstalledApkSplit(
    val name: String?,
    val publicPath: String,
    val fallbackPath: String? = null,
)

/**
 * The installed base and split APK paths of a package as reported by PackageManager for a user,
 * together with its revision metadata.
 */
data class InstalledApkSet(
    val packageName: String,
    val versionCode: Long,
    val lastUpdateTime: Instant,
    val baseApkPath: String,
    val baseFallbackPath: String? = null,
    val splits: List<InstalledApkSplit> = emptyList(),
) {
    /**
     * Deterministic stamp over package revision and the ordered APK set, so two users with the
     * exact same installed APK set can safely share static manifest index results.
     */
    fun apkSetStamp(): String {
        val canonical = buildString {
            append(packageName)
            append('\u0000')
            append(versionCode)
            append('\u0000')
            append(lastUpdateTime.toEpochMilliseconds())
            append('\u0000')
            append(baseApkPath)
            append('\u0000')
            append(baseFallbackPath.orEmpty())
            splits
                .sortedWith(compareBy({ it.name.orEmpty() }, { it.publicPath }, { it.fallbackPath.orEmpty() }))
                .forEach { split ->
                    append('\u0000')
                    append(split.name.orEmpty())
                    append('\u0000')
                    append(split.publicPath)
                    append('\u0000')
                    append(split.fallbackPath.orEmpty())
                }
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString(separator = "") { "%02x".format(it) }
    }
}

/**
 * Activity or `<activity-alias>` metadata returned by PackageManager's `GET_ACTIVITIES`, including
 * [splitName] (API 26+) and [targetActivity] for aliases.
 */
data class PlatformActivityDeclaration(
    val id: ComponentId,
    val targetActivity: ComponentId?,
    val exported: Boolean,
    val enabledInManifest: Boolean,
    val permission: String?,
    val splitName: String?,
) {
    val isAlias: Boolean get() = targetActivity != null
}
