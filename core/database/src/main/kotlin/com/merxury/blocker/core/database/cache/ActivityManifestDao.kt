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

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged

private const val USER_FRESH_SCAN_JOIN =
    "FROM app AS a " +
        "JOIN user_activity_manifest AS u ON u.package_name = a.package_name AND u.user_id = a.user_id " +
        "JOIN activity_manifest_scan AS s ON s.apk_set_stamp = u.apk_set_stamp " +
        "WHERE a.user_id = :userId " +
        "AND s.version_code = a.version_code " +
        "AND s.last_update_time = a.last_update_time " +
        "AND s.parser_version = :parserVersion"

/**
 * Reads and writes the cached activity/alias manifest index in [ComponentCacheDatabase].
 *
 * Every user-scoped query joins `app -> user_activity_manifest -> activity_manifest_scan` and
 * enforces `version_code`, `last_update_time`, and `parser_version` freshness so stale or
 * cross-user-mismatched rows are never returned.
 */
@Dao
abstract class ActivityManifestDao {

    /** Atomically reads a scan marker and all of its entries for [apkSetStamp]. */
    @Transaction
    @Query("SELECT * FROM activity_manifest_scan WHERE apk_set_stamp = :apkSetStamp")
    abstract suspend fun getManifestByStamp(apkSetStamp: String): ActivityManifestWithEntries?

    /** Atomically observes the fresh manifest scan and entries for `(packageName, userId)`. */
    fun observePackageManifest(
        packageName: String,
        userId: Int,
        parserVersion: Int,
    ): Flow<ActivityManifestWithEntries?> = queryPackageManifest(packageName, userId, parserVersion).distinctUntilChanged()

    /** Fresh scan markers for apps currently installed for [userId]. */
    fun observeScansForUser(
        userId: Int,
        parserVersion: Int,
    ): Flow<List<ActivityManifestScanEntity>> = queryScansForUser(userId, parserVersion).distinctUntilChanged()

    /** Fresh scan markers for apps currently installed for [userId]. */
    @Query("SELECT s.* $USER_FRESH_SCAN_JOIN ORDER BY s.package_name")
    abstract suspend fun getScansForUser(
        userId: Int,
        parserVersion: Int,
    ): List<ActivityManifestScanEntity>

    /** Atomically reads fresh scan markers and their entries for apps installed for [userId]. */
    @Transaction
    @Query("SELECT s.* $USER_FRESH_SCAN_JOIN ORDER BY s.package_name")
    abstract suspend fun getManifestsForUser(
        userId: Int,
        parserVersion: Int,
    ): List<ActivityManifestWithEntries>

    /**
     * Indexed activities/aliases of apps installed for [userId] whose linked scan matches the
     * installed revision and [parserVersion] and whose `action_mask` intersects [actionMask].
     */
    fun observeActivitiesByActionMask(
        userId: Int,
        actionMask: Long,
        parserVersion: Int,
    ): Flow<List<ActivityIntentIndexEntity>> = queryActivitiesByActionMask(userId, actionMask, parserVersion).distinctUntilChanged()

    /**
     * Atomically observes fresh scan markers together with every indexed activity/alias of each
     * package installed for [userId] that has at least one entry matching [actionMask].
     */
    fun observePackageManifestsForActionMask(
        userId: Int,
        actionMask: Long,
        parserVersion: Int,
    ): Flow<List<ActivityManifestWithEntries>> = queryPackageManifestsForActionMask(userId, actionMask, parserVersion).distinctUntilChanged()

    /**
     * Atomically reads fresh scan markers and entries for [packageNames] installed for [userId].
     */
    suspend fun getPackageManifestsForUser(
        userId: Int,
        packageNames: Collection<String>,
        parserVersion: Int,
    ): List<ActivityManifestWithEntries> = packageNames
        .distinct()
        .chunked(MAX_BOUND_NAMES)
        .flatMap { chunk -> queryPackageManifestsForUser(userId, chunk, parserVersion) }

