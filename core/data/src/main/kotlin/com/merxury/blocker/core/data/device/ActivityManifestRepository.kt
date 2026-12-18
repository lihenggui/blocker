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

import com.merxury.blocker.core.database.cache.ActivityIntentIndexEntity
import com.merxury.blocker.core.database.cache.ActivityManifestDao
import com.merxury.blocker.core.database.cache.ActivityManifestScanEntity
import com.merxury.blocker.core.database.cache.ActivityManifestWithEntries
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.manifest.ActivityFilterSummary
import com.merxury.blocker.core.model.manifest.ActivityIntentSummary
import com.merxury.blocker.core.model.manifest.ActivityManifestScan
import com.merxury.blocker.core.model.manifest.AndroidManifest
import com.merxury.blocker.core.model.manifest.DeclarationCoverage
import com.merxury.blocker.core.model.manifest.PackageActivityManifest
import com.merxury.blocker.core.model.system.InstalledApkSet
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.model.system.ReadResult
import com.merxury.blocker.core.system.SystemPackageReader
import com.merxury.blocker.core.utils.ManifestParser
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Summary of indexing all installed packages for one user. */
data class UserManifestIndexSummary(
    val indexedCount: Int,
    val skippedCount: Int,
    val partialCount: Int,
    val unavailableCount: Int,
    val failedCount: Int,
)

/**
 * General persistent index of `<activity>` and `<activity-alias>` manifest declarations across
 * base and split APKs.
 */
interface ActivityManifestRepository {
    /**
     * Ensures [app] has an up-to-date cached manifest index matching its live installed APK set
     * and [PARSER_VERSION]. Reuses an existing [DeclarationCoverage.COMPLETE] scan when the APK
     * set stamp matches (including across users), and retries once if the APK set changes mid-scan.
     */
    suspend fun ensureIndexed(app: AppKey, force: Boolean = false): ReadResult<PackageActivityManifest>

    /**
     * Ensures every package installed for [user] has a current manifest index matching its exact
     * live APK set stamp, scanning only packages that are missing, stale, or previously incomplete.
     */
    suspend fun ensureUserIndexed(user: UserId, force: Boolean = false): ReadResult<UserManifestIndexSummary>

    /** Observes indexed activities/aliases of [user] matching [actionMask]. */
    fun observeActivitiesByActionMask(user: UserId, actionMask: Long): Flow<List<ActivityIntentSummary>>

    /**
     * Atomically observes fresh [PackageActivityManifest]s (pairing each scan marker with its
     * complete indexed activity/alias graph) for every package installed for [user] that has at
     * least one entry matching [actionMask].
     */
    fun observePackageManifestsForActionMask(
        user: UserId,
        actionMask: Long,
    ): Flow<Map<String, PackageActivityManifest>>

    /**
     * Atomically reads fresh [PackageActivityManifest]s for [packageNames] installed for [user].
     */
    suspend fun getPackageManifestsForUser(
        user: UserId,
        packageNames: Collection<String>,
    ): Map<String, PackageActivityManifest>

    /**
     * Observes every indexed activity/alias of each package installed for [user] that has at least
     * one entry matching [actionMask], grouped by package name.
     */
    fun observePackageActivitiesForActionMask(
        user: UserId,
        actionMask: Long,
    ): Flow<Map<String, List<ActivityIntentSummary>>>

    /** Observes fresh cached scan markers for packages installed for [user], keyed by package name. */
    fun observeUserScans(user: UserId): Flow<Map<String, ActivityManifestScan>>

    /** Atomically observes the fresh cached scan and indexed entries for [app]. */
    fun observePackageManifest(app: AppKey): Flow<PackageActivityManifest?>

    /** Reads indexed activities/aliases for [packageNames] installed for [user]. */
    suspend fun getPackageActivitiesForUser(
        user: UserId,
        packageNames: Collection<String>,
    ): Map<String, List<ActivityIntentSummary>>

    companion object {
        const val PARSER_VERSION = 1
    }
}

