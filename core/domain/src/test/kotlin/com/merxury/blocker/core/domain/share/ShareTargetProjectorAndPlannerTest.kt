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

package com.merxury.blocker.core.domain.share

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.data.device.PmBlockRecordSnapshot
import com.merxury.blocker.core.data.device.ShareProbeHit
import com.merxury.blocker.core.data.device.ShareProbeSnapshot
import com.merxury.blocker.core.data.device.ShareUserDataSnapshot
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ComponentStatus
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.manifest.ActivityActionMask
import com.merxury.blocker.core.model.manifest.ActivityCategoryMask
import com.merxury.blocker.core.model.manifest.ActivityFilterSummary
import com.merxury.blocker.core.model.manifest.ActivityIntentSummary
import com.merxury.blocker.core.model.manifest.ActivityManifestScan
import com.merxury.blocker.core.model.manifest.DeclarationCoverage
import com.merxury.blocker.core.model.manifest.PackageActivityManifest
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.share.AppAvailability
import com.merxury.blocker.core.model.share.Fact
import com.merxury.blocker.core.model.share.InventoryScope
import com.merxury.blocker.core.model.share.PmOwnership
import com.merxury.blocker.core.model.share.ProfileAccess
import com.merxury.blocker.core.model.share.ResolutionContext
import com.merxury.blocker.core.model.share.ResolutionEvidence
import com.merxury.blocker.core.model.share.ShareAction
import com.merxury.blocker.core.model.share.ShareAssessment
import com.merxury.blocker.core.model.share.ShareImpact
import com.merxury.blocker.core.model.share.SharePackageRevision
import com.merxury.blocker.core.model.share.SharePlanRejectionReason
import com.merxury.blocker.core.model.share.ShareProbe
import com.merxury.blocker.core.model.share.ShareRestriction
import com.merxury.blocker.core.model.share.ShareTarget
import com.merxury.blocker.core.model.share.ShareTargetFacts
import com.merxury.blocker.core.model.share.WriteAccess
import com.merxury.blocker.core.model.system.AppEnabledSetting
import com.merxury.blocker.core.model.system.DeviceUser
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.model.system.ResolvedActivityMatch
import com.merxury.blocker.core.model.system.UserKind
import org.junit.Test
import kotlin.time.Instant

class ShareTargetProjectorAndPlannerTest {

    private val owner = UserId(0)
    private val pkg = "com.example.app"
    private val shareId = ComponentId(pkg, "$pkg.ShareActivity")
    private val key = ComponentKey(shareId, owner)
    private val t1 = Instant.fromEpochMilliseconds(5_000)

    @Test
    fun givenIfwBlockedButPmEnabledAndMatched_whenDeciding_thenStillAllowsHideIgnoringIfw() {
        val decision = ShareTargetProjector.decide(
            facts(
                control = ControlState(pm = PmSetting.DEFAULT, ifw = IfwBlock.BLOCKED),
                resolution = matchedResolution(),
                assessment = ShareAssessment(ShareImpact.DEDICATED, emptySet(), WriteAccess.ALLOWED),
            ),
        )

        assertThat(decision.scope).isEqualTo(InventoryScope.CURRENT)
        assertThat(decision.actions).containsExactly(ShareAction.HIDE)
    }

    @Test
    fun givenDisabledByManifestWithDefaultPmAndNoClaim_whenDeciding_thenDiagnosticNeverRestorable() {
        val decision = ShareTargetProjector.decide(
            facts(
                declaration = sendSummary(enabledInManifest = false),
                control = ControlState(pm = PmSetting.DEFAULT, ifw = IfwBlock.NOT_BLOCKED),
                ownership = PmOwnership.None,
                resolution = unmatchedResolution(),
            ),
        )

        assertThat(decision.scope).isEqualTo(InventoryScope.DIAGNOSTIC)
        assertThat(decision.actions).isEmpty()
    }

    @Test
    fun givenDisabledByManifestButExplicitlyEnabledAndMatched_whenDeciding_thenCurrentHideable() {
        val decision = ShareTargetProjector.decide(
            facts(
                declaration = sendSummary(enabledInManifest = false),
                control = ControlState(pm = PmSetting.ENABLED, ifw = IfwBlock.NOT_BLOCKED),
                resolution = matchedResolution(),
            ),
        )

        assertThat(decision.scope).isEqualTo(InventoryScope.CURRENT)
        assertThat(decision.actions).containsExactly(ShareAction.HIDE)
    }

