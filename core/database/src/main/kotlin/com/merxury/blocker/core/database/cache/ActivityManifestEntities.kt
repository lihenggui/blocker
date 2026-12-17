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

package com.merxury.blocker.core.database.cache

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation
import com.merxury.blocker.core.model.manifest.DeclarationCoverage
import kotlin.time.Instant

/**
 * Scan marker for one installed APK set's cached activity/alias manifest index.
 *
 * Keyed by [apkSetStamp] (which hashes package name, revision, and ordered base+split APK paths)
 * so multiple users with the exact same APK set share one scan without re-parsing, while users
 * with different split sets remain strictly isolated. Supports negative caching when a scanned
 * APK set has zero indexed activities.
 */
@Entity(
    tableName = "activity_manifest_scan",
    indices = [
        Index(value = ["package_name"]),
    ],
)
data class ActivityManifestScanEntity(
    @PrimaryKey
    @ColumnInfo(name = "apk_set_stamp")
    val apkSetStamp: String,
    @ColumnInfo(name = "package_name")
    val packageName: String,
    @ColumnInfo(name = "version_code")
    val versionCode: Long,
    @ColumnInfo(name = "last_update_time")
    val lastUpdateTime: Instant,
    @ColumnInfo(name = "parser_version")
    val parserVersion: Int,
    @ColumnInfo(name = "coverage")
    val coverage: DeclarationCoverage,
)

/**
 * Associates an installed `(package_name, user_id)` app row with the [ActivityManifestScanEntity]
 * matching that user's installed APK set. Cascades away automatically when the app or user is
 * removed.
 */
@Entity(
    tableName = "user_activity_manifest",
    primaryKeys = ["package_name", "user_id"],
    foreignKeys = [
        ForeignKey(
            entity = AppEntity::class,
            parentColumns = ["package_name", "user_id"],
            childColumns = ["package_name", "user_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = ActivityManifestScanEntity::class,
            parentColumns = ["apk_set_stamp"],
            childColumns = ["apk_set_stamp"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["user_id", "package_name"]),
        Index(value = ["apk_set_stamp"]),
    ],
)
data class UserActivityManifestEntity(
    @ColumnInfo(name = "package_name")
    val packageName: String,
    @ColumnInfo(name = "user_id")
    val userId: Int,
    @ColumnInfo(name = "apk_set_stamp")
    val apkSetStamp: String,
)

/**
 * Indexed manifest summary of one `<activity>` or `<activity-alias>` entry belonging to
 * [ActivityManifestScanEntity].
 */
@Entity(
    tableName = "activity_intent_index",
    primaryKeys = ["apk_set_stamp", "class_name"],
    foreignKeys = [
        ForeignKey(
            entity = ActivityManifestScanEntity::class,
            parentColumns = ["apk_set_stamp"],
            childColumns = ["apk_set_stamp"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["apk_set_stamp"]),
        Index(value = ["apk_set_stamp", "target_activity"]),
    ],
)
data class ActivityIntentIndexEntity(
    @ColumnInfo(name = "apk_set_stamp")
    val apkSetStamp: String,
    @ColumnInfo(name = "package_name")
    val packageName: String,
    @ColumnInfo(name = "class_name")
    val className: String,
    @ColumnInfo(name = "target_activity")
    val targetActivity: String?,
    @ColumnInfo(name = "exported")
    val exported: Boolean,
    @ColumnInfo(name = "enabled_in_manifest")
    val enabledInManifest: Boolean,
    @ColumnInfo(name = "permission")
    val permission: String?,
    @ColumnInfo(name = "action_mask")
    val actionMask: Long,
    @ColumnInfo(name = "category_mask")
    val categoryMask: Long,
    @ColumnInfo(name = "filter_summary_json")
    val filterSummaryJson: String,
    @ColumnInfo(name = "has_shortcut_metadata")
    val hasShortcutMetadata: Boolean,
    @ColumnInfo(name = "has_chooser_target_service")
    val hasChooserTargetService: Boolean,
    @ColumnInfo(name = "coverage")
    val coverage: DeclarationCoverage,
)

/** Atomic Room projection pairing a scan marker with all of its indexed activities/aliases. */
data class ActivityManifestWithEntries(
    @Embedded
    val scan: ActivityManifestScanEntity,
    @Relation(
        parentColumn = "apk_set_stamp",
        entityColumn = "apk_set_stamp",
    )
    val entries: List<ActivityIntentIndexEntity>,
)

/** Outcome of linking a user to an existing cached scan marker. */
data class LinkedScanResult(
    val manifest: ActivityManifestWithEntries,
    val linked: Boolean,
)
