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
import android.content.pm.PackageManager
import com.merxury.blocker.core.data.history.OperationRecorder
import com.merxury.blocker.core.data.history.OperationScope
import com.merxury.blocker.core.database.record.PmBlockRecordEntity
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ComponentStatus
import com.merxury.blocker.core.model.component.ControlLayer
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ComponentOutcome
import com.merxury.blocker.core.model.control.ControlEvent
import com.merxury.blocker.core.model.control.ControlFailure
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.control.ControlRequest
import com.merxury.blocker.core.model.control.ControlResult
import com.merxury.blocker.core.model.history.OperationSource
import com.merxury.blocker.core.model.manifest.ActivityActionMask
import com.merxury.blocker.core.model.manifest.PackageActivityManifest
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.share.ProfileAccess
import com.merxury.blocker.core.model.share.ResolutionContext
import com.merxury.blocker.core.model.share.ShareApplyResult
import com.merxury.blocker.core.model.share.ShareChangePlan
import com.merxury.blocker.core.model.share.ShareHideItem
import com.merxury.blocker.core.model.share.SharePackageRevision
import com.merxury.blocker.core.model.share.SharePlanRejection
import com.merxury.blocker.core.model.share.SharePlanRejectionReason
import com.merxury.blocker.core.model.share.ShareProbe
import com.merxury.blocker.core.model.share.ShareRestoreItem
import com.merxury.blocker.core.model.system.DeviceUser
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.model.system.ReadResult
import com.merxury.blocker.core.model.system.ResolvedActivityMatch
import com.merxury.blocker.core.model.system.UserKind
import com.merxury.blocker.core.privileged.PrivilegedChannel
import com.merxury.blocker.core.system.ActivityResolver
import com.merxury.blocker.core.system.PlatformPackages
import com.merxury.blocker.core.system.SystemPackageReader
import com.merxury.blocker.core.utils.currentUserId
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Instant

/** One component matched by one or more fixed [ShareProbe] queries. */
data class ShareProbeHit(
    val match: ResolvedActivityMatch,
    val matchedProbes: Set<ShareProbe>,
)

/** Result of running the fixed share probes for one user at a point in time. */
data class ShareProbeSnapshot(
    val user: UserId,
    val queriedAt: Instant,
    val context: ResolutionContext,
    val attempted: Set<ShareProbe>,
    val failed: Set<ShareProbe>,
    val matchesByComponent: Map<ComponentId, ShareProbeHit>,
    val packageRevisions: Map<String, SharePackageRevision>,
)

/** Database-free view of one persisted Blocker PM block record. */
data class PmBlockRecordSnapshot(
    val key: ComponentKey,
    val previousSetting: PmSetting?,
    val installationStamp: String?,
    val confirmedToken: String?,
    val isConfirmedOrLegacy: Boolean,
)

/**
 * Raw observed evidence bundle for one user, consumed by the pure domain share projector and
 * impact analyzer.
 *
 * [packageManifests] pairs each package's scan marker atomically with its complete indexed
 * activity/alias graph from a single SQLite transaction so projection never mixes generations.
 */
data class ShareUserDataSnapshot(
    val user: UserId,
    val ownUser: UserId,
    val selfPackageName: String,
    val deviceUsers: List<DeviceUser>,
    val channelState: ChannelState,
    val installedApps: Map<String, InstalledApp>,
    val packageManifests: Map<String, PackageActivityManifest>,
    val componentStatuses: Map<ComponentId, ComponentStatus>,
    val pmBlockRecords: Map<ComponentId, PmBlockRecordSnapshot>,
    val installationStamps: Map<String, String?>,
    val probeSnapshot: ShareProbeSnapshot?,
    val lastRefreshUnreachable: Boolean = false,
)

/**
 * Coordinates share-target evidence gathering (static manifest index, fixed PM probes, component
 * status, PM block records, and installation stamps) and guarded PM-only execution.
 */
interface ShareTargetRepository {
    /**
     * Refreshes the installed app cache, static activity manifest index, four fixed standard share
     * probes, and PM settings for discovered share candidate packages in [user].
     */
    suspend fun refresh(user: UserId): ReadResult<ShareProbeSnapshot>