@Singleton
internal class LocalActivityManifestRepository private constructor(
    private val dao: ActivityManifestDao,
    private val reader: SystemPackageReader,
    private val scanner: ActivityManifestScanner,
    private val json: Json,
    private val ioDispatcher: CoroutineDispatcher,
) : ActivityManifestRepository {

    @Inject
    constructor(
        dao: ActivityManifestDao,
        reader: SystemPackageReader,
        json: Json,
        @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    ) : this(
        dao = dao,
        reader = reader,
        scanner = ActivityManifestScanner { file, extras ->
            ManifestParser.parseManifestDeclarations(file, extras, ioDispatcher)
        },
        json = json,
        ioDispatcher = ioDispatcher,
    )

    internal constructor(
        dao: ActivityManifestDao,
        reader: SystemPackageReader,
        ioDispatcher: CoroutineDispatcher,
        parseApk: suspend (File, List<File>) -> Result<AndroidManifest>,
        json: Json = Json { ignoreUnknownKeys = true },
    ) : this(
        dao = dao,
        reader = reader,
        scanner = ActivityManifestScanner(parseApk),
        json = json,
        ioDispatcher = ioDispatcher,
    )

    private val packageMutexes = ConcurrentHashMap<String, Mutex>()

    private data class IndexOutcome(
        val manifest: PackageActivityManifest,
        val persisted: Boolean,
    )

    override suspend fun ensureIndexed(
        app: AppKey,
        force: Boolean,
    ): ReadResult<PackageActivityManifest> = withContext(ioDispatcher) {
        when (val outcome = indexWithLock(app, force)) {
            is ReadResult.Success -> ReadResult.Success(outcome.value.manifest)
            is ReadResult.Failure -> outcome
        }
    }

    override suspend fun ensureUserIndexed(
        user: UserId,
        force: Boolean,
    ): ReadResult<UserManifestIndexSummary> = withContext(ioDispatcher) {
        val apkSets = when (val result = reader.installedApkSets(user)) {
            is ReadResult.Success -> result.value
            is ReadResult.Failure -> return@withContext result
        }
        val existingManifests = dao.getManifestsForUser(
            userId = user.value,
            parserVersion = ActivityManifestRepository.PARSER_VERSION,
        ).associateBy { it.scan.packageName }

        var indexed = 0
        var skipped = 0
        var partial = 0
        var unavailable = 0
        var failed = 0

        for ((packageName, apkSet) in apkSets.entries.sortedBy { it.key }) {
            val cached = existingManifests[packageName]
            if (
                !force &&
                apkSet != null &&
                cached != null &&
                cached.scan.matches(apkSet, apkSet.apkSetStamp()) &&
                cached.scan.coverage == DeclarationCoverage.COMPLETE &&
                cached.entries.all { it.toModelOrNull() != null }
            ) {
                skipped++
                continue
            }
            when (val result = indexWithLock(AppKey(packageName, user), force = force)) {
                is ReadResult.Success -> {
                    if (!result.value.persisted) {
                        failed++
                    } else {
                        indexed++
                        when (result.value.manifest.scan.coverage) {
                            DeclarationCoverage.COMPLETE -> Unit
                            DeclarationCoverage.PARTIAL -> partial++
                            DeclarationCoverage.UNAVAILABLE -> unavailable++
                        }
                    }
                }

                is ReadResult.Failure -> {
                    if (result.reason is ReadFailure.UserNotReachable) {
                        return@withContext result
                    }
                    failed++
                }
            }
        }

        ReadResult.Success(
            UserManifestIndexSummary(
                indexedCount = indexed,
                skippedCount = skipped,
                partialCount = partial,
                unavailableCount = unavailable,
                failedCount = failed,
            ),
        )
    }

    private suspend fun indexWithLock(
        app: AppKey,
        force: Boolean,
    ): ReadResult<IndexOutcome> {
        val mutex = packageMutexes.computeIfAbsent(app.packageName) { Mutex() }
        return mutex.withLock {
            indexLocked(app, force)
        }
    }

    override fun observeActivitiesByActionMask(
        user: UserId,
        actionMask: Long,
    ): Flow<List<ActivityIntentSummary>> = dao.observeActivitiesByActionMask(
        userId = user.value,
        actionMask = actionMask,
        parserVersion = ActivityManifestRepository.PARSER_VERSION,
    ).map { rows -> rows.mapNotNull { it.toModelOrNull() } }

    override fun observePackageManifestsForActionMask(
        user: UserId,
        actionMask: Long,
    ): Flow<Map<String, PackageActivityManifest>> = dao.observePackageManifestsForActionMask(
        userId = user.value,
        actionMask = actionMask,
        parserVersion = ActivityManifestRepository.PARSER_VERSION,
    ).map { projections ->
        projections.associate { it.scan.packageName to it.toObservedModel() }
    }

    override suspend fun getPackageManifestsForUser(
        user: UserId,
        packageNames: Collection<String>,
    ): Map<String, PackageActivityManifest> = withContext(ioDispatcher) {
        if (packageNames.isEmpty()) return@withContext emptyMap()
        dao.getPackageManifestsForUser(
            userId = user.value,
            packageNames = packageNames,
            parserVersion = ActivityManifestRepository.PARSER_VERSION,
        ).associate { it.scan.packageName to it.toObservedModel() }
    }

    override fun observePackageActivitiesForActionMask(
        user: UserId,
        actionMask: Long,
    ): Flow<Map<String, List<ActivityIntentSummary>>> = dao.observePackageActivitiesForActionMask(
        userId = user.value,
        actionMask = actionMask,
        parserVersion = ActivityManifestRepository.PARSER_VERSION,
    ).map { rows ->
        rows.mapNotNull { it.toModelOrNull() }.groupBy { it.id.packageName }
    }

    override fun observeUserScans(user: UserId): Flow<Map<String, ActivityManifestScan>> = dao.observeScansForUser(
        userId = user.value,
        parserVersion = ActivityManifestRepository.PARSER_VERSION,
    ).map { scans ->
        scans.associate { it.packageName to it.toModel() }
    }

    override fun observePackageManifest(app: AppKey): Flow<PackageActivityManifest?> = dao.observePackageManifest(
        packageName = app.packageName,
        userId = app.userId.value,
        parserVersion = ActivityManifestRepository.PARSER_VERSION,
    ).map { projection ->
        projection?.toObservedModel()
    }

    override suspend fun getPackageActivitiesForUser(
        user: UserId,
        packageNames: Collection<String>,
    ): Map<String, List<ActivityIntentSummary>> = withContext(ioDispatcher) {
        if (packageNames.isEmpty()) return@withContext emptyMap()
        dao.getPackageActivitiesForUser(
            userId = user.value,
            packageNames = packageNames,
            parserVersion = ActivityManifestRepository.PARSER_VERSION,
        ).mapNotNull { it.toModelOrNull() }.groupBy { it.id.packageName }
    }

    private suspend fun indexLocked(
        app: AppKey,
        force: Boolean,
    ): ReadResult<IndexOutcome> {
        val initialSet = when (val result = reader.installedApkSet(app)) {
            is ReadResult.Success -> result.value
            is ReadResult.Failure -> return result
        }
        val initialStamp = initialSet.apkSetStamp()
        if (!force) {
            tryReuseCompleteCache(app, initialSet, initialStamp)?.let {
                return ReadResult.Success(it)
            }
        }

        val firstOutcome = when (val attempt = scanOnce(app, initialSet)) {
            is ReadResult.Success -> attempt.value
            is ReadResult.Failure -> return attempt
        }

        // Verify the live APK set did not change during the scan (even if old files remained
        // readable) and retry once if a concurrent package update occurred.
        val afterFirstSet = when (val check = reader.installedApkSet(app)) {
            is ReadResult.Success -> check.value
            is ReadResult.Failure -> return check
        }
        val afterFirstStamp = afterFirstSet.apkSetStamp()

        val finalManifest = if (afterFirstStamp != initialStamp) {
            if (!force) {
                tryReuseCompleteCache(app, afterFirstSet, afterFirstStamp)?.let {
                    return ReadResult.Success(it)
                }
            }
            val retryOutcome = when (val retry = scanOnce(app, afterFirstSet)) {
                is ReadResult.Success -> retry.value
                is ReadResult.Failure -> return retry
            }
            val afterRetrySet = when (val check = reader.installedApkSet(app)) {
                is ReadResult.Success -> check.value
                is ReadResult.Failure -> return check
            }
            if (afterRetrySet.apkSetStamp() != afterFirstStamp) {
                // Package kept changing during retry; return an unpersisted UNAVAILABLE result.
                return ReadResult.Success(IndexOutcome(unavailableManifest(afterRetrySet), persisted = false))
            }
            retryOutcome.manifest
        } else {
            firstOutcome.manifest
        }

        val existingForStamp = dao.getManifestByStamp(finalManifest.scan.apkSetStamp)
        val existingValidComplete = existingForStamp != null &&
            existingForStamp.scan.parserVersion == ActivityManifestRepository.PARSER_VERSION &&
            existingForStamp.scan.coverage == DeclarationCoverage.COMPLETE &&
            existingForStamp.entries.all { it.toModelOrNull() != null }
        val existingValidPartial = existingForStamp != null &&
            existingForStamp.scan.parserVersion == ActivityManifestRepository.PARSER_VERSION &&
            existingForStamp.scan.coverage == DeclarationCoverage.PARTIAL &&
            existingForStamp.entries.all { it.toModelOrNull() != null }

        val shouldPreserveExisting = when (finalManifest.scan.coverage) {
            DeclarationCoverage.COMPLETE -> false
            DeclarationCoverage.PARTIAL -> existingValidComplete
            DeclarationCoverage.UNAVAILABLE -> existingValidComplete || existingValidPartial
        }

        val persisted = if (shouldPreserveExisting) {
            // Keep the stronger shared scan intact AND update this user's link so it never stays
            // pinned to an obsolete stamp.
            dao.linkUserToExistingScan(
                userId = app.userId.value,
                packageName = app.packageName,
                apkSetStamp = finalManifest.scan.apkSetStamp,
            )?.linked == true
        } else {
            dao.replacePackageManifest(
                userId = app.userId.value,
                scan = finalManifest.scan.toEntity(),
                entries = finalManifest.activities.map { it.toEntity(finalManifest.scan.apkSetStamp) },
            )
        }
        return ReadResult.Success(IndexOutcome(finalManifest, persisted))
    }

    private suspend fun tryReuseCompleteCache(
        app: AppKey,
        apkSet: InstalledApkSet,
        stamp: String,
    ): IndexOutcome? {
        val existing = dao.getManifestByStamp(stamp) ?: return null
        if (!existing.scan.matches(apkSet, stamp) || existing.scan.coverage != DeclarationCoverage.COMPLETE) {
            return null
        }
        val decoded = existing.entries.mapNotNull { it.toModelOrNull() }
        // Never serve a corrupted cache row as a valid COMPLETE (or negative-cached) result.
        if (decoded.size != existing.entries.size) {
            Timber.w("Corrupt cached manifest entries for %s@%s; rescanning", app.packageName, stamp)
            return null
        }
        val linkedResult = dao.linkUserToExistingScan(app.userId.value, app.packageName, stamp) ?: return null
        val linkedDecoded = linkedResult.manifest.entries.mapNotNull { it.toModelOrNull() }
        if (linkedDecoded.size != linkedResult.manifest.entries.size || linkedResult.manifest.scan.coverage != DeclarationCoverage.COMPLETE) {
            return null
        }
        return IndexOutcome(
            manifest = PackageActivityManifest(
                scan = linkedResult.manifest.scan.toModel(),
                activities = linkedDecoded.sortedBy { it.id.className },
            ),
            persisted = linkedResult.linked,
        )
    }

    private suspend fun scanOnce(
        app: AppKey,
        apkSet: InstalledApkSet,
    ): ReadResult<ActivityManifestScanOutcome> {
        val pmActivities = when (val pmResult = reader.activityDeclarations(app)) {
            is ReadResult.Success -> pmResult.value

            is ReadResult.Failure -> when (pmResult.reason) {
                is ReadFailure.PackageNotFound,
                is ReadFailure.UserNotReachable,
                -> return pmResult

                is ReadFailure.ManifestUnreadable,
                is ReadFailure.RulesUnreadable,
                ReadFailure.ChannelUnavailable,
                -> null
            }
        }
        return ReadResult.Success(
            scanner.scan(
                apkSet = apkSet,
                pmActivities = pmActivities,
                parserVersion = ActivityManifestRepository.PARSER_VERSION,
            ),
        )
    }

    private fun unavailableManifest(apkSet: InstalledApkSet): PackageActivityManifest = PackageActivityManifest(
        scan = ActivityManifestScan(
            packageName = apkSet.packageName,
            versionCode = apkSet.versionCode,
            lastUpdateTime = apkSet.lastUpdateTime,
            apkSetStamp = apkSet.apkSetStamp(),
            parserVersion = ActivityManifestRepository.PARSER_VERSION,
            coverage = DeclarationCoverage.UNAVAILABLE,
        ),
        activities = emptyList(),
    )

    private fun ActivityManifestScanEntity.matches(apkSet: InstalledApkSet, stamp: String): Boolean = packageName == apkSet.packageName &&
        versionCode == apkSet.versionCode &&
        lastUpdateTime == apkSet.lastUpdateTime &&
        apkSetStamp == stamp &&
        parserVersion == ActivityManifestRepository.PARSER_VERSION

    private fun ActivityManifestWithEntries.toObservedModel(): PackageActivityManifest {
        val decoded = entries.mapNotNull { it.toModelOrNull() }.sortedBy { it.id.className }
        val scanModel = scan.toModel()
        val effectiveScan = if (decoded.size != entries.size && scanModel.coverage == DeclarationCoverage.COMPLETE) {
            scanModel.copy(coverage = DeclarationCoverage.PARTIAL)
        } else {
            scanModel
        }
        return PackageActivityManifest(scan = effectiveScan, activities = decoded)
    }

    private fun ActivityManifestScanEntity.toModel(): ActivityManifestScan = ActivityManifestScan(
        packageName = packageName,
        versionCode = versionCode,
        lastUpdateTime = lastUpdateTime,
        apkSetStamp = apkSetStamp,
        parserVersion = parserVersion,
        coverage = coverage,
    )

    private fun ActivityManifestScan.toEntity(): ActivityManifestScanEntity = ActivityManifestScanEntity(
        apkSetStamp = apkSetStamp,
        packageName = packageName,
        versionCode = versionCode,
        lastUpdateTime = lastUpdateTime,
        parserVersion = parserVersion,
        coverage = coverage,
    )

    private fun ActivityIntentSummary.toEntity(apkSetStamp: String): ActivityIntentIndexEntity = ActivityIntentIndexEntity(
        apkSetStamp = apkSetStamp,
        packageName = id.packageName,
        className = id.className,
        targetActivity = targetActivity?.className,
        exported = exported,
        enabledInManifest = enabledInManifest,
        permission = permission,
        actionMask = actionMask,
        categoryMask = categoryMask,
        filterSummaryJson = json.encodeToString(filters),
        hasShortcutMetadata = hasShortcutMetadata,
        hasChooserTargetService = hasChooserTargetService,
        coverage = coverage,
    )

    private fun ActivityIntentIndexEntity.toModelOrNull(): ActivityIntentSummary? {
        val id = ComponentId.resolve(packageName, className) ?: return null
        val target = targetActivity?.let { ComponentId.resolve(packageName, it) ?: return null }
        val filters = try {
            json.decodeFromString<List<ActivityFilterSummary>>(filterSummaryJson)
        } catch (e: Exception) {
            Timber.e(e, "Failed to decode filter summary JSON for %s", id)
            return null
        }
        return ActivityIntentSummary(
            id = id,
            targetActivity = target,
            exported = exported,
            enabledInManifest = enabledInManifest,
            permission = permission,
            actionMask = actionMask,
            categoryMask = categoryMask,
            filters = filters,
            hasShortcutMetadata = hasShortcutMetadata,
            hasChooserTargetService = hasChooserTargetService,
            coverage = coverage,
        )
    }
}
