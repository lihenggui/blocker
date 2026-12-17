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

package com.merxury.blocker.core.data.device

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.database.cache.ActivityIntentIndexEntity
import com.merxury.blocker.core.database.cache.ActivityManifestDao
import com.merxury.blocker.core.database.cache.ActivityManifestScanEntity
import com.merxury.blocker.core.database.cache.AppEntity
import com.merxury.blocker.core.database.cache.ComponentCacheDatabase
import com.merxury.blocker.core.database.cache.DeviceUserEntity
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.manifest.ActivityActionMask
import com.merxury.blocker.core.model.manifest.AndroidManifest
import com.merxury.blocker.core.model.manifest.DeclarationCoverage
import com.merxury.blocker.core.model.manifest.IntentFilterData
import com.merxury.blocker.core.model.manifest.ManifestActivity
import com.merxury.blocker.core.model.manifest.ManifestActivityAlias
import com.merxury.blocker.core.model.manifest.ManifestApplication
import com.merxury.blocker.core.model.manifest.ManifestIntentFilter
import com.merxury.blocker.core.model.manifest.ManifestMetaData
import com.merxury.blocker.core.model.system.AppEnabledSetting
import com.merxury.blocker.core.model.system.InstalledApkSet
import com.merxury.blocker.core.model.system.InstalledApkSplit
import com.merxury.blocker.core.model.system.PlatformActivityDeclaration
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.model.system.ReadResult
import com.merxury.blocker.core.model.system.UserKind
import com.merxury.blocker.core.model.system.getOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ActivityManifestRepositoryTest {

    private val scope = TestScope()
    private val dispatcher = StandardTestDispatcher(scope.testScheduler)
    private val db: ComponentCacheDatabase = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext<Context>(),
        ComponentCacheDatabase::class.java,
    ).allowMainThreadQueries().build()
    private val cacheDao = db.componentCacheDao()
    private val manifestDao: ActivityManifestDao = db.activityManifestDao()
    private val system = FakeSystem()
    private val parsedCalls = mutableListOf<Pair<String, List<String>>>()
    private val manifestsByPath = mutableMapOf<String, () -> Result<AndroidManifest>>()

    private val repository = LocalActivityManifestRepository(
        dao = manifestDao,
        reader = system,
        ioDispatcher = dispatcher,
        parseApk = { file, extras ->
            parsedCalls += file.path to extras.map { it.path }
            manifestsByPath[file.path]?.invoke() ?: Result.failure(FileNotFoundException(file.path))
        },
    )

    @After
    fun closeDatabase() = db.close()

    @Test
    fun givenSplitApp_whenEnsuringIndexed_thenParsesOnlyPmReportedSplitWithBaseAssetsAndMarksComplete() = scope.runTest {
        val pkg = "com.example.split"
        val key = AppKey(pkg, OWNER)
        seedInstalledApp(pkg, OWNER, versionCode = 10, lastUpdateTime = 5_000)
        system.apkSets[key] = InstalledApkSet(
            packageName = pkg,
            versionCode = 10,
            lastUpdateTime = Instant.fromEpochMilliseconds(5_000),
            baseApkPath = "/apks/base.apk",
            splits = listOf(
                InstalledApkSplit(name = "feature_share", publicPath = "/apks/split_share.apk"),
                InstalledApkSplit(name = "config.arm64", publicPath = "/apks/split_arm64.apk"),
            ),
        )
        system.activityDeclarations[key] = listOf(
            pmActivity(pkg, "$pkg.Main", splitName = null),
            pmActivity(pkg, "$pkg.Share", splitName = "feature_share"),
        )
        manifestsByPath["/apks/base.apk"] = {
            Result.success(manifest(pkg, versionCode = 10, activities = listOf(launcherActivity(".Main"))))
        }
        manifestsByPath["/apks/split_share.apk"] = {
            Result.success(manifest(pkg, versionCode = 10, activities = listOf(sendActivity(".Share"))))
        }
        manifestsByPath["/apks/split_arm64.apk"] = {
            Result.failure(AssertionError("Config split should not have been parsed"))
        }

        val result = repository.ensureIndexed(key).getOrNull()!!

        assertThat(result.scan.coverage).isEqualTo(DeclarationCoverage.COMPLETE)
        assertThat(parsedCalls).containsExactly(
            "/apks/base.apk" to emptyList<String>(),
            "/apks/split_share.apk" to listOf("/apks/base.apk"),
        ).inOrder()
        assertThat(result.activities.map { it.id.className }).containsExactly("$pkg.Main", "$pkg.Share")
    }

    @Test
    fun givenUnresolvedPmSplitName_whenEnsuringIndexed_thenExpandsSplitsAndMarksPartial() = scope.runTest {
        val pkg = "com.example.unmatched"
        val key = AppKey(pkg, OWNER)
        seedInstalledApp(pkg, OWNER)
        system.apkSets[key] = InstalledApkSet(
            packageName = pkg,
            versionCode = 1,
            lastUpdateTime = Instant.fromEpochMilliseconds(2_000),
            baseApkPath = "/apks/base.apk",
            splits = listOf(InstalledApkSplit(name = "other_split", publicPath = "/apks/other.apk")),
        )
        system.activityDeclarations[key] = listOf(
            pmActivity(pkg, "$pkg.Share", splitName = "missing_feature"),
        )
        manifestsByPath["/apks/base.apk"] = {
            Result.success(manifest(pkg, activities = listOf(sendActivity(".Share"))))
        }
        manifestsByPath["/apks/other.apk"] = {
            Result.success(manifest(pkg))
        }

        val result = repository.ensureIndexed(key).getOrNull()!!

        assertThat(parsedCalls.map { it.first }).containsExactly("/apks/base.apk", "/apks/other.apk")
        assertThat(result.scan.coverage).isEqualTo(DeclarationCoverage.PARTIAL)
    }

    @Test
    fun givenExtraXmlActivityAbsentFromPm_whenEnsuringIndexed_thenMarksPartial() = scope.runTest {
        val pkg = "com.example.extra"
        val key = AppKey(pkg, OWNER)
        seedInstalledApp(pkg, OWNER)
        system.apkSets[key] = InstalledApkSet(pkg, 1, Instant.fromEpochMilliseconds(2_000), "/apks/extra.apk")
        system.activityDeclarations[key] = emptyList()
        manifestsByPath["/apks/extra.apk"] = {
            Result.success(manifest(pkg, activities = listOf(sendActivity(".Ghost"))))
        }

        val result = repository.ensureIndexed(key).getOrNull()!!

        assertThat(result.scan.coverage).isEqualTo(DeclarationCoverage.PARTIAL)
        assertThat(result.activities.single().coverage).isEqualTo(DeclarationCoverage.PARTIAL)
    }

    @Test
    fun givenVersionSkewInBaseApk_whenEnsuringIndexed_thenRejectsAsUnavailable() = scope.runTest {
        val pkg = "com.example.skew"
        val key = AppKey(pkg, OWNER)
        seedInstalledApp(pkg, OWNER, versionCode = 2)
        system.apkSets[key] = InstalledApkSet(pkg, 2, Instant.fromEpochMilliseconds(2_000), "/apks/old.apk")
        system.activityDeclarations[key] = listOf(pmActivity(pkg, "$pkg.Share"))
        manifestsByPath["/apks/old.apk"] = {
            Result.success(manifest(pkg, versionCode = 1, activities = listOf(sendActivity(".Share"))))
        }

        val result = repository.ensureIndexed(key).getOrNull()!!

        assertThat(result.scan.coverage).isEqualTo(DeclarationCoverage.UNAVAILABLE)
        assertThat(result.activities).isEmpty()
    }

    @Test
    fun givenMidScanUpdateLeavingOldApkReadable_whenEnsuringIndexed_thenPostScanCheckRetriesOnce() = scope.runTest {
        val pkg = "com.example.race"
        val key = AppKey(pkg, OWNER)
        seedInstalledApp(pkg, OWNER, versionCode = 1, lastUpdateTime = 1_000)
        system.apkSets[key] = InstalledApkSet(pkg, 1, Instant.fromEpochMilliseconds(1_000), "/apks/v1.apk")
        system.activityDeclarations[key] = listOf(pmActivity(pkg, "$pkg.Share"))
        manifestsByPath["/apks/v1.apk"] = {
            // Package updates to v2 while v1.apk stays readable!
            system.apkSets[key] = InstalledApkSet(pkg, 2, Instant.fromEpochMilliseconds(9_000), "/apks/v2.apk")
            Result.success(manifest(pkg, versionCode = 1, activities = listOf(sendActivity(".Share"))))
        }
        manifestsByPath["/apks/v2.apk"] = {
            Result.success(manifest(pkg, versionCode = 2, activities = listOf(sendActivity(".Share"))))
        }

        val result = repository.ensureIndexed(key).getOrNull()!!

        assertThat(result.scan.versionCode).isEqualTo(2)
        assertThat(result.scan.coverage).isEqualTo(DeclarationCoverage.COMPLETE)
        assertThat(parsedCalls.map { it.first }).containsExactly("/apks/v1.apk", "/apks/v2.apk").inOrder()
    }

    @Test
    fun givenDanglingAliasAndPmTargetMismatch_whenScanning_thenMarksPartialAndPreservesPmTarget() = scope.runTest {
        val pkg = "com.example.aliasgraph"
        val key = AppKey(pkg, OWNER)
        seedInstalledApp(pkg, OWNER)
        system.apkSets[key] = InstalledApkSet(pkg, 1, Instant.fromEpochMilliseconds(2_000), "/apks/ag.apk")
        system.activityDeclarations[key] = listOf(
            pmActivity(pkg, "$pkg.TargetA", exported = false),
            pmActivity(pkg, "$pkg.TargetB", exported = false),
            pmActivity(pkg, "$pkg.ShareAlias", target = "$pkg.TargetB"),
        )
        manifestsByPath["/apks/ag.apk"] = {
            Result.success(
                manifest(
                    pkg,
                    activities = listOf(
                        ManifestActivity(name = ".TargetA"),
                        ManifestActivity(name = ".TargetB"),
                    ),
                    aliases = listOf(
                        ManifestActivityAlias(
                            name = ".ShareAlias",
                            targetActivity = ".TargetA",
                            exported = true,
                            intentFilters = listOf(
                                ManifestIntentFilter(actions = listOf("android.intent.action.SEND")),
                            ),
                        ),
                    ),
                ),
            )
        }

        val result = repository.ensureIndexed(key).getOrNull()!!

        assertThat(result.scan.coverage).isEqualTo(DeclarationCoverage.PARTIAL)
        assertThat(result.activities.map { it.id.className }).containsAtLeast("$pkg.TargetB", "$pkg.ShareAlias")
        val alias = result.activities.first { it.id.className == "$pkg.ShareAlias" }
        assertThat(alias.targetActivity).isEqualTo(ComponentId(pkg, "$pkg.TargetB"))
    }

    @Test
    fun givenDuplicateActivityDeclaration_whenScanning_thenMarksPartial() = scope.runTest {
        val pkg = "com.example.dup"
        val key = AppKey(pkg, OWNER)
        seedInstalledApp(pkg, OWNER)
        system.apkSets[key] = InstalledApkSet(pkg, 1, Instant.fromEpochMilliseconds(2_000), "/apks/dup.apk")
        system.activityDeclarations[key] = listOf(pmActivity(pkg, "$pkg.Share"))
        manifestsByPath["/apks/dup.apk"] = {
            Result.success(
                manifest(
                    pkg,
                    activities = listOf(sendActivity(".Share"), launcherActivity(".Share")),
                ),
            )
        }

        val result = repository.ensureIndexed(key).getOrNull()!!

        assertThat(result.scan.coverage).isEqualTo(DeclarationCoverage.PARTIAL)
    }

    @Test
    fun givenTwoUsersWithSameAndDifferentApkSets_whenEnsuringIndexed_thenSharesOrIsolatesStrictly() = scope.runTest {
        val pkg = "com.example.multi"
        val ownerKey = AppKey(pkg, OWNER)
        val workKey = AppKey(pkg, WORK)
        val sharedSet = InstalledApkSet(
            packageName = pkg,
            versionCode = 5,
            lastUpdateTime = Instant.fromEpochMilliseconds(5_000),
            baseApkPath = "/apks/shared/base.apk",
        )
        seedInstalledApp(pkg, OWNER, versionCode = 5, lastUpdateTime = 5_000)
        seedInstalledApp(pkg, WORK, versionCode = 5, lastUpdateTime = 5_000)
        system.apkSets[ownerKey] = sharedSet
        system.apkSets[workKey] = sharedSet
        system.activityDeclarations[ownerKey] = listOf(pmActivity(pkg, "$pkg.OwnerShare"))
        system.activityDeclarations[workKey] = listOf(pmActivity(pkg, "$pkg.OwnerShare"))
        manifestsByPath["/apks/shared/base.apk"] = {
            Result.success(manifest(pkg, versionCode = 5, activities = listOf(sendActivity(".OwnerShare"))))
        }

        repository.ensureIndexed(ownerKey)
        repository.ensureIndexed(workKey)
        assertThat(parsedCalls.map { it.first }).containsExactly("/apks/shared/base.apk")

        // Give WORK a different split with a work-only share activity, keeping versionCode & timestamp identical.
        system.apkSets[workKey] = sharedSet.copy(
            splits = listOf(InstalledApkSplit(name = "work_split", publicPath = "/apks/shared/work_split.apk")),
        )
        system.activityDeclarations[workKey] = listOf(
            pmActivity(pkg, "$pkg.OwnerShare"),
            pmActivity(pkg, "$pkg.WorkOnlyShare", splitName = "work_split"),
        )
        manifestsByPath["/apks/shared/work_split.apk"] = {
            Result.success(manifest(pkg, versionCode = 5, activities = listOf(sendActivity(".WorkOnlyShare"))))
        }

        // Bulk ensureUserIndexed detects the stamp difference for WORK and rescans WORK without contaminating OWNER.
        val summary = repository.ensureUserIndexed(WORK).getOrNull()!!
        assertThat(summary.indexedCount).isEqualTo(1)
        assertThat(summary.skippedCount).isEqualTo(0)

        val ownerActivities = repository.observeActivitiesByActionMask(OWNER, ActivityActionMask.SEND_ANY).first()
        val workActivities = repository.observeActivitiesByActionMask(WORK, ActivityActionMask.SEND_ANY).first()
        assertThat(ownerActivities.map { it.id.className }).containsExactly("$pkg.OwnerShare")
        assertThat(workActivities.map { it.id.className }).containsExactly("$pkg.OwnerShare", "$pkg.WorkOnlyShare")
    }

    @Test
    fun givenCorruptCachedJsonEntry_whenEnsuringIndexed_thenInvalidatesAndRescansInsteadOfReturningNegativeCache() = scope.runTest {
        val pkg = "com.example.corrupt"
        val key = AppKey(pkg, OWNER)
        seedInstalledApp(pkg, OWNER)
        val apkSet = InstalledApkSet(pkg, 1, Instant.fromEpochMilliseconds(2_000), "/apks/corrupt.apk")
        val stamp = apkSet.apkSetStamp()
        system.apkSets[key] = apkSet
        system.activityDeclarations[key] = listOf(pmActivity(pkg, "$pkg.Share"))
        manifestsByPath["/apks/corrupt.apk"] = {
            Result.success(manifest(pkg, activities = listOf(sendActivity(".Share"))))
        }

        // Seed a COMPLETE scan with corrupt filter JSON in Room.
        manifestDao.replacePackageManifest(
            OWNER.value,
            ActivityManifestScanEntity(
                apkSetStamp = stamp,
                packageName = pkg,
                versionCode = 1,
                lastUpdateTime = Instant.fromEpochMilliseconds(2_000),
                parserVersion = ActivityManifestRepository.PARSER_VERSION,
                coverage = DeclarationCoverage.COMPLETE,
            ),
            listOf(
                ActivityIntentIndexEntity(
                    apkSetStamp = stamp,
                    packageName = pkg,
                    className = "$pkg.Share",
                    targetActivity = null,
                    exported = true,
                    enabledInManifest = true,
                    permission = null,
                    actionMask = ActivityActionMask.SEND,
                    categoryMask = 0L,
                    filterSummaryJson = "{not-valid-json",
                    hasShortcutMetadata = false,
                    hasChooserTargetService = false,
                    coverage = DeclarationCoverage.COMPLETE,
                ),
            ),
        )

        val result = repository.ensureIndexed(key).getOrNull()!!

        assertThat(parsedCalls.map { it.first }).containsExactly("/apks/corrupt.apk")
        assertThat(result.scan.coverage).isEqualTo(DeclarationCoverage.COMPLETE)
        assertThat(result.activities.map { it.id.className }).containsExactly("$pkg.Share")
    }

    @Test
    fun givenCorruptCachedJsonEntry_whenEnsuringUserIndexed_thenRepairsInsteadOfSkipping() = scope.runTest {
        val pkg = "com.example.corruptbulk"
        val key = AppKey(pkg, OWNER)
        seedInstalledApp(pkg, OWNER)
        val apkSet = InstalledApkSet(pkg, 1, Instant.fromEpochMilliseconds(2_000), "/apks/cb.apk")
        val stamp = apkSet.apkSetStamp()
        system.apkSets[key] = apkSet
        system.activityDeclarations[key] = listOf(pmActivity(pkg, "$pkg.Share"))
        manifestsByPath["/apks/cb.apk"] = {
            Result.success(manifest(pkg, activities = listOf(sendActivity(".Share"))))
        }
        manifestDao.replacePackageManifest(
            OWNER.value,
            ActivityManifestScanEntity(stamp, pkg, 1, Instant.fromEpochMilliseconds(2_000), 1, DeclarationCoverage.COMPLETE),
            listOf(
                ActivityIntentIndexEntity(
                    stamp, pkg, "$pkg.Share", null, true, true, null,
                    ActivityActionMask.SEND, 0L, "{broken", false, false, DeclarationCoverage.COMPLETE,
                ),
            ),
        )

        val summary = repository.ensureUserIndexed(OWNER).getOrNull()!!

        assertThat(summary.indexedCount).isEqualTo(1)
        assertThat(summary.skippedCount).isEqualTo(0)
        assertThat(repository.observeActivitiesByActionMask(OWNER, ActivityActionMask.SEND_ANY).first().map { it.id.className })
            .containsExactly("$pkg.Share")
    }

    @Test
    fun givenSharedCompleteScan_whenForcedRefreshDegradesOrPreserves_thenKeepsCompleteAndUpdatesUserLink() = scope.runTest {
        val pkg = "com.example.sharedpreserve"
        val ownerKey = AppKey(pkg, OWNER)
        val workKey = AppKey(pkg, WORK)
        val stampA = InstalledApkSet(pkg, 1, Instant.fromEpochMilliseconds(2_000), "/apks/a.apk")
        val stampB = InstalledApkSet(
            pkg,
            1,
            Instant.fromEpochMilliseconds(2_000),
            "/apks/b.apk",
            splits = listOf(InstalledApkSplit("s1", "/apks/b_s1.apk")),
        )
        seedInstalledApp(pkg, OWNER)
        seedInstalledApp(pkg, WORK)
        system.apkSets[ownerKey] = stampB
        system.apkSets[workKey] = stampA
        system.activityDeclarations[ownerKey] = listOf(
            pmActivity(pkg, "$pkg.Main"),
            pmActivity(pkg, "$pkg.ShareB", splitName = "s1"),
        )
        system.activityDeclarations[workKey] = listOf(pmActivity(pkg, "$pkg.ShareA"))
        manifestsByPath["/apks/a.apk"] = { Result.success(manifest(pkg, activities = listOf(sendActivity(".ShareA")))) }
        manifestsByPath["/apks/b.apk"] = { Result.success(manifest(pkg, activities = listOf(launcherActivity(".Main")))) }
        manifestsByPath["/apks/b_s1.apk"] = { Result.success(manifest(pkg, activities = listOf(sendActivity(".ShareB")))) }

        repository.ensureIndexed(ownerKey)
        repository.ensureIndexed(workKey)

        // WORK switches to stamp B, forced refresh hits transient split failure -> PARTIAL.
        system.apkSets[workKey] = stampB
        system.activityDeclarations[workKey] = system.activityDeclarations.getValue(ownerKey)
        manifestsByPath["/apks/b_s1.apk"] = { Result.failure(IOException("transient")) }
        repository.ensureIndexed(workKey, force = true)

        // OWNER's COMPLETE scan for stamp B is preserved AND WORK is now linked to stamp B (no longer obsolete A).
        assertThat(repository.observePackageManifest(ownerKey).first()!!.scan.coverage)
            .isEqualTo(DeclarationCoverage.COMPLETE)
        assertThat(repository.observeActivitiesByActionMask(workKey.userId, ActivityActionMask.SEND_ANY).first().map { it.id.className })
            .containsExactly("$pkg.ShareB")
    }

    @Test
    fun givenAppMissingFromRoomTable_whenEnsuringUserIndexed_thenCountsAsFailedInsteadOfIndexed() = scope.runTest {
        val pkg = "com.example.notincache"
        val key = AppKey(pkg, OWNER)
        // Installed in live PM, but NOT yet synced into Room `app` table.
        system.install(installedApp(pkg, OWNER))
        system.apkSets[key] = InstalledApkSet(pkg, 1, Instant.fromEpochMilliseconds(2_000), "/apks/nc.apk")
        system.activityDeclarations[key] = listOf(pmActivity(pkg, "$pkg.Share"))
        manifestsByPath["/apks/nc.apk"] = { Result.success(manifest(pkg, activities = listOf(sendActivity(".Share")))) }

        val summary = repository.ensureUserIndexed(OWNER).getOrNull()!!

        assertThat(summary.indexedCount).isEqualTo(0)
        assertThat(summary.failedCount).isEqualTo(1)
    }

    @Test
    fun givenZeroIndexedActivities_whenEnsuringIndexed_thenNegativeCachePreventsReparse() = scope.runTest {
        val pkg = "com.example.plain"
        val key = AppKey(pkg, OWNER)
        seedInstalledApp(pkg, OWNER)
        system.apkSets[key] = InstalledApkSet(pkg, 1, Instant.fromEpochMilliseconds(2_000), "/apks/plain.apk")
        system.activityDeclarations[key] = listOf(pmActivity(pkg, "$pkg.InternalOnly", exported = false))
        manifestsByPath["/apks/plain.apk"] = {
            Result.success(manifest(pkg, activities = listOf(ManifestActivity(name = ".InternalOnly"))))
        }

        val first = repository.ensureIndexed(key).getOrNull()!!
        val second = repository.ensureIndexed(key).getOrNull()!!

        assertThat(first.scan.coverage).isEqualTo(DeclarationCoverage.COMPLETE)
        assertThat(first.activities).isEmpty()
        assertThat(second).isEqualTo(first)
        assertThat(parsedCalls.map { it.first }).containsExactly("/apks/plain.apk")
    }

    @Test
    fun givenPackageMismatchInBaseApk_whenEnsuringIndexed_thenMarksUnavailableAndPreservesValidCache() = scope.runTest {
        val pkg = "com.example.good"
        val key = AppKey(pkg, OWNER)
        seedInstalledApp(pkg, OWNER)
        system.apkSets[key] = InstalledApkSet(pkg, 1, Instant.fromEpochMilliseconds(2_000), "/apks/good.apk")
        system.activityDeclarations[key] = listOf(pmActivity(pkg, "$pkg.Share"))
        manifestsByPath["/apks/good.apk"] = {
            Result.success(manifest(pkg, activities = listOf(sendActivity(".Share"))))
        }
        assertThat(repository.ensureIndexed(key).getOrNull()!!.scan.coverage).isEqualTo(DeclarationCoverage.COMPLETE)

        manifestsByPath["/apks/good.apk"] = {
            Result.success(manifest("com.other.wrong"))
        }
        val forced = repository.ensureIndexed(key, force = true).getOrNull()!!
        assertThat(forced.scan.coverage).isEqualTo(DeclarationCoverage.UNAVAILABLE)

        val cached = repository.observePackageManifest(key).first()!!
        assertThat(cached.scan.coverage).isEqualTo(DeclarationCoverage.COMPLETE)
        assertThat(cached.activities).hasSize(1)
    }

    @Test
    fun givenMissingPackage_whenEnsuringIndexed_thenPropagatesPackageNotFound() = scope.runTest {
        val key = AppKey("com.example.missing", OWNER)
        assertThat(repository.ensureIndexed(key))
            .isEqualTo(ReadResult.Failure(ReadFailure.PackageNotFound(key)))
    }

    @Test
    fun givenMixedPublicMissingAndFallbackIoError_whenScanning_thenSetsAnyMissingFileTrue() = scope.runTest {
        val pkg = "com.example.mixed"
        val scanner = ActivityManifestScanner { file, _ ->
            when (file.path) {
                "/apks/base.apk" -> Result.success(manifest(pkg, activities = listOf(launcherActivity(".Main"))))
                "/apks/pub_split.apk" -> Result.failure(FileNotFoundException("gone"))
                else -> Result.failure(IOException("io err"))
            }
        }
        val apkSet = InstalledApkSet(
            packageName = pkg,
            versionCode = 1,
            lastUpdateTime = Instant.fromEpochMilliseconds(2_000),
            baseApkPath = "/apks/base.apk",
            splits = listOf(
                InstalledApkSplit(
                    name = "feature_share",
                    publicPath = "/apks/pub_split.apk",
                    fallbackPath = "/apks/src_split.apk",
                ),
            ),
        )
        val outcome = scanner.scan(
            apkSet = apkSet,
            pmActivities = listOf(
                pmActivity(pkg, "$pkg.Main"),
                pmActivity(pkg, "$pkg.Share", splitName = "feature_share"),
            ),
            parserVersion = 1,
        )

        assertThat(outcome.anyMissingFile).isTrue()
        assertThat(outcome.manifest.scan.coverage).isEqualTo(DeclarationCoverage.PARTIAL)
    }

    private suspend fun seedInstalledApp(
        packageName: String,
        user: UserId,
        versionCode: Long = 1,
        lastUpdateTime: Long = 2_000,
    ) {
        cacheDao.upsertUser(
            DeviceUserEntity(
                userId = user.value,
                name = "User ${user.value}",
                kind = if (user == OWNER) UserKind.OWNER else UserKind.WORK_PROFILE,
                parentId = if (user == OWNER) null else OWNER.value,
                running = true,
            ),
        )
        cacheDao.upsertApp(appEntity(packageName, user.value, versionCode, lastUpdateTime))
        system.install(installedApp(packageName, user, lastUpdateTime = lastUpdateTime).copy(versionCode = versionCode))
    }

    private fun pmActivity(
        pkg: String,
        className: String,
        target: String? = null,
        exported: Boolean = true,
        enabled: Boolean = true,
        splitName: String? = null,
    ) = PlatformActivityDeclaration(
        id = ComponentId(pkg, className),
        targetActivity = target?.let { ComponentId(pkg, it) },
        exported = exported,
        enabledInManifest = enabled,
        permission = null,
        splitName = splitName,
    )

    private fun manifest(
        pkg: String,
        versionCode: Int = 1,
        activities: List<ManifestActivity> = emptyList(),
        aliases: List<ManifestActivityAlias> = emptyList(),
    ) = AndroidManifest(
        packageName = pkg,
        versionCode = versionCode,
        application = ManifestApplication(
            activities = activities,
            activityAliases = aliases,
        ),
    )

    private fun launcherActivity(name: String) = ManifestActivity(
        name = name,
        exported = true,
        intentFilters = listOf(
            ManifestIntentFilter(
                actions = listOf("android.intent.action.MAIN"),
                categories = listOf("android.intent.category.LAUNCHER"),
            ),
        ),
    )

    private fun sendActivity(name: String) = ManifestActivity(
        name = name,
        exported = true,
        intentFilters = listOf(
            ManifestIntentFilter(
                actions = listOf("android.intent.action.SEND"),
                categories = listOf("android.intent.category.DEFAULT"),
                data = listOf(IntentFilterData(mimeType = "text/plain")),
            ),
        ),
    )

    private fun appEntity(
        packageName: String,
        userId: Int,
        versionCode: Long,
        lastUpdateTime: Long,
    ) = AppEntity(
        packageName = packageName,
        userId = userId,
        uid = 10_000,
        label = packageName,
        versionName = "1.0",
        versionCode = versionCode,
        isSystem = false,
        enabled = true,
        enabledSetting = AppEnabledSetting.DEFAULT,
        apkPath = "/apks/$packageName.apk",
        dataDir = null,
        firstInstallTime = Instant.fromEpochMilliseconds(1_000),
        lastUpdateTime = Instant.fromEpochMilliseconds(lastUpdateTime),
        minSdk = 26,
        targetSdk = 35,
    )
}
