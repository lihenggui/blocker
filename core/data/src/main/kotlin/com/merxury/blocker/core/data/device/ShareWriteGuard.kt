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

import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ComponentWriteObserver
import com.merxury.blocker.core.model.manifest.ActivityIntentSummary
import com.merxury.blocker.core.model.manifest.DeclarationCoverage
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.share.ProfileAccess
import com.merxury.blocker.core.model.share.ShareHideItem
import com.merxury.blocker.core.model.share.ShareImpact
import com.merxury.blocker.core.model.share.ShareImpactAnalyzer
import com.merxury.blocker.core.model.share.ShareRestoreItem
import com.merxury.blocker.core.model.share.WriteAccess
import com.merxury.blocker.core.model.system.ReadResult
import com.merxury.blocker.core.privileged.PrivilegedChannel
import com.merxury.blocker.core.system.SystemPackageReader
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Instant

/**
 * Lock-held execution guards for [LocalShareTargetRepository].
 *
 * Re-verifies channel identity, profile accessibility, live APK set stamp, complete manifest graph,
 * share-filter membership, app availability, live PM state, and restore claim identity under the
 * per-package lock — and re-checks channel identity + APK stamp again immediately before PM write
 * dispatch (`canCommitPmWrite`).
 */
internal class ShareWriteGuard(
    private val selfPackageName: String,
    private val ownUser: UserId,
    private val activityManifests: ActivityManifestRepository,
    private val pmBlocks: PmBlockRecords,
    private val privilegedChannel: PrivilegedChannel,
    private val systemReader: SystemPackageReader,
    private val readInstallationStamp: suspend (AppKey) -> String?,
) {
    fun hasWriteIdentity(): Boolean = hasWriteIdentity((privilegedChannel.state.value as? ChannelState.Ready)?.identity)

    fun hasWriteIdentity(identity: PrivilegedIdentity?): Boolean = identity == PrivilegedIdentity.ROOT || identity == PrivilegedIdentity.SYSTEM

    suspend fun ensureProfileAccessible(
        user: UserId,
        channelState: ChannelState = privilegedChannel.state.value,
    ): Boolean {
        val users = (systemReader.users() as? ReadResult.Success)?.value ?: return false
        return resolveProfileAccess(user, ownUser, users, channelState) == ProfileAccess.AVAILABLE
    }

    fun hideObserver(
        plannedById: Map<ComponentId, ShareHideItem>,
        isBatchHide: Boolean,
        skippedByGuard: MutableSet<ComponentId>,
    ): ComponentWriteObserver = object : ComponentWriteObserver {
        private val beforePm = ConcurrentHashMap<ComponentId, PmSetting>()
        private val verifiedStampByPackage = ConcurrentHashMap<String, String>()

        override fun canStart(): Boolean = hasWriteIdentity()

        override fun onPmRead(settings: Map<ComponentId, PmSetting>) {
            beforePm.putAll(settings)
        }

        override fun onWrite(components: Collection<ComponentId>) = Unit

        override suspend fun selectPmChanges(
            app: AppKey,
            components: Set<ComponentId>,
        ): Set<ComponentId> {
            val allowed = verifyHidePackageUnderLock(
                app = app,
                components = components,
                plannedById = plannedById,
                beforePm = beforePm,
                isBatchHide = isBatchHide,
                verifiedStampByPackage = verifiedStampByPackage,
            )
            skippedByGuard += components - allowed
            return allowed
        }

        override suspend fun canCommitPmWrite(app: AppKey, identity: PrivilegedIdentity?): Boolean = verifyPreDispatchInvariant(app, verifiedStampByPackage[app.packageName], identity)
    }

    fun restoreObserver(
        plannedById: Map<ComponentId, ShareRestoreItem>,
        skippedByGuard: MutableSet<ComponentId>,
    ): ComponentWriteObserver = object : ComponentWriteObserver {
        private val beforePm = ConcurrentHashMap<ComponentId, PmSetting>()
        private val verifiedStampByPackage = ConcurrentHashMap<String, String>()

        override fun canStart(): Boolean = hasWriteIdentity()

        override fun onPmRead(settings: Map<ComponentId, PmSetting>) {
            beforePm.putAll(settings)
        }

        override fun onWrite(components: Collection<ComponentId>) = Unit

        override suspend fun selectPmChanges(
            app: AppKey,
            components: Set<ComponentId>,
        ): Set<ComponentId> {
            val allowed = verifyRestorePackageUnderLock(
                app = app,
                components = components,
                plannedById = plannedById,
                beforePm = beforePm,
                verifiedStampByPackage = verifiedStampByPackage,
            )
            skippedByGuard += components - allowed
            return allowed
        }

        override suspend fun canCommitPmWrite(app: AppKey, identity: PrivilegedIdentity?): Boolean = verifyPreDispatchInvariant(app, verifiedStampByPackage[app.packageName], identity)
    }

    private suspend fun verifyPreDispatchInvariant(
        app: AppKey,
        expectedApkStamp: String?,
        liveIdentity: PrivilegedIdentity?,
    ): Boolean {
        if (expectedApkStamp == null || !hasWriteIdentity(liveIdentity)) return false
        val readyState = ChannelState.Ready(liveIdentity!!)
        if (!ensureProfileAccessible(app.userId, readyState)) return false
        val liveApkSet = (systemReader.installedApkSet(app) as? ReadResult.Success)?.value ?: return false
        return liveApkSet.apkSetStamp() == expectedApkStamp
    }

    private suspend fun verifyHidePackageUnderLock(
        app: AppKey,
        components: Set<ComponentId>,
        plannedById: Map<ComponentId, ShareHideItem>,
        beforePm: Map<ComponentId, PmSetting>,
        isBatchHide: Boolean,
        verifiedStampByPackage: ConcurrentHashMap<String, String>,
    ): Set<ComponentId> {
        if (app.packageName == selfPackageName || app.packageName in ShareImpactAnalyzer.PROTECTED_SYSTEM_PACKAGES) {
            return emptySet()
        }
        val live = loadVerifiedLivePackage(app) ?: return emptySet()
        val allowed = components.filterTo(linkedSetOf()) { id ->
            val planned = plannedById[id] ?: return@filterTo false
            if (beforePm[id] != planned.expectedPm) return@filterTo false
            if (
                live.versionCode != planned.versionCode ||
                live.lastUpdateTime != planned.lastUpdateTime ||
                live.apkStamp != planned.apkSetStamp
            ) {
                return@filterTo false
            }
            val declaration = live.byClass[id] ?: return@filterTo false
            if (!ShareImpactAnalyzer.declaresShareFilter(declaration)) return@filterTo false
            val assessment = ShareImpactAnalyzer.analyze(
                id = id,
                declaration = declaration,
                coverage = live.coverage,
                packageActivities = live.activities,
                isSystemApp = live.isSystemApp,
                selfPackageName = selfPackageName,
                writeAccess = WriteAccess.ALLOWED,
            )
            when (assessment.impact) {
                ShareImpact.DEDICATED -> true
                ShareImpact.SHARED -> !isBatchHide && planned.isSharedImpact
                ShareImpact.PROTECTED, ShareImpact.UNVERIFIED -> false
            }
        }
        if (allowed.isNotEmpty()) verifiedStampByPackage[app.packageName] = live.apkStamp
        return if (hasWriteIdentity()) allowed else emptySet()
    }

    private suspend fun verifyRestorePackageUnderLock(
        app: AppKey,
        components: Set<ComponentId>,
        plannedById: Map<ComponentId, ShareRestoreItem>,
        beforePm: Map<ComponentId, PmSetting>,
        verifiedStampByPackage: ConcurrentHashMap<String, String>,
    ): Set<ComponentId> {
        val live = loadVerifiedLivePackage(app) ?: return emptySet()
        val liveInstallStamp = readInstallationStamp(app) ?: return emptySet()
        val records = pmBlocks.recordsFor(app).associateBy { it.className }

        val allowed = components.filterTo(linkedSetOf()) { id ->
            val planned = plannedById[id] ?: return@filterTo false
            if (beforePm[id] != PmSetting.DISABLED) return@filterTo false
            val record = records[id.className] ?: return@filterTo false
            if (
                live.versionCode != planned.versionCode ||
                live.lastUpdateTime != planned.lastUpdateTime ||
                live.apkStamp != planned.apkSetStamp ||
                record.confirmedToken != planned.expectedClaimToken ||
                record.previousSetting != planned.restoreTo ||
                record.installationStamp == null ||
                record.installationStamp != liveInstallStamp
            ) {
                return@filterTo false
            }
            val declaration = live.byClass[id] ?: return@filterTo false
            if (!ShareImpactAnalyzer.declaresShareFilter(declaration)) return@filterTo false
            val assessment = ShareImpactAnalyzer.analyze(
                id = id,
                declaration = declaration,
                coverage = live.coverage,
                packageActivities = live.activities,
                isSystemApp = live.isSystemApp,
                selfPackageName = selfPackageName,
                writeAccess = WriteAccess.ALLOWED,
            )
            if (assessment.impact == ShareImpact.UNVERIFIED) return@filterTo false
            if (
                planned.restoreTo == PmSetting.ENABLED &&
                !declaration.enabledInManifest &&
                assessment.impact == ShareImpact.PROTECTED
            ) {
                return@filterTo false
            }
            true
        }
        if (allowed.isNotEmpty()) verifiedStampByPackage[app.packageName] = live.apkStamp
        return if (hasWriteIdentity()) allowed else emptySet()
    }

    private suspend fun loadVerifiedLivePackage(app: AppKey): VerifiedLivePackage? {
        if (!hasWriteIdentity() || !ensureProfileAccessible(app.userId)) return null
        val liveApp = (systemReader.app(app) as? ReadResult.Success)?.value ?: return null
        if (!liveApp.enabled || liveApp.isSuspended) return null
        val liveApkSet = (systemReader.installedApkSet(app) as? ReadResult.Success)?.value ?: return null
        val liveApkStamp = liveApkSet.apkSetStamp()
        val liveManifest = (activityManifests.ensureIndexed(app) as? ReadResult.Success)?.value ?: return null
        if (liveManifest.scan.apkSetStamp != liveApkStamp || liveManifest.scan.coverage != DeclarationCoverage.COMPLETE) {
            return null
        }
        return VerifiedLivePackage(
            versionCode = liveApkSet.versionCode,
            lastUpdateTime = liveApkSet.lastUpdateTime,
            apkStamp = liveApkStamp,
            isSystemApp = liveApp.isSystem,
            coverage = liveManifest.scan.coverage,
            activities = liveManifest.activities,
            byClass = liveManifest.activities.associateBy { it.id },
        )
    }

    private class VerifiedLivePackage(
        val versionCode: Long,
        val lastUpdateTime: Instant,
        val apkStamp: String,
        val isSystemApp: Boolean,
        val coverage: DeclarationCoverage,
        val activities: List<ActivityIntentSummary>,
        val byClass: Map<ComponentId, ActivityIntentSummary>,
    )
}