    /**
     * Every indexed activity/alias of each package installed for [userId] that has at least one
     * activity matching [actionMask], so callers can inspect the full alias graph of those packages
     * without N+1 queries.
     */
    fun observePackageActivitiesForActionMask(
        userId: Int,
        actionMask: Long,
        parserVersion: Int,
    ): Flow<List<ActivityIntentIndexEntity>> = queryPackageActivitiesForActionMask(userId, actionMask, parserVersion).distinctUntilChanged()

    /**
     * Every indexed activity/alias of [packageNames] installed for [userId] whose linked scan
     * matches the installed revision and [parserVersion].
     */
    suspend fun getPackageActivitiesForUser(
        userId: Int,
        packageNames: Collection<String>,
        parserVersion: Int,
    ): List<ActivityIntentIndexEntity> = packageNames
        .distinct()
        .chunked(MAX_BOUND_NAMES)
        .flatMap { chunk -> queryPackageActivitiesForUser(userId, chunk, parserVersion) }

    /**
     * Atomically stores [scan] and [entries] and links `(scan.packageName, userId)` to it.
     *
     * @return false, writing nothing, when `(scan.packageName, userId)` is no longer installed in
     * the `app` table so an in-flight scan cannot resurrect a removed package
     */
    @Transaction
    open suspend fun replacePackageManifest(
        userId: Int,
        scan: ActivityManifestScanEntity,
        entries: List<ActivityIntentIndexEntity>,
    ): Boolean {
        require(entries.all { it.packageName == scan.packageName && it.apkSetStamp == scan.apkSetStamp }) {
            "An activity index entry does not match ${scan.packageName}@${scan.apkSetStamp}"
        }
        if (!isInstalled(scan.packageName, userId)) return false
        upsertScan(scan)
        deleteEntries(scan.apkSetStamp)
        if (entries.isNotEmpty()) {
            upsertEntries(entries)
        }
        upsertUserLink(UserActivityManifestEntity(scan.packageName, userId, scan.apkSetStamp))
        deleteUnreferencedScansForPackage(scan.packageName)
        return true
    }

    /**
     * Links `(packageName, userId)` to an existing cached scan for [apkSetStamp] (cross-user
     * cache reuse) and returns the linked manifest atomically, or null if either the app or scan
     * disappeared concurrently.
     */
    @Transaction
    open suspend fun linkUserToExistingScan(
        userId: Int,
        packageName: String,
        apkSetStamp: String,
    ): LinkedScanResult? {
        val existing = getManifestByStamp(apkSetStamp) ?: return null
        if (existing.scan.packageName != packageName) return null
        val linked = if (isInstalled(packageName, userId)) {
            upsertUserLink(UserActivityManifestEntity(packageName, userId, apkSetStamp))
            deleteUnreferencedScansForPackage(packageName)
            true
        } else {
            false
        }
        return LinkedScanResult(manifest = existing, linked = linked)
    }

    @Query("SELECT EXISTS(SELECT 1 FROM app WHERE package_name = :packageName AND user_id = :userId)")
    protected abstract suspend fun isInstalled(packageName: String, userId: Int): Boolean

    @Transaction
    @Query(
        "SELECT s.* $USER_FRESH_SCAN_JOIN AND a.package_name = :packageName",
    )
    protected abstract fun queryPackageManifest(
        packageName: String,
        userId: Int,
        parserVersion: Int,
    ): Flow<ActivityManifestWithEntries?>

    @Query("SELECT s.* $USER_FRESH_SCAN_JOIN ORDER BY s.package_name")
    protected abstract fun queryScansForUser(
        userId: Int,
        parserVersion: Int,
    ): Flow<List<ActivityManifestScanEntity>>

    @Transaction
    @Query(
        "SELECT s.* $USER_FRESH_SCAN_JOIN " +
            "AND EXISTS (" +
            "SELECT 1 FROM activity_intent_index AS m " +
            "WHERE m.apk_set_stamp = s.apk_set_stamp AND (m.action_mask & :actionMask) != 0" +
            ") " +
            "ORDER BY s.package_name",
    )
    protected abstract fun queryPackageManifestsForActionMask(
        userId: Int,
        actionMask: Long,
        parserVersion: Int,
    ): Flow<List<ActivityManifestWithEntries>>