    /** Observes the live raw evidence snapshot for [user]. */
    fun observeSnapshot(user: UserId): Flow<ShareUserDataSnapshot>

    /**
     * Applies [plan] strictly through [ControlLayer.PACKAGE_MANAGER] inside a single
     * [OperationSource.SHARE_CLEANER] operation, re-verifying profile accessibility, live channel
     * identity, live APK set stamp, live manifest impact graph, app availability, live PM state,
     * and restore claim/installation identity under the package lock.
     */
    suspend fun applyChanges(user: UserId, plan: ShareChangePlan): ShareApplyResult
}

/** Derives [ProfileAccess] consistently across observation, refresh, and lock-held write guards. */
fun resolveProfileAccess(
    user: UserId,
    ownUser: UserId,
    users: List<DeviceUser>,
    channelState: ChannelState,
    lastRefreshUnreachable: Boolean = false,
): ProfileAccess {
    if (user != ownUser && channelState !is ChannelState.Ready) {
        return ProfileAccess.UNREACHABLE
    }
    val deviceUser = users.find { it.id == user }
        ?: return if (user == ownUser) ProfileAccess.UNKNOWN else ProfileAccess.UNREACHABLE
    if (!deviceUser.running) return ProfileAccess.STOPPED
    val resolved = when (deviceUser.unlocked) {
        true -> ProfileAccess.AVAILABLE

        false -> ProfileAccess.LOCKED

        null -> if (user == ownUser && deviceUser.kind == UserKind.OWNER) {
            ProfileAccess.AVAILABLE
        } else {
            ProfileAccess.UNKNOWN
        }
    }
    return if (lastRefreshUnreachable && resolved == ProfileAccess.AVAILABLE) {
        ProfileAccess.UNREACHABLE
    } else {
        resolved
    }
}