    @Test
    fun givenPmDisabledWithDifferentOwnershipKinds_whenDeciding_thenFollowsExactRestorationMatrix() {
        val confirmed = ShareTargetProjector.decide(
            facts(
                control = ControlState(PmSetting.DISABLED, IfwBlock.BLOCKED),
                ownership = PmOwnership.Confirmed(PmSetting.ENABLED, "tok-1"),
                resolution = unmatchedResolution(),
            ),
        )
        assertThat(confirmed.scope).isEqualTo(InventoryScope.RESTORABLE)
        assertThat(confirmed.actions).containsExactly(ShareAction.RESTORE_EXACT)

        val legacy = ShareTargetProjector.decide(
            facts(
                control = ControlState(PmSetting.DISABLED, IfwBlock.NOT_BLOCKED),
                ownership = PmOwnership.Legacy,
                resolution = unmatchedResolution(),
            ),
        )
        assertThat(legacy.scope).isEqualTo(InventoryScope.RESTORABLE)
        assertThat(legacy.actions).isEmpty()
        assertThat(legacy.restrictions).contains(ShareRestriction.LEGACY_CLAIM_NO_PREVIOUS)

        val unconfirmed = ShareTargetProjector.decide(
            facts(
                control = ControlState(PmSetting.DISABLED, IfwBlock.NOT_BLOCKED),
                ownership = PmOwnership.Unconfirmed,
                resolution = unmatchedResolution(),
            ),
        )
        assertThat(unconfirmed.scope).isEqualTo(InventoryScope.RESTORABLE)
        assertThat(unconfirmed.actions).isEmpty()
        assertThat(unconfirmed.restrictions).contains(ShareRestriction.UNCONFIRMED_CLAIM)

        val external = ShareTargetProjector.decide(
            facts(
                control = ControlState(PmSetting.DISABLED, IfwBlock.NOT_BLOCKED),
                ownership = PmOwnership.None,
                resolution = unmatchedResolution(),
            ),
        )
        assertThat(external.scope).isEqualTo(InventoryScope.DIAGNOSTIC)
        assertThat(external.actions).isEmpty()

        val stale = ShareTargetProjector.decide(
            facts(
                control = ControlState(PmSetting.DISABLED, IfwBlock.NOT_BLOCKED),
                ownership = PmOwnership.Stale,
                resolution = unmatchedResolution(),
            ),
        )
        assertThat(stale.scope).isEqualTo(InventoryScope.DIAGNOSTIC)
        assertThat(stale.actions).isEmpty()
    }

