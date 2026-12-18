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

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.manifest.ActivityActionMask
import com.merxury.blocker.core.model.manifest.ActivityCategoryMask
import com.merxury.blocker.core.model.manifest.DeclarationCoverage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ActivityManifestDaoTest : ComponentCacheTestBase() {

    private val manifestDao: ActivityManifestDao = db.activityManifestDao()

    @Test
    fun givenVersionSix_whenReadingExportedSchema_thenIncludesActivityManifestTables() {
        val schema = File("schemas/com.merxury.blocker.core.database.cache.ComponentCacheDatabase/6.json")
        val database = JSONObject(schema.readText()).getJSONObject("database")
        val entities = database.getJSONArray("entities")
        val tables = List(entities.length()) { entities.getJSONObject(it).getString("tableName") }

        assertThat(database.getInt("version")).isEqualTo(6)
        assertThat(tables).containsAtLeast(
            "activity_manifest_scan",
            "user_activity_manifest",
            "activity_intent_index",
        )
    }

    @Test
    fun givenPackageWithZeroIndexedActivities_whenReplacingManifest_thenNegativeCacheIsStored() = runTest {
        install("com.example.empty", userIds = listOf(OWNER))
        val scan = scanEntity("com.example.empty", stamp = "stamp-empty")

        val stored = manifestDao.replacePackageManifest(OWNER, scan, emptyList())

        assertThat(stored).isTrue()
        val loaded = manifestDao.getManifestByStamp("stamp-empty")
        assertThat(loaded?.scan).isEqualTo(scan)
        assertThat(loaded?.entries).isEmpty()
    }

    @Test
    fun givenRemovedPackage_whenReplacingManifest_thenRefusesToResurrectOrphanRows() = runTest {
        install("com.example.gone", userIds = listOf(OWNER))
        dao.deleteApp("com.example.gone", OWNER)

        val scan = scanEntity("com.example.gone", stamp = "stamp-gone")
        val stored = manifestDao.replacePackageManifest(
            OWNER,
            scan,
            listOf(indexEntity("stamp-gone", "com.example.gone", "com.example.gone.Share", actionMask = ActivityActionMask.SEND)),
        )

        assertThat(stored).isFalse()
        assertThat(manifestDao.getManifestByStamp("stamp-gone")).isNull()
    }

    @Test
    fun givenTwoUsersWithDifferentStamps_whenQueryingByUser_thenStrictlyIsolated() = runTest {
        install("com.example.multi", userIds = listOf(OWNER, WORK))
        manifestDao.replacePackageManifest(
            OWNER,
            scanEntity("com.example.multi", stamp = "stamp-owner"),
            listOf(indexEntity("stamp-owner", "com.example.multi", "com.example.multi.OwnerShare", actionMask = ActivityActionMask.SEND)),
        )
        manifestDao.replacePackageManifest(
            WORK,
            scanEntity("com.example.multi", stamp = "stamp-work"),
            listOf(indexEntity("stamp-work", "com.example.multi", "com.example.multi.WorkShare", actionMask = ActivityActionMask.SEND)),
        )

        val ownerActivities = manifestDao.observeActivitiesByActionMask(OWNER, ActivityActionMask.SEND_ANY, 1).first()
        val workActivities = manifestDao.observeActivitiesByActionMask(WORK, ActivityActionMask.SEND_ANY, 1).first()

        assertThat(ownerActivities.map { it.className }).containsExactly("com.example.multi.OwnerShare")
        assertThat(workActivities.map { it.className }).containsExactly("com.example.multi.WorkShare")

        // Removing WORK drops only WORK's stamp while preserving OWNER's scan.
        dao.deleteApp("com.example.multi", WORK)
        assertThat(manifestDao.getManifestByStamp("stamp-work")).isNull()
        assertThat(manifestDao.getManifestByStamp("stamp-owner")).isNotNull()
    }

    @Test
    fun givenShareActivityAndLauncherAlias_whenObservingByActionMask_thenSeparatesExactAndFullPackageGraph() = runTest {
        install("com.example.share", "com.example.other", userIds = listOf(OWNER))
        manifestDao.replacePackageManifest(
            OWNER,
            scanEntity("com.example.share", stamp = "stamp-share"),
            listOf(
                indexEntity(
                    stamp = "stamp-share",
                    packageName = "com.example.share",
                    className = "com.example.share.MainActivity",
                    actionMask = ActivityActionMask.SEND,
                    categoryMask = ActivityCategoryMask.DEFAULT,
                ),
                indexEntity(
                    stamp = "stamp-share",
                    packageName = "com.example.share",
                    className = "com.example.share.LauncherAlias",
                    targetActivity = "com.example.share.MainActivity",
                    actionMask = ActivityActionMask.MAIN,
                    categoryMask = ActivityCategoryMask.LAUNCHER,
                ),
            ),
        )
        manifestDao.replacePackageManifest(
            OWNER,
            scanEntity("com.example.other", stamp = "stamp-other"),
            listOf(
                indexEntity(
                    stamp = "stamp-other",
                    packageName = "com.example.other",
                    className = "com.example.other.MainActivity",
                    actionMask = ActivityActionMask.MAIN,
                    categoryMask = ActivityCategoryMask.LAUNCHER,
                ),
            ),
        )

        val matchedOnly = manifestDao.observeActivitiesByActionMask(
            userId = OWNER,
            actionMask = ActivityActionMask.SEND_ANY,
            parserVersion = 1,
        ).first()
        val fullPackageGraph = manifestDao.observePackageActivitiesForActionMask(
            userId = OWNER,
            actionMask = ActivityActionMask.SEND_ANY,
            parserVersion = 1,
        ).first()

        assertThat(matchedOnly.map { it.className }).containsExactly("com.example.share.MainActivity")
        assertThat(fullPackageGraph.map { it.className }).containsExactly(
            "com.example.share.LauncherAlias",
            "com.example.share.MainActivity",
        )
    }

    @Test
    fun givenStaleScanRevisionOrParserVersion_whenQueryingScansAndActivities_thenExcludesStaleEntries() = runTest {
        install("com.example.app", userIds = listOf(OWNER))
        manifestDao.replacePackageManifest(
            OWNER,
            scanEntity("com.example.app", stamp = "stamp-v1", versionCode = 1, parserVersion = 1),
            listOf(indexEntity("stamp-v1", "com.example.app", "com.example.app.Share", actionMask = ActivityActionMask.SEND)),
        )

        assertThat(manifestDao.observeScansForUser(OWNER, parserVersion = 2).first()).isEmpty()
        assertThat(
            manifestDao.observeActivitiesByActionMask(OWNER, ActivityActionMask.SEND_ANY, parserVersion = 2).first(),
        ).isEmpty()

        // Updating app revision excludes old scan markers AND activity entries.
        dao.upsertApp(app("com.example.app", OWNER, lastUpdateTime = 5_000).copy(versionCode = 2))
        assertThat(manifestDao.observeScansForUser(OWNER, parserVersion = 1).first()).isEmpty()
        assertThat(manifestDao.observePackageManifest("com.example.app", OWNER, parserVersion = 1).first()).isNull()
        assertThat(
            manifestDao.observeActivitiesByActionMask(OWNER, ActivityActionMask.SEND_ANY, parserVersion = 1).first(),
        ).isEmpty()
    }

    @Test
    fun givenSharedStampAcrossUsers_whenRemovedFromOneThenLastUser_thenCascadesOnlyWhenUnused() = runTest {
        install("com.example.shared", userIds = listOf(OWNER, WORK))
        manifestDao.replacePackageManifest(
            OWNER,
            scanEntity("com.example.shared", stamp = "stamp-shared"),
            listOf(indexEntity("stamp-shared", "com.example.shared", "com.example.shared.Share", actionMask = ActivityActionMask.SEND)),
        )
        assertThat(manifestDao.linkUserToExistingScan(WORK, "com.example.shared", "stamp-shared")).isNotNull()

        dao.deleteApp("com.example.shared", WORK)
        assertThat(manifestDao.getManifestByStamp("stamp-shared")?.entries).hasSize(1)

        dao.deleteApp("com.example.shared", OWNER)
        assertThat(manifestDao.getManifestByStamp("stamp-shared")).isNull()
    }

    @Test
    fun givenPackageDeletedDirectly_whenDeletingPackage_thenCascadesActivityManifestEntries() = runTest {
        install("com.example.gone", userIds = listOf(OWNER))
        manifestDao.replacePackageManifest(
            OWNER,
            scanEntity("com.example.gone", stamp = "stamp-gone"),
            listOf(indexEntity("stamp-gone", "com.example.gone", "com.example.gone.Share", actionMask = ActivityActionMask.SEND)),
        )

        dao.deletePackage("com.example.gone")

        assertThat(manifestDao.getManifestByStamp("stamp-gone")).isNull()
    }

    private fun scanEntity(
        packageName: String,
        stamp: String,
        versionCode: Long = 1,
        lastUpdateTime: Long = 2_000,
        parserVersion: Int = 1,
        coverage: DeclarationCoverage = DeclarationCoverage.COMPLETE,
    ) = ActivityManifestScanEntity(
        apkSetStamp = stamp,
        packageName = packageName,
        versionCode = versionCode,
        lastUpdateTime = Instant.fromEpochMilliseconds(lastUpdateTime),
        parserVersion = parserVersion,
        coverage = coverage,
    )

    private fun indexEntity(
        stamp: String,
        packageName: String,
        className: String,
        targetActivity: String? = null,
        actionMask: Long = 0L,
        categoryMask: Long = 0L,
    ) = ActivityIntentIndexEntity(
        apkSetStamp = stamp,
        packageName = packageName,
        className = className,
        targetActivity = targetActivity,
        exported = true,
        enabledInManifest = true,
        permission = null,
        actionMask = actionMask,
        categoryMask = categoryMask,
        filterSummaryJson = "[]",
        hasShortcutMetadata = false,
        hasChooserTargetService = false,
        coverage = DeclarationCoverage.COMPLETE,
    )
}
