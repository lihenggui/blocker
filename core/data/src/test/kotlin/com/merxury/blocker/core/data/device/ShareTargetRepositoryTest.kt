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

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.data.history.OperationRecorder
import com.merxury.blocker.core.database.cache.asEntity
import com.merxury.blocker.core.database.cache.asExternalModel
import com.merxury.blocker.core.database.record.PmBlockRecordEntity
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ComponentStatus
import com.merxury.blocker.core.model.component.ControlLayer
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.control.ControlResult
import com.merxury.blocker.core.model.manifest.ActivityActionMask
import com.merxury.blocker.core.model.manifest.ActivityCategoryMask
import com.merxury.blocker.core.model.manifest.ActivityFilterSummary
import com.merxury.blocker.core.model.manifest.ActivityIntentSummary
import com.merxury.blocker.core.model.manifest.ActivityManifestScan
import com.merxury.blocker.core.model.manifest.DeclarationCoverage
import com.merxury.blocker.core.model.manifest.PackageActivityManifest
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.share.ProfileAccess
import com.merxury.blocker.core.model.share.ResolutionContext
import com.merxury.blocker.core.model.share.ShareChangePlan
import com.merxury.blocker.core.model.share.ShareHideItem
import com.merxury.blocker.core.model.share.SharePlanRejectionReason
import com.merxury.blocker.core.model.share.ShareProbe
import com.merxury.blocker.core.model.share.ShareRestoreItem
import com.merxury.blocker.core.model.system.DeviceUser
import com.merxury.blocker.core.model.system.InstalledApkSet
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.model.system.ReadResult
import com.merxury.blocker.core.model.system.ResolvedActivityMatch
import com.merxury.blocker.core.model.system.UserKind
import com.merxury.blocker.core.model.system.getOrNull
import com.merxury.blocker.core.system.ActivityQueryResult
import com.merxury.blocker.core.system.ActivityResolver
import com.merxury.blocker.core.testing.repository.device.FakeActivityManifestRepository
import com.merxury.blocker.core.testing.repository.device.FakeComponentStatusRepository
import com.merxury.blocker.core.testing.repository.device.FakeDeviceUserRepository
import com.merxury.blocker.core.testing.repository.device.FakeInstalledAppRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Clock
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ShareTargetRepositoryTest : DeviceRepositoryTestBase() {

    private val scope = TestScope()
    private val dispatcher = StandardTestDispatcher(scope.testScheduler)
    private val manifests = FakeActivityManifestRepository()
    private val deviceUsers = FakeDeviceUserRepository()
    private val installedApps = FakeInstalledAppRepository()
    private val statuses = FakeComponentStatusRepository()
    private val recorder = OperationRecorder({ historyDb.operationHistoryDao() }, Clock.System)

    @Before
    fun setReadyChannel() {
        channel.setState(ChannelState.Ready(PrivilegedIdentity.ROOT))
        statuses.liveChannelIdentity = { (channel.state.value as? ChannelState.Ready)?.identity }
    }

    private val queryLog = mutableListOf<Pair<String, String?>>()
    private var queryHandler: (String, String?, UserId) -> ReadResult<ActivityQueryResult> = { _, _, _ ->
        ReadResult.Success(ActivityQueryResult(emptyList(), ResolutionContext.LOCAL_PM))
    }
    private val resolver = object : ActivityResolver {
        override suspend fun queryActivities(
            action: String,
            mimeType: String?,
            categories: Set<String>,
            flags: Int,
            user: UserId,
        ): ReadResult<ActivityQueryResult> {
            queryLog += action to mimeType
            return queryHandler(action, mimeType, user)
        }
    }

    private var liveInstallStamp: String? = "install-stamp-1"

    private val repository = LocalShareTargetRepository(
        selfPackageName = SELF_PKG,
        ownUser = OWNER,
        activityManifests = manifests,
        activityResolver = resolver,
        componentStatuses = statuses,
        pmBlocks = pmBlocks,
        deviceUsers = deviceUsers,
        installedApps = installedApps,
        privilegedChannel = channel,
        systemReader = system,
        operationRecorder = recorder,
        controlActivity = controlActivity,
        readInstallationStamp = { liveInstallStamp },
        clock = object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(10_000)
        },
        ioDispatcher = dispatcher,
    )

    @Test
    fun givenDeviceUserWithUnlockedState_whenRoundTrippingEntity_thenPreservesWorkAndOwnerLockState() {
        val unlockedWork = DeviceUser(WORK, "Work", UserKind.WORK_PROFILE, OWNER, running = true, unlocked = true)
        val lockedOwner = DeviceUser(OWNER, "Owner", UserKind.OWNER, null, running = true, unlocked = false)

        val workRoundTrip = unlockedWork.asEntity().asExternalModel()
        val ownerRoundTrip = lockedOwner.asEntity().asExternalModel()

        assertThat(
            resolveProfileAccess(WORK, OWNER, listOf(workRoundTrip), ChannelState.Ready(PrivilegedIdentity.ROOT)),
        ).isEqualTo(ProfileAccess.AVAILABLE)
        assertThat(
            resolveProfileAccess(OWNER, OWNER, listOf(ownerRoundTrip), ChannelState.Ready(PrivilegedIdentity.ROOT)),
        ).isEqualTo(ProfileAccess.LOCKED)
    }

    @Test
    fun givenAvailableOwner_whenRefreshing_thenRunsFourFixedProbesAndRefreshesCandidateStatuses() = scope.runTest {
        val shareId = ComponentId(PKG, "$PKG.Share")
        system.users.clear()
        system.users += DeviceUser(OWNER, "Owner", UserKind.OWNER, null, running = true, unlocked = true)
        system.install(installedApp(PKG, OWNER))
        manifests.setPackageManifest(
            PackageActivityManifest(
                scan = ActivityManifestScan(PKG, 1, Instant.fromEpochMilliseconds(2_000), "stamp", 1, DeclarationCoverage.COMPLETE),
                activities = listOf(sendActivitySummary(shareId)),
            ),
            users = setOf(OWNER),
        )
        queryHandler = { action, mime, user ->
            val matches = if (action == "android.intent.action.SEND" && mime == "text/plain") {
                listOf(ResolvedActivityMatch(shareId, user, null, true, null, 0, 0, "Share", null))
            } else {
                emptyList()
            }
            ReadResult.Success(ActivityQueryResult(matches, ResolutionContext.LOCAL_PM))
        }

        val snapshot = repository.refresh(OWNER).getOrNull()!!

        assertThat(queryLog).containsExactly(
            ShareProbe.SEND_ANY.action to ShareProbe.SEND_ANY.mimeType,
            ShareProbe.SEND_MULTIPLE_ANY.action to ShareProbe.SEND_MULTIPLE_ANY.mimeType,
            ShareProbe.SEND_TEXT.action to ShareProbe.SEND_TEXT.mimeType,
            ShareProbe.SEND_IMAGE.action to ShareProbe.SEND_IMAGE.mimeType,
        ).inOrder()
        assertThat(snapshot.matchesByComponent[shareId]?.matchedProbes).containsExactly(ShareProbe.SEND_TEXT)
        assertThat(statuses.refreshedApps).containsExactly(AppKey(PKG, OWNER))
    }

    @Test
    fun givenProfileBecomesUnreachableDuringCandidateRefresh_whenRefreshing_thenFailsClosed() = scope.runTest {
        val shareId = ComponentId(PKG, "$PKG.Share")
        system.users.clear()
        system.users += DeviceUser(WORK, "Work", UserKind.WORK_PROFILE, OWNER, running = true, unlocked = true)
        system.install(installedApp(PKG, WORK))
        manifests.setPackageManifest(
            PackageActivityManifest(
                scan = ActivityManifestScan(PKG, 1, Instant.fromEpochMilliseconds(2_000), "stamp", 1, DeclarationCoverage.COMPLETE),
                activities = listOf(sendActivitySummary(shareId)),
            ),
            users = setOf(WORK),
        )
        statuses.appRefreshFailures[PKG] = ReadFailure.UserNotReachable(WORK)

        val result = repository.refresh(WORK)

        assertThat(result).isEqualTo(ReadResult.Failure(ReadFailure.UserNotReachable(WORK)))
    }

    @Test
    fun givenLockedWorkProfile_whenRefreshing_thenRefusesWithoutRunningProbes() = scope.runTest {
        system.users.clear()
        system.users += DeviceUser(WORK, "Work", UserKind.WORK_PROFILE, OWNER, running = true, unlocked = false)

        val result = repository.refresh(WORK)

        assertThat(result).isEqualTo(ReadResult.Failure(ReadFailure.UserNotReachable(WORK)))
        assertThat(queryLog).isEmpty()
    }

    @Test
    fun givenValidHideAndStaleRevisionAndNewlyProtectedActivity_whenApplyingChanges_thenGuardEnforcesLiveGraph() = scope.runTest {
        val goodPkg = "com.example.good"
        val stalePkg = "com.example.stale"
        val protectedPkg = "com.example.protected"
        val goodId = ComponentId(goodPkg, "$goodPkg.Share")
        val staleId = ComponentId(stalePkg, "$stalePkg.Share")
        val protectedId = ComponentId(protectedPkg, "$protectedPkg.Share")
        val launcherAliasId = ComponentId(protectedPkg, "$protectedPkg.LauncherAlias")
        val updatedTime = Instant.fromEpochMilliseconds(2_000)

        system.users.clear()
        system.users += DeviceUser(OWNER, "Owner", UserKind.OWNER, null, running = true, unlocked = true)
        system.install(installedApp(goodPkg, OWNER, lastUpdateTime = 2_000))
        system.install(installedApp(stalePkg, OWNER, lastUpdateTime = 2_000))
        system.install(installedApp(protectedPkg, OWNER, lastUpdateTime = 2_000))
        val goodApk = InstalledApkSet(goodPkg, 1, updatedTime, "/apks/good.apk")
        val staleApkV2 = InstalledApkSet(stalePkg, 2, Instant.fromEpochMilliseconds(9_000), "/apks/stale_v2.apk")
        val protectedApk = InstalledApkSet(protectedPkg, 1, updatedTime, "/apks/protected.apk")
        system.apkSets[AppKey(goodPkg, OWNER)] = goodApk
        system.apkSets[AppKey(stalePkg, OWNER)] = staleApkV2
        system.apkSets[AppKey(protectedPkg, OWNER)] = protectedApk

        manifests.setPackageManifest(
            PackageActivityManifest(
                ActivityManifestScan(goodPkg, 1, updatedTime, goodApk.apkSetStamp(), 1, DeclarationCoverage.COMPLETE),
                listOf(sendActivitySummary(goodId)),
            ),
            users = setOf(OWNER),
        )
        manifests.setPackageManifest(
            PackageActivityManifest(
                ActivityManifestScan(stalePkg, 2, Instant.fromEpochMilliseconds(9_000), staleApkV2.apkSetStamp(), 1, DeclarationCoverage.COMPLETE),
                listOf(sendActivitySummary(staleId)),
            ),
            users = setOf(OWNER),
        )
        // Live manifest graph reveals a LauncherAlias targeting protectedId!
        manifests.setPackageManifest(
            PackageActivityManifest(
                ActivityManifestScan(protectedPkg, 1, updatedTime, protectedApk.apkSetStamp(), 1, DeclarationCoverage.COMPLETE),
                listOf(
                    sendActivitySummary(protectedId),
                    ActivityIntentSummary(
                        id = launcherAliasId,
                        targetActivity = protectedId,
                        exported = true,
                        enabledInManifest = true,
                        permission = null,
                        actionMask = ActivityActionMask.MAIN,
                        categoryMask = ActivityCategoryMask.LAUNCHER,
                        filters = listOf(
                            ActivityFilterSummary(
                                actions = setOf("android.intent.action.MAIN"),
                                categories = setOf("android.intent.category.LAUNCHER"),
                            ),
                        ),
                        hasShortcutMetadata = false,
                        hasChooserTargetService = false,
                        coverage = DeclarationCoverage.COMPLETE,
                    ),
                ),
            ),
            users = setOf(OWNER),
        )

        statuses.sendComponents(
            OWNER,
            listOf(
                ComponentStatus(ComponentDeclaration(goodId, ComponentType.ACTIVITY, true, true), ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED)),
                ComponentStatus(ComponentDeclaration(staleId, ComponentType.ACTIVITY, true, true), ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED)),
                ComponentStatus(ComponentDeclaration(protectedId, ComponentType.ACTIVITY, true, true), ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED)),
            ),
        )

        val plan = ShareChangePlan(
            user = OWNER,
            hides = listOf(
                ShareHideItem(ComponentKey(goodId, OWNER), PmSetting.DEFAULT, 1, updatedTime, goodApk.apkSetStamp(), true, true),
                ShareHideItem(ComponentKey(staleId, OWNER), PmSetting.DEFAULT, 1, updatedTime, "old-v1-stamp", true, true),
                ShareHideItem(ComponentKey(protectedId, OWNER), PmSetting.DEFAULT, 1, updatedTime, protectedApk.apkSetStamp(), true, true),
            ),
        )

        val result = repository.applyChanges(OWNER, plan)

        assertThat(statuses.requests).hasSize(1)
        assertThat(statuses.requests.single().layers).containsExactly(ControlLayer.PACKAGE_MANAGER)
        assertThat(statuses.requests.single().expectedPm).isEqualTo(PmSetting.DEFAULT)
        assertThat(result.skippedByGuard).containsExactly(staleId, protectedId)
        val byId = result.outcomes.associateBy { it.key.id }
        assertThat(byId.getValue(goodId).result).isEqualTo(ControlResult.ACHIEVED)
        assertThat(byId.getValue(goodId).state.pm).isEqualTo(PmSetting.DISABLED)
        assertThat(byId.getValue(staleId).result).isEqualTo(ControlResult.SKIPPED)
        assertThat(byId.getValue(protectedId).result).isEqualTo(ControlResult.SKIPPED)
    }

    @Test
    fun givenCombinedSharedImpactHidesSubmittedDirectly_whenApplyingChanges_thenRejectsBothInBatch() = scope.runTest {
        val idA = ComponentId("com.example.a", "com.example.a.Shared")
        val idB = ComponentId("com.example.b", "com.example.b.Shared")
        val t = Instant.fromEpochMilliseconds(2_000)

        val plan = ShareChangePlan(
            user = OWNER,
            hides = listOf(
                ShareHideItem(ComponentKey(idA, OWNER), PmSetting.DEFAULT, 1, t, "sA", true, true, isSharedImpact = true),
                ShareHideItem(ComponentKey(idB, OWNER), PmSetting.DEFAULT, 1, t, "sB", true, true, isSharedImpact = true),
            ),
        )

        val result = repository.applyChanges(OWNER, plan)

        assertThat(statuses.requests).isEmpty()
        assertThat(result.rejected.map { it.reason }).containsExactly(
            SharePlanRejectionReason.SHARED_IMPACT_FORBIDDEN_IN_BATCH,
            SharePlanRejectionReason.SHARED_IMPACT_FORBIDDEN_IN_BATCH,
        )
    }

    @Test
    fun givenMixedRestoreReinstalledAppAndDriftedPm_whenApplyingRestore_thenVerifiesAllInvariantsUnderLock() = scope.runTest {
        val pkgA = "com.example.a"
        val pkgB = "com.example.b"
        val idDefault = ComponentId(pkgA, "$pkgA.ShareDefault")
        val idEnabled = ComponentId(pkgA, "$pkgA.ShareEnabled")
        val idDrifted = ComponentId(pkgA, "$pkgA.ShareDrifted")
        val idReinstalled = ComponentId(pkgB, "$pkgB.ShareReinstalled")
        val updatedTime = Instant.fromEpochMilliseconds(2_000)
        val apkA = InstalledApkSet(pkgA, 1, updatedTime, "/apks/a.apk")
        val apkB = InstalledApkSet(pkgB, 1, updatedTime, "/apks/b.apk")

        system.users.clear()
        system.users += DeviceUser(OWNER, "Owner", UserKind.OWNER, null, running = true, unlocked = true)
        system.install(installedApp(pkgA, OWNER, lastUpdateTime = 2_000))
        system.install(installedApp(pkgB, OWNER, lastUpdateTime = 2_000))
        system.apkSets[AppKey(pkgA, OWNER)] = apkA
        system.apkSets[AppKey(pkgB, OWNER)] = apkB

        manifests.setPackageManifest(
            PackageActivityManifest(
                ActivityManifestScan(pkgA, 1, updatedTime, apkA.apkSetStamp(), 1, DeclarationCoverage.COMPLETE),
                listOf(
                    sendActivitySummary(idDefault, enabledInManifest = true),
                    sendActivitySummary(idEnabled, enabledInManifest = false),
                    sendActivitySummary(idDrifted, enabledInManifest = false),
                ),
            ),
            users = setOf(OWNER),
        )
        manifests.setPackageManifest(
            PackageActivityManifest(
                ActivityManifestScan(pkgB, 1, updatedTime, apkB.apkSetStamp(), 1, DeclarationCoverage.COMPLETE),
                listOf(sendActivitySummary(idReinstalled, enabledInManifest = true)),
            ),
            users = setOf(OWNER),
        )

        statuses.sendComponents(
            OWNER,
            listOf(
                ComponentStatus(ComponentDeclaration(idDefault, ComponentType.ACTIVITY, true, true), ControlState(PmSetting.DISABLED, IfwBlock.NOT_BLOCKED)),
                ComponentStatus(ComponentDeclaration(idEnabled, ComponentType.ACTIVITY, true, false), ControlState(PmSetting.DISABLED, IfwBlock.NOT_BLOCKED)),
                // Externally drifted from DISABLED to DEFAULT before restore!
                ComponentStatus(ComponentDeclaration(idDrifted, ComponentType.ACTIVITY, true, false), ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED)),
                ComponentStatus(ComponentDeclaration(idReinstalled, ComponentType.ACTIVITY, true, true), ControlState(PmSetting.DISABLED, IfwBlock.NOT_BLOCKED)),
            ),
        )

        liveInstallStamp = "install-stamp-live"
        recordDao.upsert(
            listOf(
                PmBlockRecordEntity(pkgA, idDefault.className, OWNER.value, 1L, PmSetting.DEFAULT, "install-stamp-live", "tok-def"),
                PmBlockRecordEntity(pkgA, idEnabled.className, OWNER.value, 2L, PmSetting.ENABLED, "install-stamp-live", "tok-en"),
                PmBlockRecordEntity(pkgA, idDrifted.className, OWNER.value, 3L, PmSetting.ENABLED, "install-stamp-live", "tok-drift"),
                PmBlockRecordEntity(pkgB, idReinstalled.className, OWNER.value, 4L, PmSetting.DEFAULT, "old-install-stamp", "tok-old"),
            ),
        )

        val plan = ShareChangePlan(
            user = OWNER,
            restores = listOf(
                ShareRestoreItem(ComponentKey(idDefault, OWNER), PmSetting.DEFAULT, "tok-def", 1, updatedTime, apkA.apkSetStamp(), true, true),
                ShareRestoreItem(ComponentKey(idEnabled, OWNER), PmSetting.ENABLED, "tok-en", 1, updatedTime, apkA.apkSetStamp(), true, false),
                ShareRestoreItem(ComponentKey(idDrifted, OWNER), PmSetting.ENABLED, "tok-drift", 1, updatedTime, apkA.apkSetStamp(), true, false),
                ShareRestoreItem(ComponentKey(idReinstalled, OWNER), PmSetting.DEFAULT, "tok-old", 1, updatedTime, apkB.apkSetStamp(), true, true),
            ),
        )

        val result = repository.applyChanges(OWNER, plan)

        assertThat(statuses.requests.map { it.goal }).containsExactly(ControlGoal.UNBLOCK, ControlGoal.ENABLE_EXPLICIT)
        assertThat(statuses.requests.all { it.layers == setOf(ControlLayer.PACKAGE_MANAGER) }).isTrue()
        assertThat(result.skippedByGuard).containsExactly(idDrifted, idReinstalled)
        val byId = result.outcomes.associateBy { it.key.id }
        assertThat(byId.getValue(idDefault).state.pm).isEqualTo(PmSetting.DEFAULT)
        assertThat(byId.getValue(idEnabled).state.pm).isEqualTo(PmSetting.ENABLED)
        assertThat(byId.getValue(idDrifted).result).isEqualTo(ControlResult.SKIPPED)
        assertThat(byId.getValue(idDrifted).state.pm).isEqualTo(PmSetting.DEFAULT)
        assertThat(byId.getValue(idReinstalled).result).isEqualTo(ControlResult.SKIPPED)
    }

    @Test
    fun givenShellOnlyChannel_whenApplyingHide_thenGuardSkipsAllWrites() = scope.runTest {
        channel.setState(ChannelState.Ready(PrivilegedIdentity.SHELL))
        val id = ComponentId(PKG, "$PKG.Share")
        val updatedTime = Instant.fromEpochMilliseconds(2_000)
        val apk = InstalledApkSet(PKG, 1, updatedTime, "/apks/pkg.apk")
        system.users.clear()
        val ownerUser = DeviceUser(OWNER, "Owner", UserKind.OWNER, null, running = true, unlocked = true)
        system.users += ownerUser
        deviceUsers.systemUsers = listOf(ownerUser)
        system.install(installedApp(PKG, OWNER, lastUpdateTime = 2_000))
        system.apkSets[AppKey(PKG, OWNER)] = apk
        manifests.setPackageManifest(
            PackageActivityManifest(
                ActivityManifestScan(PKG, 1, updatedTime, apk.apkSetStamp(), 1, DeclarationCoverage.COMPLETE),
                listOf(sendActivitySummary(id)),
            ),
            users = setOf(OWNER),
        )
        statuses.sendComponents(
            OWNER,
            listOf(ComponentStatus(ComponentDeclaration(id, ComponentType.ACTIVITY, true, true), ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED))),
        )

        val plan = ShareChangePlan(
            user = OWNER,
            hides = listOf(ShareHideItem(ComponentKey(id, OWNER), PmSetting.DEFAULT, 1, updatedTime, apk.apkSetStamp(), true, true)),
        )

        val result = repository.applyChanges(OWNER, plan)
        assertThat(result.skippedByGuard).containsExactly(id)
        assertThat(result.outcomes.single().result).isEqualTo(ControlResult.SKIPPED)
    }

    @Test
    fun givenLateChannelSwitchOrApkUpdateBeforePmCommit_whenApplyingHide_thenPreDispatchGuardAbortsWrite() = scope.runTest {
        val idA = ComponentId("com.example.late", "com.example.late.Share")
        val idB = ComponentId("com.example.updated", "com.example.updated.Share")
        val t = Instant.fromEpochMilliseconds(2_000)
        val apkA = InstalledApkSet("com.example.late", 1, t, "/apks/late.apk")
        val apkB = InstalledApkSet("com.example.updated", 1, t, "/apks/updated_v1.apk")
        system.users.clear()
        system.users += DeviceUser(OWNER, "Owner", UserKind.OWNER, null, running = true, unlocked = true)
        system.install(installedApp("com.example.late", OWNER, lastUpdateTime = 2_000))
        system.install(installedApp("com.example.updated", OWNER, lastUpdateTime = 2_000))
        system.apkSets[AppKey("com.example.late", OWNER)] = apkA
        system.apkSets[AppKey("com.example.updated", OWNER)] = apkB
        manifests.setPackageManifest(
            PackageActivityManifest(
                ActivityManifestScan("com.example.late", 1, t, apkA.apkSetStamp(), 1, DeclarationCoverage.COMPLETE),
                listOf(sendActivitySummary(idA)),
            ),
            users = setOf(OWNER),
        )
        manifests.setPackageManifest(
            PackageActivityManifest(
                ActivityManifestScan("com.example.updated", 1, t, apkB.apkSetStamp(), 1, DeclarationCoverage.COMPLETE),
                listOf(sendActivitySummary(idB)),
            ),
            users = setOf(OWNER),
        )
        statuses.sendComponents(
            OWNER,
            listOf(
                ComponentStatus(ComponentDeclaration(idA, ComponentType.ACTIVITY, true, true), ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED)),
                ComponentStatus(ComponentDeclaration(idB, ComponentType.ACTIVITY, true, true), ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED)),
            ),
        )

        // Simulate late ROOT -> SHELL downgrade for pkg A, and in-place APK update for pkg B,
        // right between selectPmChanges and canCommitPmWrite.
        statuses.beforePmCommit = { app ->
            when (app.packageName) {
                "com.example.late" -> channel.setState(ChannelState.Ready(PrivilegedIdentity.SHELL))

                "com.example.updated" -> system.apkSets[app] = InstalledApkSet(
                    "com.example.updated",
                    2,
                    Instant.fromEpochMilliseconds(9_000),
                    "/apks/updated_v2.apk",
                )
            }
        }

        val planA = ShareChangePlan(
            user = OWNER,
            hides = listOf(ShareHideItem(ComponentKey(idA, OWNER), PmSetting.DEFAULT, 1, t, apkA.apkSetStamp(), true, true)),
        )
        val resultA = repository.applyChanges(OWNER, planA)
        assertThat(resultA.outcomes.single().result).isEqualTo(ControlResult.SKIPPED)
        assertThat(resultA.skippedByGuard).containsExactly(idA)

        // Restore ROOT channel to test APK-update abort independently.
        channel.setState(ChannelState.Ready(PrivilegedIdentity.ROOT))
        val planB = ShareChangePlan(
            user = OWNER,
            hides = listOf(ShareHideItem(ComponentKey(idB, OWNER), PmSetting.DEFAULT, 1, t, apkB.apkSetStamp(), true, true)),
        )
        val resultB = repository.applyChanges(OWNER, planB)
        assertThat(resultB.outcomes.single().result).isEqualTo(ControlResult.SKIPPED)
        assertThat(resultB.skippedByGuard).containsExactly(idB)
    }

    @Test
    fun givenViewOnlyActivityWithoutShareFilter_whenApplyingSingleSharedHide_thenGuardRejectsWrite() = scope.runTest {
        val id = ComponentId(PKG, "$PKG.ViewerOnly")
        val t = Instant.fromEpochMilliseconds(2_000)
        val apk = InstalledApkSet(PKG, 1, t, "/apks/pkg.apk")
        system.users.clear()
        val ownerUser = DeviceUser(OWNER, "Owner", UserKind.OWNER, null, running = true, unlocked = true)
        system.users += ownerUser
        deviceUsers.systemUsers = listOf(ownerUser)
        system.install(installedApp(PKG, OWNER, lastUpdateTime = 2_000))
        system.apkSets[AppKey(PKG, OWNER)] = apk
        val viewOnly = ActivityIntentSummary(
            id = id,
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
        manifests.setPackageManifest(
            PackageActivityManifest(
                ActivityManifestScan(PKG, 1, t, apk.apkSetStamp(), 1, DeclarationCoverage.COMPLETE),
                listOf(viewOnly),
            ),
            users = setOf(OWNER),
        )
        statuses.sendComponents(
            OWNER,
            listOf(ComponentStatus(ComponentDeclaration(id, ComponentType.ACTIVITY, true, true), ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED))),
        )

        val plan = ShareChangePlan(
            user = OWNER,
            hides = listOf(
                ShareHideItem(ComponentKey(id, OWNER), PmSetting.DEFAULT, 1, t, apk.apkSetStamp(), true, true, isSharedImpact = true),
            ),
        )

        val result = repository.applyChanges(OWNER, plan)
        assertThat(result.skippedByGuard).containsExactly(id)
        assertThat(result.outcomes.single().result).isEqualTo(ControlResult.SKIPPED)
    }

    @Test
    fun givenSuccessfulRestore_whenApplyingChanges_thenReRunsFixedProbesImmediately() = scope.runTest {
        val id = ComponentId(PKG, "$PKG.Share")
        val t = Instant.fromEpochMilliseconds(2_000)
        val apk = InstalledApkSet(PKG, 1, t, "/apks/pkg.apk")
        system.users.clear()
        val ownerUser = DeviceUser(OWNER, "Owner", UserKind.OWNER, null, running = true, unlocked = true)
        system.users += ownerUser
        deviceUsers.systemUsers = listOf(ownerUser)
        system.install(installedApp(PKG, OWNER, lastUpdateTime = 2_000))
        system.apkSets[AppKey(PKG, OWNER)] = apk
        manifests.setPackageManifest(
            PackageActivityManifest(
                ActivityManifestScan(PKG, 1, t, apk.apkSetStamp(), 1, DeclarationCoverage.COMPLETE),
                listOf(sendActivitySummary(id)),
            ),
            users = setOf(OWNER),
        )
        statuses.sendComponents(
            OWNER,
            listOf(ComponentStatus(ComponentDeclaration(id, ComponentType.ACTIVITY, true, true), ControlState(PmSetting.DISABLED, IfwBlock.NOT_BLOCKED))),
        )
        liveInstallStamp = "install-stamp-1"
        recordDao.upsert(
            listOf(PmBlockRecordEntity(PKG, id.className, OWNER.value, 1L, PmSetting.DEFAULT, "install-stamp-1", "tok-1")),
        )
        var restored = false
        queryHandler = { action, mime, user ->
            val matches = if (restored && action == "android.intent.action.SEND" && mime == "text/plain") {
                listOf(ResolvedActivityMatch(id, user, null, true, null, 0, 0, "Share", null))
            } else {
                emptyList()
            }
            ReadResult.Success(ActivityQueryResult(matches, ResolutionContext.LOCAL_PM))
        }
        // First refresh captures negative probe while component is DISABLED.
        val before = repository.refresh(OWNER).getOrNull()!!
        assertThat(before.matchesByComponent).isEmpty()

        // Apply restore; simulate PM now resolving the restored component during post-apply probe.
        restored = true
        queryLog.clear()
        val plan = ShareChangePlan(
            user = OWNER,
            restores = listOf(
                ShareRestoreItem(ComponentKey(id, OWNER), PmSetting.DEFAULT, "tok-1", 1, t, apk.apkSetStamp(), true, true),
            ),
        )
        val applyResult = repository.applyChanges(OWNER, plan)

        assertThat(applyResult.outcomes.single().result).isEqualTo(ControlResult.ACHIEVED)
        assertThat(queryLog).hasSize(ShareProbe.entries.size)
        val observed = repository.observeSnapshot(OWNER).first()
        assertThat(observed.probeSnapshot?.matchesByComponent?.keys).containsExactly(id)
    }

    @Test
    fun givenWorkProfileLockedOnRefresh_whenRefreshing_thenRefreshesDeviceUsersCache() = scope.runTest {
        system.users.clear()
        system.users += DeviceUser(WORK, "Work", UserKind.WORK_PROFILE, OWNER, running = true, unlocked = false)
        val refreshBefore = deviceUsers.refreshCount

        val result = repository.refresh(WORK)

        assertThat(result).isEqualTo(ReadResult.Failure(ReadFailure.UserNotReachable(WORK)))
        assertThat(deviceUsers.refreshCount).isGreaterThan(refreshBefore)
    }

    @Test
    fun givenStaleRootStateFlowWhenExecutorIdentityIsShell_whenApplyingHide_thenPreDispatchGuardAborts() = scope.runTest {
        val id = ComponentId(PKG, "$PKG.Share")
        val t = Instant.fromEpochMilliseconds(2_000)
        val apk = InstalledApkSet(PKG, 1, t, "/apks/pkg.apk")
        system.users.clear()
        system.users += DeviceUser(OWNER, "Owner", UserKind.OWNER, null, running = true, unlocked = true)
        system.install(installedApp(PKG, OWNER, lastUpdateTime = 2_000))
        system.apkSets[AppKey(PKG, OWNER)] = apk
        manifests.setPackageManifest(
            PackageActivityManifest(
                ActivityManifestScan(PKG, 1, t, apk.apkSetStamp(), 1, DeclarationCoverage.COMPLETE),
                listOf(sendActivitySummary(id)),
            ),
            users = setOf(OWNER),
        )
        statuses.sendComponents(
            OWNER,
            listOf(ComponentStatus(ComponentDeclaration(id, ComponentType.ACTIVITY, true, true), ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED))),
        )
        // channel.state still reports ROOT, while the live executor transport has switched to SHELL.
        statuses.liveChannelIdentity = { PrivilegedIdentity.SHELL }

        val plan = ShareChangePlan(
            user = OWNER,
            hides = listOf(ShareHideItem(ComponentKey(id, OWNER), PmSetting.DEFAULT, 1, t, apk.apkSetStamp(), true, true)),
        )
        val result = repository.applyChanges(OWNER, plan)

        assertThat(result.outcomes.single().result).isEqualTo(ControlResult.SKIPPED)
        assertThat(result.skippedByGuard).containsExactly(id)
    }

    @Test
    fun givenWorkProfileLocksRightBeforePmCommit_whenApplyingHide_thenPreDispatchGuardAborts() = scope.runTest {
        val id = ComponentId(PKG, "$PKG.Share")
        val t = Instant.fromEpochMilliseconds(2_000)
        val apk = InstalledApkSet(PKG, 1, t, "/apks/pkg.apk")
        system.users.clear()
        system.users += DeviceUser(WORK, "Work", UserKind.WORK_PROFILE, OWNER, running = true, unlocked = true)
        system.install(installedApp(PKG, WORK, lastUpdateTime = 2_000))
        system.apkSets[AppKey(PKG, WORK)] = apk
        manifests.setPackageManifest(
            PackageActivityManifest(
                ActivityManifestScan(PKG, 1, t, apk.apkSetStamp(), 1, DeclarationCoverage.COMPLETE),
                listOf(sendActivitySummary(id)),
            ),
            users = setOf(WORK),
        )
        statuses.sendComponents(
            WORK,
            listOf(ComponentStatus(ComponentDeclaration(id, ComponentType.ACTIVITY, true, true), ControlState(PmSetting.DEFAULT, IfwBlock.NOT_BLOCKED))),
        )
        statuses.beforePmCommit = {
            system.users.clear()
            system.users += DeviceUser(WORK, "Work", UserKind.WORK_PROFILE, OWNER, running = true, unlocked = false)
        }

        val plan = ShareChangePlan(
            user = WORK,
            hides = listOf(ShareHideItem(ComponentKey(id, WORK), PmSetting.DEFAULT, 1, t, apk.apkSetStamp(), true, true)),
        )
        val result = repository.applyChanges(WORK, plan)

        assertThat(result.outcomes.single().result).isEqualTo(ControlResult.SKIPPED)
        assertThat(result.skippedByGuard).containsExactly(id)
    }

    @Test
    fun givenWorkProfileQueryReturnsUnreachableWhileUserStillListedUnlocked_whenRefreshing_thenObservedSnapshotMarksUnreachable() = scope.runTest {
        val workUser = DeviceUser(WORK, "Work", UserKind.WORK_PROFILE, OWNER, running = true, unlocked = true)
        system.users.clear()
        system.users += workUser
        deviceUsers.systemUsers = listOf(workUser)
        queryHandler = { _, _, _ -> ReadResult.Failure(ReadFailure.UserNotReachable(WORK)) }

        val refreshResult = repository.refresh(WORK)
        assertThat(refreshResult).isEqualTo(ReadResult.Failure(ReadFailure.UserNotReachable(WORK)))

        val observed = repository.observeSnapshot(WORK).first()
        assertThat(observed.lastRefreshUnreachable).isTrue()
        assertThat(
            resolveProfileAccess(WORK, OWNER, observed.deviceUsers, observed.channelState, observed.lastRefreshUnreachable),
        ).isEqualTo(ProfileAccess.UNREACHABLE)

        // Subsequent successful refresh clears the unreachable flag.
        queryHandler = { _, _, _ -> ReadResult.Success(ActivityQueryResult(emptyList(), ResolutionContext.PRIVILEGED_PM)) }
        assertThat(repository.refresh(WORK)).isInstanceOf(ReadResult.Success::class.java)
        assertThat(repository.observeSnapshot(WORK).first().lastRefreshUnreachable).isFalse()
    }

    @Test
    fun givenOlderRefreshFinishesAfterRestorePostApplyProbe_whenPublishing_thenDoesNotOverwriteNewerProbe() = scope.runTest {
        val id = ComponentId(PKG, "$PKG.Share")
        val t = Instant.fromEpochMilliseconds(2_000)
        val apk = InstalledApkSet(PKG, 1, t, "/apks/pkg.apk")
        val ownerUser = DeviceUser(OWNER, "Owner", UserKind.OWNER, null, running = true, unlocked = true)
        system.users.clear()
        system.users += ownerUser
        deviceUsers.systemUsers = listOf(ownerUser)
        system.install(installedApp(PKG, OWNER, lastUpdateTime = 2_000))
        system.apkSets[AppKey(PKG, OWNER)] = apk
        manifests.setPackageManifest(
            PackageActivityManifest(
                ActivityManifestScan(PKG, 1, t, apk.apkSetStamp(), 1, DeclarationCoverage.COMPLETE),
                listOf(sendActivitySummary(id)),
            ),
            users = setOf(OWNER),
        )
        statuses.sendComponents(
            OWNER,
            listOf(ComponentStatus(ComponentDeclaration(id, ComponentType.ACTIVITY, true, true), ControlState(PmSetting.DISABLED, IfwBlock.NOT_BLOCKED))),
        )
        liveInstallStamp = "install-stamp-1"
        recordDao.upsert(
            listOf(PmBlockRecordEntity(PKG, id.className, OWNER.value, 1L, PmSetting.DEFAULT, "install-stamp-1", "tok-1")),
        )

        val slowRefreshGate = CompletableDeferred<Unit>()
        val probeCaptured = CompletableDeferred<Unit>()
        var restored = false
        queryHandler = { action, mime, user ->
            val matches = if (restored && action == "android.intent.action.SEND" && mime == "text/plain") {
                listOf(ResolvedActivityMatch(id, user, null, true, null, 0, 0, "Share", null))
            } else {
                emptyList()
            }
            ReadResult.Success(ActivityQueryResult(matches, ResolutionContext.LOCAL_PM))
        }
        // Delay the candidate status refresh inside the older regular refresh AFTER its probes run.
        val blockingStatuses = object : ComponentStatusRepository by statuses {
            override suspend fun refresh(app: AppKey): ReadResult<Unit> {
                probeCaptured.complete(Unit)
                slowRefreshGate.await()
                return statuses.refresh(app)
            }
        }
        val concurrentRepo = LocalShareTargetRepository(
            selfPackageName = SELF_PKG,
            ownUser = OWNER,
            activityManifests = manifests,
            activityResolver = resolver,
            componentStatuses = blockingStatuses,
            pmBlocks = pmBlocks,
            deviceUsers = deviceUsers,
            installedApps = installedApps,
            privilegedChannel = channel,
            systemReader = system,
            operationRecorder = recorder,
            controlActivity = controlActivity,
            readInstallationStamp = { liveInstallStamp },
            clock = object : Clock {
                override fun now(): Instant = Instant.fromEpochMilliseconds(10_000)
            },
            ioDispatcher = dispatcher,
        )

        // 1. Start older refresh; let it capture empty probes and pause before candidate status refresh.
        val olderRefresh = async { concurrentRepo.refresh(OWNER) }
        probeCaptured.await()

        // 2. Restore succeeds and publishes newer post-apply probe containing `id`.
        restored = true
        val plan = ShareChangePlan(
            user = OWNER,
            restores = listOf(ShareRestoreItem(ComponentKey(id, OWNER), PmSetting.DEFAULT, "tok-1", 1, t, apk.apkSetStamp(), true, true)),
        )
        assertThat(concurrentRepo.applyChanges(OWNER, plan).outcomes.single().result).isEqualTo(ControlResult.ACHIEVED)
        assertThat(concurrentRepo.observeSnapshot(OWNER).first().probeSnapshot?.matchesByComponent?.keys).containsExactly(id)

        // 3. Release older refresh; it must NOT overwrite the newer post-apply probe snapshot.
        slowRefreshGate.complete(Unit)
        olderRefresh.await()
        assertThat(concurrentRepo.observeSnapshot(OWNER).first().probeSnapshot?.matchesByComponent?.keys).containsExactly(id)
    }

    private fun sendActivitySummary(
        id: ComponentId,
        enabledInManifest: Boolean = true,
    ) = ActivityIntentSummary(
        id = id,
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
}
