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

package com.merxury.blocker.core.model.manifest

import com.merxury.blocker.core.model.component.ComponentId
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * How completely an app's manifest activity/alias declarations were read and reconciled against
 * PackageManager.
 */
enum class DeclarationCoverage {
    /** Base and all required split manifests parsed cleanly and reconciled against PM. */
    COMPLETE,

    /** Some declarations were parsed, but split read errors or PM reconciliation gaps remain. */
    PARTIAL,

    /** Base APK manifest could not be read or did not match the installed package. */
    UNAVAILABLE,
}

/**
 * Bitmask constants for common standard Activity actions, used for fast SQLite candidate lookup
 * before deserializing per-filter summaries.
 */
object ActivityActionMask {
    const val MAIN: Long = 1L shl 0
    const val SEND: Long = 1L shl 1
    const val SEND_MULTIPLE: Long = 1L shl 2
    const val VIEW: Long = 1L shl 3
    const val PROCESS_TEXT: Long = 1L shl 4
    const val PICK: Long = 1L shl 5
    const val GET_CONTENT: Long = 1L shl 6
    const val EDIT: Long = 1L shl 7
    const val CHOOSER: Long = 1L shl 8
    const val SENDTO: Long = 1L shl 9
    const val WEB_SEARCH: Long = 1L shl 10
    const val ASSIST: Long = 1L shl 11
    const val SEND_ANY: Long = SEND or SEND_MULTIPLE

    fun fromActions(actions: Iterable<String>): Long {
        var mask = 0L
        for (action in actions) {
            mask = mask or when (action) {
                "android.intent.action.MAIN" -> MAIN
                "android.intent.action.SEND" -> SEND
                "android.intent.action.SEND_MULTIPLE" -> SEND_MULTIPLE
                "android.intent.action.VIEW" -> VIEW
                "android.intent.action.PROCESS_TEXT" -> PROCESS_TEXT
                "android.intent.action.PICK" -> PICK
                "android.intent.action.GET_CONTENT" -> GET_CONTENT
                "android.intent.action.EDIT" -> EDIT
                "android.intent.action.CHOOSER" -> CHOOSER
                "android.intent.action.SENDTO" -> SENDTO
                "android.intent.action.WEB_SEARCH" -> WEB_SEARCH
                "android.intent.action.ASSIST" -> ASSIST
                else -> 0L
            }
        }
        return mask
    }
}

/** Bitmask constants for common standard Activity categories. */
object ActivityCategoryMask {
    const val DEFAULT: Long = 1L shl 0
    const val LAUNCHER: Long = 1L shl 1
    const val LEANBACK_LAUNCHER: Long = 1L shl 2
    const val BROWSABLE: Long = 1L shl 3
    const val APP_BROWSER: Long = 1L shl 4
    const val HOME: Long = 1L shl 5
    const val OPENABLE: Long = 1L shl 6
    const val ALTERNATIVE: Long = 1L shl 7
    const val SELECTED_ALTERNATIVE: Long = 1L shl 8

    fun fromCategories(categories: Iterable<String>): Long {
        var mask = 0L
        for (category in categories) {
            mask = mask or when (category) {
                "android.intent.category.DEFAULT" -> DEFAULT
                "android.intent.category.LAUNCHER" -> LAUNCHER
                "android.intent.category.LEANBACK_LAUNCHER" -> LEANBACK_LAUNCHER
                "android.intent.category.BROWSABLE" -> BROWSABLE
                "android.intent.category.APP_BROWSER" -> APP_BROWSER
                "android.intent.category.HOME" -> HOME
                "android.intent.category.OPENABLE" -> OPENABLE
                "android.intent.category.ALTERNATIVE" -> ALTERNATIVE
                "android.intent.category.SELECTED_ALTERNATIVE" -> SELECTED_ALTERNATIVE
                else -> 0L
            }
        }
        return mask
    }
}

/**
 * Compact per-`<intent-filter>` summary preserving filter boundaries (so actions and categories
 * from separate filters are never conflated) while omitting bulky URI host/path lists.
 */
@Serializable
data class ActivityFilterSummary(
    val actions: Set<String> = emptySet(),
    val categories: Set<String> = emptySet(),
    val mimeTypes: Set<String> = emptySet(),
    val schemes: Set<String> = emptySet(),
    val hasMimeGroup: Boolean = false,
    val hasUriConstraints: Boolean = false,
    val autoVerify: Boolean = false,
    val hasUnsupportedAttributes: Boolean = false,
)

/**
 * Indexed manifest summary of one `<activity>` or `<activity-alias>` entry.
 *
 * @property targetActivity resolved target activity ID when this entry is an `<activity-alias>`,
 * or null for a concrete `<activity>`
 */
data class ActivityIntentSummary(
    val id: ComponentId,
    val targetActivity: ComponentId?,
    val exported: Boolean,
    val enabledInManifest: Boolean,
    val permission: String?,
    val actionMask: Long,
    val categoryMask: Long,
    val filters: List<ActivityFilterSummary>,
    val hasShortcutMetadata: Boolean,
    val hasChooserTargetService: Boolean,
    val coverage: DeclarationCoverage,
) {
    val isAlias: Boolean get() = targetActivity != null
}

/** Metadata marker for one package's cached activity manifest scan. */
data class ActivityManifestScan(
    val packageName: String,
    val versionCode: Long,
    val lastUpdateTime: Instant,
    val apkSetStamp: String,
    val parserVersion: Int,
    val coverage: DeclarationCoverage,
)

/** Complete cached scan result for one package, including its indexed activities and aliases. */
data class PackageActivityManifest(
    val scan: ActivityManifestScan,
    val activities: List<ActivityIntentSummary>,
)