    @Transaction
    @Query(
        "SELECT s.* $USER_FRESH_SCAN_JOIN " +
            "AND a.package_name IN (:packageNames) " +
            "ORDER BY s.package_name",
    )
    protected abstract suspend fun queryPackageManifestsForUser(
        userId: Int,
        packageNames: List<String>,
        parserVersion: Int,
    ): List<ActivityManifestWithEntries>

    @Query(
        "SELECT i.* FROM app AS a " +
            "JOIN user_activity_manifest AS u ON u.package_name = a.package_name AND u.user_id = a.user_id " +
            "JOIN activity_manifest_scan AS s ON s.apk_set_stamp = u.apk_set_stamp " +
            "JOIN activity_intent_index AS i ON i.apk_set_stamp = s.apk_set_stamp " +
            "WHERE a.user_id = :userId " +
            "AND s.version_code = a.version_code " +
            "AND s.last_update_time = a.last_update_time " +
            "AND s.parser_version = :parserVersion " +
            "AND (i.action_mask & :actionMask) != 0 " +
            "ORDER BY i.package_name, i.class_name",
    )
    protected abstract fun queryActivitiesByActionMask(
        userId: Int,
        actionMask: Long,
        parserVersion: Int,
    ): Flow<List<ActivityIntentIndexEntity>>

    @Query(
        "SELECT i.* FROM app AS a " +
            "JOIN user_activity_manifest AS u ON u.package_name = a.package_name AND u.user_id = a.user_id " +
            "JOIN activity_manifest_scan AS s ON s.apk_set_stamp = u.apk_set_stamp " +
            "JOIN activity_intent_index AS i ON i.apk_set_stamp = s.apk_set_stamp " +
            "WHERE a.user_id = :userId " +
            "AND s.version_code = a.version_code " +
            "AND s.last_update_time = a.last_update_time " +
            "AND s.parser_version = :parserVersion " +
            "AND EXISTS (" +
            "SELECT 1 FROM activity_intent_index AS m " +
            "WHERE m.apk_set_stamp = s.apk_set_stamp AND (m.action_mask & :actionMask) != 0" +
            ") " +
            "ORDER BY i.package_name, i.class_name",
    )
    protected abstract fun queryPackageActivitiesForActionMask(
        userId: Int,
        actionMask: Long,
        parserVersion: Int,
    ): Flow<List<ActivityIntentIndexEntity>>

    @Query(
        "SELECT i.* FROM app AS a " +
            "JOIN user_activity_manifest AS u ON u.package_name = a.package_name AND u.user_id = a.user_id " +
            "JOIN activity_manifest_scan AS s ON s.apk_set_stamp = u.apk_set_stamp " +
            "JOIN activity_intent_index AS i ON i.apk_set_stamp = s.apk_set_stamp " +
            "WHERE a.user_id = :userId " +
            "AND a.package_name IN (:packageNames) " +
            "AND s.version_code = a.version_code " +
            "AND s.last_update_time = a.last_update_time " +
            "AND s.parser_version = :parserVersion " +
            "ORDER BY i.package_name, i.class_name",
    )
    protected abstract suspend fun queryPackageActivitiesForUser(
        userId: Int,
        packageNames: List<String>,
        parserVersion: Int,
    ): List<ActivityIntentIndexEntity>

    @Upsert
    protected abstract suspend fun upsertScan(scan: ActivityManifestScanEntity)

    @Query("DELETE FROM activity_intent_index WHERE apk_set_stamp = :apkSetStamp")
    protected abstract suspend fun deleteEntries(apkSetStamp: String)

    @Upsert
    protected abstract suspend fun upsertEntries(entries: List<ActivityIntentIndexEntity>)

    @Upsert
    protected abstract suspend fun upsertUserLink(link: UserActivityManifestEntity)

    @Query(
        "DELETE FROM activity_manifest_scan WHERE package_name = :packageName " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM user_activity_manifest AS u " +
            "WHERE u.apk_set_stamp = activity_manifest_scan.apk_set_stamp" +
            ")",
    )
    protected abstract suspend fun deleteUnreferencedScansForPackage(packageName: String)
}