    @Test
    fun givenSuspendedAppWithAndWithoutConfirmedClaim_whenDeciding_thenDefersRestoreOrExcludes() {
        val unavailableApp = AppAvailability(Fact.YES, Fact.YES, suspended = Fact.YES, hidden = Fact.UNKNOWN)

        val withClaim = ShareTargetProjector.decide(
            facts(
                app = unavailableApp,
                control = ControlState(PmSetting.DISABLED, IfwBlock.NOT_BLOCKED),
                ownership = PmOwnership.Confirmed(PmSetting.DEFAULT, "tok"),
                resolution = unmatchedResolution(),
            ),
        )
        assertThat(withClaim.scope).isEqualTo(InventoryScope.RESTORABLE)
        assertThat(withClaim.actions).isEmpty()
        assertThat(withClaim.restrictions).contains(ShareRestriction.APP_UNAVAILABLE)

        val withoutClaim = ShareTargetProjector.decide(
            facts(
                app = unavailableApp,
                control = ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED),
                ownership = PmOwnership.None,
                resolution = matchedResolution(),
            ),
        )
        assertThat(withoutClaim.scope).isEqualTo(InventoryScope.EXCLUDED)
        assertThat(withoutClaim.actions).isEmpty()
    }

    @Test
    fun givenLockedOrUnknownOtherProfile_whenProjecting_thenHidesCachedTargetsAndBlocksWrites() {
        val privateUser = UserId(12)
        val snapshot = ShareUserDataSnapshot(
            user = privateUser,
            ownUser = owner,
            selfPackageName = "com.merxury.blocker",
            deviceUsers = listOf(
                DeviceUser(privateUser, "Private", UserKind.OTHER_PROFILE, parent = owner, running = true, unlocked = null),
            ),
            channelState = ChannelState.Ready(PrivilegedIdentity.ROOT),
            installedApps = mapOf(pkg to installedApp(pkg, privateUser)),
            packageManifests = mapOf(
                pkg to PackageActivityManifest(
                    ActivityManifestScan(pkg, 1, t1, "stamp", 1, DeclarationCoverage.COMPLETE),
                    listOf(sendSummary()),
                ),
            ),
            componentStatuses = emptyMap(),
            pmBlockRecords = emptyMap(),
            installationStamps = emptyMap(),
            probeSnapshot = null,
        )

        val inventory = ShareTargetProjector.project(snapshot)

        assertThat(inventory.profile).isEqualTo(ProfileAccess.UNKNOWN)
        assertThat(inventory.writeAccess).isEqualTo(WriteAccess.PROFILE_UNAVAILABLE)
        assertThat(inventory.targets).isEmpty()
    }

    @Test
    fun givenLastRefreshUnreachableWhileUserStillListedUnlocked_whenProjecting_thenHidesCachedTargets() {
        val workUser = UserId(10)
        val snapshot = ShareUserDataSnapshot(
            user = workUser,
            ownUser = owner,
            selfPackageName = "com.merxury.blocker",
            deviceUsers = listOf(
                DeviceUser(workUser, "Work", UserKind.WORK_PROFILE, parent = owner, running = true, unlocked = true),
            ),
            channelState = ChannelState.Ready(PrivilegedIdentity.ROOT),
            installedApps = mapOf(pkg to installedApp(pkg, workUser)),
            packageManifests = mapOf(
                pkg to PackageActivityManifest(
                    ActivityManifestScan(pkg, 1, t1, "stamp", 1, DeclarationCoverage.COMPLETE),
                    listOf(sendSummary()),
                ),
            ),
            componentStatuses = mapOf(
                shareId to ComponentStatus(
                    ComponentDeclaration(shareId, ComponentType.ACTIVITY, true, true),
                    ControlState(PmSetting.DISABLED, IfwBlock.NOT_BLOCKED),
                ),
            ),
            pmBlockRecords = mapOf(
                shareId to PmBlockRecordSnapshot(ComponentKey(shareId, workUser), PmSetting.DEFAULT, "install-1", "tok-1", true),
            ),
            installationStamps = mapOf(pkg to "install-1"),
            probeSnapshot = null,
            lastRefreshUnreachable = true,
        )

        val inventory = ShareTargetProjector.project(snapshot)

        assertThat(inventory.profile).isEqualTo(ProfileAccess.UNREACHABLE)
        assertThat(inventory.writeAccess).isEqualTo(WriteAccess.PROFILE_UNAVAILABLE)
        assertThat(inventory.targets).isEmpty()
    }

    @Test
    fun givenStaleProbeAfterAppUpdate_whenProjecting_thenMarksDiagnosticReadOnly() {
        val updatedTime = Instant.fromEpochMilliseconds(9_000)
        val snapshot = ShareUserDataSnapshot(
            user = owner,
            ownUser = owner,
            selfPackageName = "com.merxury.blocker",
            deviceUsers = listOf(DeviceUser(owner, "Owner", UserKind.OWNER, null, running = true, unlocked = true)),
            channelState = ChannelState.Ready(PrivilegedIdentity.ROOT),
            installedApps = mapOf(pkg to installedApp(pkg, owner, versionCode = 2, updated = updatedTime)),
            packageManifests = mapOf(
                pkg to PackageActivityManifest(
                    ActivityManifestScan(pkg, 2, updatedTime, "stamp-2", 1, DeclarationCoverage.COMPLETE),
                    listOf(sendSummary()),
                ),
            ),
            componentStatuses = mapOf(
                shareId to ComponentStatus(
                    declaration = ComponentDeclaration(shareId, ComponentType.ACTIVITY, exported = true, enabledInManifest = true),
                    state = ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED),
                ),
            ),
            pmBlockRecords = emptyMap(),
            installationStamps = emptyMap(),
            probeSnapshot = ShareProbeSnapshot(
                user = owner,
                queriedAt = t1,
                context = ResolutionContext.LOCAL_PM,
                attempted = ShareProbe.entries.toSet(),
                failed = emptySet(),
                matchesByComponent = mapOf(
                    shareId to ShareProbeHit(
                        match = ResolvedActivityMatch(shareId, owner, null, true, null, 0, 0, null, null),
                        matchedProbes = setOf(ShareProbe.SEND_ANY),
                    ),
                ),
                // Probe was captured at version 1, before the app updated to version 2.
                packageRevisions = mapOf(pkg to SharePackageRevision(1, t1)),
            ),
        )

        val target = ShareTargetProjector.project(snapshot).targets.single()

        assertThat(target.decision.scope).isEqualTo(InventoryScope.DIAGNOSTIC)
        assertThat(target.decision.actions).isEmpty()
    }

    @Test
    fun givenSharedImpactTarget_whenPlanningHide_thenForbiddenInBatchAndRequiresOptInForSingle() {
        val sharedFacts = facts(
            assessment = ShareAssessment(ShareImpact.SHARED, emptySet(), WriteAccess.ALLOWED),
            resolution = matchedResolution(),
        )
        val sharedTarget = ShareTarget(
            facts = sharedFacts,
            decision = ShareTargetProjector.decide(sharedFacts),
            label = null,
            appLabel = "App",
            versionCode = 1,
            lastUpdateTime = t1,
            apkSetStamp = "stamp-1",
        )

        val batchPlan = ShareChangePlanner.planHide(owner, listOf(sharedTarget), allowSharedImpact = true, isBatch = true)
        assertThat(batchPlan.hides).isEmpty()
        assertThat(batchPlan.rejected.single().reason).isEqualTo(SharePlanRejectionReason.SHARED_IMPACT_FORBIDDEN_IN_BATCH)

        val singleDefault = ShareChangePlanner.planHide(owner, listOf(sharedTarget), allowSharedImpact = false, isBatch = false)
        assertThat(singleDefault.hides).isEmpty()
        assertThat(singleDefault.rejected.single().reason).isEqualTo(SharePlanRejectionReason.ACTION_NOT_ALLOWED)

        val singleOptIn = ShareChangePlanner.planHide(owner, listOf(sharedTarget), allowSharedImpact = true, isBatch = false)
        assertThat(singleOptIn.hides).hasSize(1)
        assertThat(singleOptIn.hides.single().expectedPm).isEqualTo(PmSetting.DEFAULT)
        assertThat(singleOptIn.hides.single().isSharedImpact).isTrue()
    }

    @Test
    fun givenUnverifiedAliasGraphOnManifestDisabledActivity_whenDecidingRestore_thenBlocksRestoreExact() {
        val decision = ShareTargetProjector.decide(
            facts(
                declaration = sendSummary(enabledInManifest = false),
                coverage = DeclarationCoverage.COMPLETE,
                control = ControlState(PmSetting.DISABLED, IfwBlock.NOT_BLOCKED),
                ownership = PmOwnership.Confirmed(PmSetting.ENABLED, "tok-1"),
                resolution = unmatchedResolution(),
                assessment = ShareAssessment(ShareImpact.UNVERIFIED, emptySet(), WriteAccess.ALLOWED),
            ),
        )

        assertThat(decision.scope).isEqualTo(InventoryScope.RESTORABLE)
        assertThat(decision.actions).isEmpty()
        assertThat(decision.restrictions).contains(ShareRestriction.UNVERIFIED_DECLARATION)
    }

    @Test
    fun givenConfirmedDisabledActivityWithoutShareFilter_whenDecidingRestore_thenBlocksRestoreExact() {
        val viewOnly = ActivityIntentSummary(
            id = shareId,
            targetActivity = null,
            exported = true,
            enabledInManifest = true,
            permission = null,
            actionMask = ActivityActionMask.VIEW,
            categoryMask = ActivityCategoryMask.DEFAULT,
            filters = listOf(
                ActivityFilterSummary(
                    actions = setOf("android.intent.action.VIEW"),
                    categories = setOf("android.intent.category.DEFAULT"),
                ),
            ),
            hasShortcutMetadata = false,
            hasChooserTargetService = false,
            coverage = DeclarationCoverage.COMPLETE,
        )

        val decision = ShareTargetProjector.decide(
            facts(
                declaration = viewOnly,
                coverage = DeclarationCoverage.COMPLETE,
                control = ControlState(PmSetting.DISABLED, IfwBlock.NOT_BLOCKED),
                ownership = PmOwnership.Confirmed(PmSetting.DEFAULT, "tok-1"),
                resolution = unmatchedResolution(),
                assessment = ShareAssessment(ShareImpact.SHARED, emptySet(), WriteAccess.ALLOWED),
            ),
        )

        assertThat(decision.scope).isEqualTo(InventoryScope.RESTORABLE)
        assertThat(decision.actions).isEmpty()
        assertThat(decision.restrictions).contains(ShareRestriction.RESTORE_REQUIRES_REVERIFICATION)
    }

    @Test
    fun givenShellOnlyShizuku_whenProjecting_thenMarksReadOnlyWithoutHideOrRestore() {
        val snapshot = ShareUserDataSnapshot(
            user = owner,
            ownUser = owner,
            selfPackageName = "com.merxury.blocker",
            deviceUsers = listOf(DeviceUser(owner, "Owner", UserKind.OWNER, null, running = true, unlocked = true)),
            channelState = ChannelState.Ready(PrivilegedIdentity.SHELL),
            installedApps = mapOf(pkg to installedApp(pkg, owner)),
            packageManifests = mapOf(
                pkg to PackageActivityManifest(
                    ActivityManifestScan(pkg, 1, t1, "stamp", 1, DeclarationCoverage.COMPLETE),
                    listOf(sendSummary()),
                ),
            ),
            componentStatuses = mapOf(
                shareId to ComponentStatus(
                    ComponentDeclaration(shareId, ComponentType.ACTIVITY, true, true),
                    ControlState(PmSetting.DISABLED, IfwBlock.NOT_BLOCKED),
                ),
            ),
            pmBlockRecords = mapOf(
                shareId to PmBlockRecordSnapshot(key, PmSetting.DEFAULT, "install-1", "tok-1", true),
            ),
            installationStamps = mapOf(pkg to "install-1"),
            probeSnapshot = null,
        )

        val inventory = ShareTargetProjector.project(snapshot)

        assertThat(inventory.writeAccess).isEqualTo(WriteAccess.SHELL_ONLY_LIMITED)
        val target = inventory.targets.single()
        assertThat(target.decision.scope).isEqualTo(InventoryScope.RESTORABLE)
        assertThat(target.decision.actions).isEmpty()
        assertThat(target.decision.restrictions).contains(ShareRestriction.NO_WRITE_ACCESS)
    }

    private fun facts(
        declaration: ActivityIntentSummary? = sendSummary(),
        coverage: DeclarationCoverage = DeclarationCoverage.COMPLETE,
        profile: ProfileAccess = ProfileAccess.AVAILABLE,
        app: AppAvailability = AppAvailability(Fact.YES, Fact.YES, Fact.NO, Fact.UNKNOWN),
        control: ControlState = ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED),
        ownership: PmOwnership = PmOwnership.None,
        resolution: ResolutionEvidence? = matchedResolution(),
        assessment: ShareAssessment = ShareAssessment(ShareImpact.DEDICATED, emptySet(), WriteAccess.ALLOWED),
    ) = ShareTargetFacts(
        key = key,
        declaration = declaration,
        coverage = coverage,
        profile = profile,
        app = app,
        control = control,
        ownership = ownership,
        resolution = resolution,
        assessment = assessment,
    )

    private fun matchedResolution() = ResolutionEvidence(
        matched = setOf(ShareProbe.SEND_ANY),
        attempted = ShareProbe.entries.toSet(),
        failed = emptySet(),
        queriedAt = t1,
        context = ResolutionContext.LOCAL_PM,
    )

    private fun unmatchedResolution() = ResolutionEvidence(
        matched = emptySet(),
        attempted = ShareProbe.entries.toSet(),
        failed = emptySet(),
        queriedAt = t1,
        context = ResolutionContext.LOCAL_PM,
    )

    private fun sendSummary(enabledInManifest: Boolean = true) = ActivityIntentSummary(
        id = shareId,
        targetActivity = null,
        exported = true,
        enabledInManifest = enabledInManifest,
        permission = null,
        actionMask = ActivityActionMask.SEND,
        categoryMask = ActivityCategoryMask.DEFAULT,
        filters = listOf(
            ActivityFilterSummary(
                actions = setOf("android.intent.action.SEND"),
                categories = setOf("android.intent.category.DEFAULT"),
                mimeTypes = setOf("text/plain"),
            ),
        ),
        hasShortcutMetadata = false,
        hasChooserTargetService = false,
        coverage = DeclarationCoverage.COMPLETE,
    )

    private fun installedApp(
        pkgName: String,
        user: UserId,
        versionCode: Long = 1,
        updated: Instant = t1,
    ) = InstalledApp(
        key = AppKey(pkgName, user),
        uid = 10_000,
        label = pkgName,
        versionName = "1.0",
        versionCode = versionCode,
        isSystem = false,
        enabled = true,
        enabledSetting = AppEnabledSetting.DEFAULT,
        apkPath = "/apks/$pkgName.apk",
        dataDir = null,
        firstInstallTime = Instant.fromEpochMilliseconds(1_000),
        lastUpdateTime = updated,
        minSdk = 26,
        targetSdk = 35,
    )
}