@Singleton
internal class LocalShareTargetRepository internal constructor(
    private val selfPackageName: String,
    private val ownUser: UserId,
    private val activityManifests: ActivityManifestRepository,
    private val activityResolver: ActivityResolver,
    private val componentStatuses: ComponentStatusRepository,
    private val pmBlocks: PmBlockRecords,
    private val deviceUsers: DeviceUserRepository,
    private val installedApps: InstalledAppRepository,
    private val privilegedChannel: PrivilegedChannel,
    private val systemReader: SystemPackageReader,
    private val operationRecorder: OperationRecorder,
    private val controlActivity: PackageControlActivity,
    private val readInstallationStamp: suspend (AppKey) -> String?,
    private val clock: Clock,
    private val ioDispatcher: CoroutineDispatcher,
) : ShareTargetRepository {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        activityManifests: ActivityManifestRepository,
        activityResolver: ActivityResolver,
        componentStatuses: ComponentStatusRepository,
        pmBlocks: PmBlockRecords,
        deviceUsers: DeviceUserRepository,
        installedApps: InstalledAppRepository,
        privilegedChannel: PrivilegedChannel,
        systemReader: SystemPackageReader,
        platformPackages: PlatformPackages,
        operationRecorder: OperationRecorder,
        controlActivity: PackageControlActivity,
        clock: Clock,
        @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    ) : this(
        selfPackageName = context.packageName,
        ownUser = currentUserId(),
        activityManifests = activityManifests,
        activityResolver = activityResolver,
        componentStatuses = componentStatuses,
        pmBlocks = pmBlocks,
        deviceUsers = deviceUsers,
        installedApps = installedApps,
        privilegedChannel = privilegedChannel,
        systemReader = systemReader,
        operationRecorder = operationRecorder,
        controlActivity = controlActivity,
        readInstallationStamp = { app ->
            try {
                platformPackages.packageInfo(app.packageName, packageSigningFlags, app.userId).installationStamp
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Failed to read installation stamp for %s", app)
                null
            }
        },
        clock = clock,
        ioDispatcher = ioDispatcher,
    )

    private val probeSnapshots = MutableStateFlow<Map<UserId, ShareProbeSnapshot>>(emptyMap())
    private val unreachableUsers = MutableStateFlow<Set<UserId>>(emptySet())
    private val probeGenerations = ConcurrentHashMap<UserId, AtomicLong>()
    private val writeGuard = ShareWriteGuard(
        selfPackageName = selfPackageName,
        ownUser = ownUser,
        activityManifests = activityManifests,
        pmBlocks = pmBlocks,
        privilegedChannel = privilegedChannel,
        systemReader = systemReader,
        readInstallationStamp = readInstallationStamp,
    )

    override suspend fun refresh(user: UserId): ReadResult<ShareProbeSnapshot> = withContext(ioDispatcher) {
        deviceUsers.refresh()
        if (!writeGuard.ensureProfileAccessible(user)) {
            return@withContext failUnreachable(user)
        }
        val appRefresh = installedApps.refresh(user)
        if (appRefresh is ReadResult.Failure && appRefresh.reason is ReadFailure.UserNotReachable) {
            return@withContext failUnreachable(user, appRefresh)
        }
        val indexResult = activityManifests.ensureUserIndexed(user)
        if (indexResult is ReadResult.Failure && indexResult.reason is ReadFailure.UserNotReachable) {
            return@withContext failUnreachable(user, indexResult)
        }
        val stamped = when (val probeResult = runFixedProbes(user)) {
            is ReadResult.Success -> probeResult.value

            is ReadResult.Failure -> {
                if (probeResult.reason is ReadFailure.UserNotReachable) {
                    return@withContext failUnreachable(user, probeResult)
                }
                return@withContext probeResult
            }
        }
        refreshCandidateStatuses(user, stamped.snapshot)?.let { return@withContext failUnreachable(user, it) }
        if (!writeGuard.ensureProfileAccessible(user)) {
            return@withContext failUnreachable(user)
        }
        publishProbeIfCurrent(user, stamped)
        ReadResult.Success(stamped.snapshot)
    }

    private suspend fun failUnreachable(
        user: UserId,
        failure: ReadResult.Failure = ReadResult.Failure(ReadFailure.UserNotReachable(user)),
    ): ReadResult.Failure {
        probeGeneration(user).incrementAndGet()
        deviceUsers.refresh()
        unreachableUsers.update { it + user }
        probeSnapshots.update { it - user }
        return failure
    }

    private fun probeGeneration(user: UserId): AtomicLong = probeGenerations.computeIfAbsent(user) { AtomicLong(0L) }

    private fun publishProbeIfCurrent(user: UserId, stamped: StampedProbe) {
        if (probeGeneration(user).get() == stamped.generation) {
            unreachableUsers.update { it - user }
            probeSnapshots.update { it + (user to stamped.snapshot) }
        }
    }

    private suspend fun refreshCandidateStatuses(
        user: UserId,
        snapshot: ShareProbeSnapshot,
    ): ReadResult.Failure? {
        val manifestCandidatePackages = activityManifests
            .observePackageManifestsForActionMask(user, ActivityActionMask.SEND_ANY)
            .first()
            .keys
        val recordedPackages = pmBlocks.recordsOf(user).mapTo(linkedSetOf()) { it.packageName }
        val candidatePackages = (
            manifestCandidatePackages +
                snapshot.matchesByComponent.keys.map { it.packageName } +
                recordedPackages.intersect(snapshot.packageRevisions.keys)
            ).sorted()
        for (packageName in candidatePackages) {
            val result = componentStatuses.refresh(AppKey(packageName, user))
            if (result is ReadResult.Failure && result.reason is ReadFailure.UserNotReachable) {
                return result
            }
        }
        return null
    }

    private suspend fun runFixedProbes(user: UserId): ReadResult<StampedProbe> {
        val generation = probeGeneration(user).incrementAndGet()
        val revisions = when (val revResult = systemReader.packageRevisions(user)) {
            is ReadResult.Success -> revResult.value.mapValues { (_, rev) ->
                SharePackageRevision(rev.versionCode, rev.lastUpdateTime)
            }

            is ReadResult.Failure -> return revResult
        }
        val attempted = LinkedHashSet<ShareProbe>()
        val failed = LinkedHashSet<ShareProbe>()
        val matchesById = LinkedHashMap<ComponentId, Pair<ResolvedActivityMatch, MutableSet<ShareProbe>>>()
        var context = if (user == ownUser) ResolutionContext.LOCAL_PM else ResolutionContext.PRIVILEGED_PM

        for (probe in ShareProbe.entries) {
            attempted += probe
            when (
                val queryResult = activityResolver.queryActivities(
                    action = probe.action,
                    mimeType = probe.mimeType,
                    categories = emptySet(),
                    flags = PackageManager.MATCH_DEFAULT_ONLY,
                    user = user,
                )
            ) {
                is ReadResult.Success -> {
                    context = queryResult.value.context
                    for (match in queryResult.value.matches) {
                        val entry = matchesById[match.id]
                        if (entry == null) {
                            matchesById[match.id] = match to linkedSetOf(probe)
                        } else {
                            entry.second += probe
                        }
                    }
                }

                is ReadResult.Failure -> {
                    if (queryResult.reason is ReadFailure.UserNotReachable) return queryResult
                    failed += probe
                }
            }
        }

        return ReadResult.Success(
            StampedProbe(
                generation = generation,
                snapshot = ShareProbeSnapshot(
                    user = user,
                    queriedAt = clock.now(),
                    context = context,
                    attempted = attempted,
                    failed = failed,
                    matchesByComponent = matchesById.mapValues { (_, pair) ->
                        ShareProbeHit(match = pair.first, matchedProbes = pair.second.toSet())
                    },
                    packageRevisions = revisions,
                ),
            ),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeSnapshot(user: UserId): Flow<ShareUserDataSnapshot> {
        val baseFlow = combine(
            deviceUsers.users,
            privilegedChannel.state,
            installedApps.apps(user),
            activityManifests.observePackageManifestsForActionMask(user, ActivityActionMask.SEND_ANY),
        ) { users, channel, apps, sendPackageManifests ->
            BaseSnapshot(users, channel, apps, sendPackageManifests)
        }
        val stateFlow = combine(
            componentStatuses.allComponents(user),
            pmBlocks.observeRecords(user),
            probeSnapshots,
            unreachableUsers,
        ) { statuses, records, probes, unreachable ->
            StateSnapshot(statuses, records, probes[user], user in unreachable)
        }
        return combine(baseFlow, stateFlow) { base, state -> base to state }
            .mapLatest { (base, state) -> buildSnapshot(user, base, state) }
            .flowOn(ioDispatcher)
    }

    private suspend fun buildSnapshot(
        user: UserId,
        base: BaseSnapshot,
        state: StateSnapshot,
    ): ShareUserDataSnapshot {
        val profile = resolveProfileAccess(user, ownUser, base.users, base.channel, state.lastRefreshUnreachable)
        val probeSnapshot = if (profile == ProfileAccess.AVAILABLE) state.probe else null
        val extraProbePackages = probeSnapshot?.matchesByComponent?.keys
            ?.mapTo(linkedSetOf()) { it.packageName }
            ?.minus(base.sendPackageManifests.keys)
            .orEmpty()
        val extraManifests = if (extraProbePackages.isNotEmpty() && profile == ProfileAccess.AVAILABLE) {
            activityManifests.getPackageManifestsForUser(user, extraProbePackages)
        } else {
            emptyMap()
        }
        val packageManifests = base.sendPackageManifests + extraManifests
        val recordsById = buildMap {
            for (entity in state.records) {
                val id = ComponentId.resolve(entity.packageName, entity.className) ?: continue
                put(id, entity.toSnapshot(id))
            }
        }
        val candidatePackagesWithRecords = recordsById.keys
            .mapTo(linkedSetOf()) { it.packageName }
            .filter { pkg ->
                pkg in packageManifests ||
                    probeSnapshot?.matchesByComponent?.keys?.any { it.packageName == pkg } == true
            }
        val installationStamps = if (profile == ProfileAccess.AVAILABLE && candidatePackagesWithRecords.isNotEmpty()) {
            candidatePackagesWithRecords.associateWith { pkg -> readInstallationStamp(AppKey(pkg, user)) }
        } else {
            emptyMap()
        }
        return ShareUserDataSnapshot(
            user = user,
            ownUser = ownUser,
            selfPackageName = selfPackageName,
            deviceUsers = base.users,
            channelState = base.channel,
            installedApps = base.apps.associateBy { it.key.packageName },
            packageManifests = packageManifests,
            componentStatuses = state.statuses.associateBy { it.declaration.id },
            pmBlockRecords = recordsById,
            installationStamps = installationStamps,
            probeSnapshot = probeSnapshot,
            lastRefreshUnreachable = state.lastRefreshUnreachable,
        )
    }

    override suspend fun applyChanges(
        user: UserId,
        plan: ShareChangePlan,
    ): ShareApplyResult = withContext(ioDispatcher) {
        val validated = validatePlan(user, plan)
        if (validated.hides.isEmpty() && validated.restores.isEmpty()) {
            return@withContext ShareApplyResult(outcomes = emptyList(), rejected = validated.rejected)
        }
        val allPackages = buildSet {
            validated.hides.forEach { add(it.key.id.packageName) }
            validated.restores.forEach { add(it.key.id.packageName) }
        }
        val outcomes = mutableListOf<ComponentOutcome>()
        val skippedByGuard = Collections.synchronizedSet(linkedSetOf<ComponentId>())

        operationRecorder.withOperation(OperationSource.SHARE_CLEANER) { operation ->
            controlActivity.duringControl(allPackages) {
                executeHides(user, validated.hides, validated.isBatchHide, operation, outcomes, skippedByGuard)
                executeRestores(user, validated.restores, operation, outcomes, skippedByGuard)
            }
        }
        if (outcomes.any { it.result == ControlResult.ACHIEVED }) {
            refreshProbesAfterApply(user)
        }
        ShareApplyResult(
            outcomes = outcomes,
            rejected = validated.rejected,
            skippedByGuard = skippedByGuard.toSet(),
        )
    }

    private fun validatePlan(user: UserId, plan: ShareChangePlan): ValidatedPlan {
        val rejected = plan.rejected.toMutableList()
        val seenHides = LinkedHashSet<ComponentKey>()
        val rawValidHides = mutableListOf<ShareHideItem>()
        for (item in plan.hides) {
            when {
                item.key.userId != user -> rejected += SharePlanRejection(item.key, SharePlanRejectionReason.WRONG_USER)

                !seenHides.add(item.key) -> rejected += SharePlanRejection(item.key, SharePlanRejectionReason.DUPLICATE_TARGET)

                item.expectedPm != PmSetting.DEFAULT && item.expectedPm != PmSetting.ENABLED ->
                    rejected += SharePlanRejection(item.key, SharePlanRejectionReason.INVALID_EXPECTED_PM)

                else -> rawValidHides += item
            }
        }
        val isBatchHide = rawValidHides.size > 1
        val validHides = mutableListOf<ShareHideItem>()
        for (item in rawValidHides) {
            if (isBatchHide && item.isSharedImpact) {
                rejected += SharePlanRejection(item.key, SharePlanRejectionReason.SHARED_IMPACT_FORBIDDEN_IN_BATCH)
            } else {
                validHides += item
            }
        }
        val seenRestores = LinkedHashSet<ComponentKey>()
        val validRestores = mutableListOf<ShareRestoreItem>()
        for (item in plan.restores) {
            when {
                item.key.userId != user -> rejected += SharePlanRejection(item.key, SharePlanRejectionReason.WRONG_USER)

                !seenRestores.add(item.key) -> rejected += SharePlanRejection(item.key, SharePlanRejectionReason.DUPLICATE_TARGET)

                item.restoreTo != PmSetting.DEFAULT && item.restoreTo != PmSetting.ENABLED ->
                    rejected += SharePlanRejection(item.key, SharePlanRejectionReason.INVALID_EXPECTED_PM)

                else -> validRestores += item
            }
        }
        return ValidatedPlan(validHides, validRestores, isBatchHide, rejected)
    }

    private suspend fun executeHides(
        user: UserId,
        hides: List<ShareHideItem>,
        isBatchHide: Boolean,
        operation: OperationScope,
        outcomes: MutableList<ComponentOutcome>,
        skippedByGuard: MutableSet<ComponentId>,
    ) {
        for ((expectedPm, items) in hides.groupBy { it.expectedPm }) {
            val byId = items.associateBy { it.key.id }
            val request = ControlRequest(
                user = user,
                components = items.map { item ->
                    ComponentDeclaration(item.key.id, ComponentType.ACTIVITY, item.exported, item.enabledInManifest)
                },
                goal = ControlGoal.BLOCK,
                layers = setOf(ControlLayer.PACKAGE_MANAGER),
                expectedPm = expectedPm,
            )
            val observer = writeGuard.hideObserver(byId, isBatchHide, skippedByGuard)
            componentStatuses.control(request, keepKnownState = false, writeObserver = observer, operation = operation)
                .collect { event ->
                    if (event is ControlEvent.PackageDone) {
                        event.outcomes.forEach { outcome ->
                            if (outcome.result == ControlResult.SKIPPED) skippedByGuard += outcome.key.id
                        }
                        outcomes += event.outcomes
                    }
                }
        }
    }

    private suspend fun executeRestores(
        user: UserId,
        restores: List<ShareRestoreItem>,
        operation: OperationScope,
        outcomes: MutableList<ComponentOutcome>,
        skippedByGuard: MutableSet<ComponentId>,
    ) {
        for ((restoreTo, items) in restores.groupBy { it.restoreTo }) {
            val goal = when (restoreTo) {
                PmSetting.DEFAULT -> ControlGoal.UNBLOCK
                PmSetting.ENABLED -> ControlGoal.ENABLE_EXPLICIT
                else -> continue
            }
            val byId = items.associateBy { it.key.id }
            val request = ControlRequest(
                user = user,
                components = items.map { item ->
                    ComponentDeclaration(item.key.id, ComponentType.ACTIVITY, item.exported, item.enabledInManifest)
                },
                goal = goal,
                layers = setOf(ControlLayer.PACKAGE_MANAGER),
                expectedPm = PmSetting.DISABLED,
            )
            val observer = writeGuard.restoreObserver(byId, skippedByGuard)
            componentStatuses.control(request, keepKnownState = false, writeObserver = observer, operation = operation)
                .collect { event ->
                    if (event is ControlEvent.PackageDone) {
                        outcomes += event.outcomes.map { outcome ->
                            val planned = byId[outcome.key.id]
                            if (
                                planned != null &&
                                outcome.result == ControlResult.ACHIEVED &&
                                outcome.state.pm != planned.restoreTo
                            ) {
                                skippedByGuard += outcome.key.id
                                outcome.copy(
                                    result = ControlResult.SKIPPED,
                                    failures = mapOf(ControlLayer.PACKAGE_MANAGER to ControlFailure.StateNotConfirmed),
                                )
                            } else {
                                if (outcome.result == ControlResult.SKIPPED) skippedByGuard += outcome.key.id
                                outcome
                            }
                        }
                    }
                }
        }
    }

    private suspend fun refreshProbesAfterApply(user: UserId) {
        when (val probeRefresh = runFixedProbes(user)) {
            is ReadResult.Success -> {
                if (writeGuard.ensureProfileAccessible(user)) {
                    publishProbeIfCurrent(user, probeRefresh.value)
                } else {
                    failUnreachable(user)
                }
            }

            is ReadResult.Failure -> {
                if (probeRefresh.reason is ReadFailure.UserNotReachable) {
                    failUnreachable(user, probeRefresh)
                } else {
                    probeGeneration(user).incrementAndGet()
                    probeSnapshots.update { it - user }
                }
            }
        }
    }

    private class StampedProbe(
        val generation: Long,
        val snapshot: ShareProbeSnapshot,
    )

    private fun PmBlockRecordEntity.toSnapshot(id: ComponentId): PmBlockRecordSnapshot = PmBlockRecordSnapshot(
        key = ComponentKey(id, UserId(userId)),
        previousSetting = previousSetting,
        installationStamp = installationStamp,
        confirmedToken = confirmedToken,
        isConfirmedOrLegacy = isConfirmedOrLegacy,
    )

    private class ValidatedPlan(
        val hides: List<ShareHideItem>,
        val restores: List<ShareRestoreItem>,
        val isBatchHide: Boolean,
        val rejected: List<SharePlanRejection>,
    )

    private data class BaseSnapshot(
        val users: List<DeviceUser>,
        val channel: ChannelState,
        val apps: List<InstalledApp>,
        val sendPackageManifests: Map<String, PackageActivityManifest>,
    )

    private data class StateSnapshot(
        val statuses: List<ComponentStatus>,
        val records: List<PmBlockRecordEntity>,
        val probe: ShareProbeSnapshot?,
        val lastRefreshUnreachable: Boolean,
    )
}
