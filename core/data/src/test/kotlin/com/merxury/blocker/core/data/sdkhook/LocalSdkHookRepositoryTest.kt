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

package com.merxury.blocker.core.data.sdkhook

import androidx.datastore.core.DataStore
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.data.device.SdkCodeResult
import com.merxury.blocker.core.datastore.SdkHookPreferences
import com.merxury.blocker.core.datastore.SdkHookPreferencesDataSource
import com.merxury.blocker.core.datastore.test.InMemoryDataStore
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.sdk.SdkDexCoverage
import com.merxury.blocker.core.model.sdk.SdkEntryPoint
import com.merxury.blocker.core.model.sdk.SdkEvidence
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.model.sdk.SdkHookToggleResult
import com.merxury.blocker.core.model.sdk.SdkInitSpec
import com.merxury.blocker.core.model.sdk.SdkInitialization
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.model.sdk.SdkMatchClause
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkStartup
import com.merxury.blocker.core.model.system.AppEnabledSetting
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.sdkhook.contract.HookResolutionMode
import com.merxury.blocker.core.sdkhook.contract.PackageHookPolicy
import com.merxury.blocker.core.sdkhook.contract.RuntimeApkFile
import com.merxury.blocker.core.sdkhook.contract.SdkHookContract
import com.merxury.blocker.core.sdkhook.contract.computeRuntimeTargetIdentity
import com.merxury.blocker.core.sdkhook.contract.encodePackageHookPolicy
import com.merxury.blocker.core.sdkhook.contract.isValidPackageName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Before
import org.junit.Test
import java.io.IOException
import kotlin.time.Instant

class LocalSdkHookRepositoryTest {
    private lateinit var store: FailingDataStore
    private lateinit var prefs: SdkHookPreferencesDataSource
    private lateinit var client: FakeExtensionClient
    private lateinit var repository: LocalSdkHookRepository
    private val ownerApp = installedApp(packageName = "com.example.target", userId = UserId.SYSTEM, firstInstallMs = 1_000L)
    private val workApp = installedApp(packageName = "com.example.target", userId = UserId(10), firstInstallMs = 1_000L)
    private val runtimeIdentity = checkNotNull(
        computeRuntimeTargetIdentity(10123, listOf(RuntimeApkFile("base.apk", 1024L, 2_000L))),
    )
    private var liveInstall: LiveInstallIdentity? = LiveInstallIdentity(
        signers = "signer-a",
        firstInstallTimeMs = 1_000L,
        versionCode = 1L,
        runtimeTargetIdentity = runtimeIdentity,
    )
    private val adsMatch = sdkMatch("com.example.ads", "Lcom/example/ads/AdsSdk;->init()V")
    private val trackerMatch = sdkMatch("com.example.tracker", "Lcom/example/tracker/Tracker;->init()V")

    @Before
    fun setUp() {
        store = FailingDataStore(InMemoryDataStore(SdkHookPreferences.getDefaultInstance()))
        prefs = SdkHookPreferencesDataSource(store)
        client = FakeExtensionClient()
        repository = LocalSdkHookRepository(
            preferences = prefs,
            extensionClient = client,
            liveInstallLookup = { liveInstall },
            ownUserIdProvider = { UserId.SYSTEM },
        )
    }

    /** A repository that has not talked to the Extension Pack yet. */
    private fun restartedRepository() = LocalSdkHookRepository(
        preferences = prefs,
        extensionClient = client,
        liveInstallLookup = { liveInstall },
        ownUserIdProvider = { UserId.SYSTEM },
    )

    @Test
    fun givenReadyExtension_whenProbingExtensionStatus_thenSendsValidPackageName() = runTest {
        val status = repository.probeExtensionStatus()

        assertThat(status).isEqualTo(SdkHookExtensionStatus.Ready)
        assertThat(client.statusCalls).hasSize(1)
        assertThat(isValidPackageName(client.statusCalls.single())).isTrue()
    }

    @Test
    fun givenReadyExtension_whenBlockingAndUnblockingSdk_thenPersistsAndSyncsPolicy() = runTest {
        val scan = scanResult(matches = listOf(adsMatch))

        val blockResult = repository.setSdkBlocked(ownerApp, scan, adsMatch, blocked = true)
        assertThat(blockResult).isEqualTo(SdkHookToggleResult.Applied)
        assertThat(client.syncedPolicies).hasSize(1)
        assertThat(client.syncedPolicies.last().blockedSdks.map { it.sdkId }).containsExactly("com.example.ads")
        assertThat(repository.observeAppState(ownerApp.key).first().blockedSdkIds).containsExactly("com.example.ads")

        val unblockResult = repository.setSdkBlocked(ownerApp, scan, adsMatch, blocked = false)
        assertThat(unblockResult).isEqualTo(SdkHookToggleResult.Applied)
        assertThat(client.syncedPolicies).hasSize(2)
        assertThat(client.syncedPolicies.last().blockedSdks).isEmpty()
        assertThat(repository.observeAppState(ownerApp.key).first().blockedSdkIds).isEmpty()
    }

    @Test
    fun givenAppOutOfScope_whenRequestingScope_thenPublishesAnswerAndSkipsOtherProfiles() = runTest {
        client.nextStatus = SdkHookExtensionStatus.OutOfScope
        assertThat(repository.requestScope(ownerApp.key)).isEqualTo(SdkHookExtensionStatus.OutOfScope)
        assertThat(repository.observeAppState(ownerApp.key).first().status).isEqualTo(SdkHookExtensionStatus.OutOfScope)

        client.nextStatus = SdkHookExtensionStatus.Ready
        assertThat(repository.requestScope(ownerApp.key)).isEqualTo(SdkHookExtensionStatus.Ready)
        assertThat(repository.observeAppState(ownerApp.key).first().status).isEqualTo(SdkHookExtensionStatus.Ready)

        assertThat(repository.requestScope(workApp.key)).isEqualTo(SdkHookExtensionStatus.UnsupportedProfile)
        assertThat(client.scopeRequests).containsExactly("com.example.target", "com.example.target")
    }

    @Test
    fun givenAppLeftScope_whenAllowingOneOfItsSdks_thenKeepsOnlyTheOtherBlock() = runTest {
        val scan = scanResult(matches = listOf(adsMatch, trackerMatch))
        repository.setSdkBlocked(ownerApp, scan, adsMatch, blocked = true)
        repository.setSdkBlocked(ownerApp, scan, trackerMatch, blocked = true)
        client.nextStatus = SdkHookExtensionStatus.OutOfScope

        assertThat(restartedRepository().setSdkBlocked(ownerApp, scan, adsMatch, blocked = false))
            .isEqualTo(SdkHookToggleResult.Applied)
        assertThat(client.publishedBlockedSdkIds).containsExactly("com.example.tracker")
        assertThat(repository.observeAppState(ownerApp.key).first().blockedSdkIds).containsExactly("com.example.tracker")

        assertThat(restartedRepository().setSdkBlocked(ownerApp, scan, adsMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.BlockedByStatus(SdkHookExtensionStatus.OutOfScope))
    }

    @Test
    fun givenReinstalledExtensionPack_whenAllowingOneSdk_thenSavesItWithoutSyncing() = runTest {
        val scan = scanResult(matches = listOf(adsMatch, trackerMatch))
        repository.setSdkBlocked(ownerApp, scan, adsMatch, blocked = true)
        repository.setSdkBlocked(ownerApp, scan, trackerMatch, blocked = true)
        client.nextStatus = SdkHookExtensionStatus.OutOfScope
        client.publishedRevision = null
        client.publishedBlockedSdkIds = emptySet()
        client.publishedPolicyJson = null

        assertThat(repository.setSdkBlocked(ownerApp, scan, adsMatch, blocked = false)).isEqualTo(SdkHookToggleResult.Applied)
        assertThat(client.syncedPolicies).hasSize(2)
        assertThat(prefs.getIntent(ownerApp.key)?.blockedSdkIds).containsExactly("com.example.tracker")
    }

    @Test
    fun givenAnotherSdkUnreadable_whenAllowingOneSdk_thenKeepsTheOtherBlockAsPublished() = runTest {
        val scan = scanResult(matches = listOf(adsMatch, trackerMatch))
        repository.setSdkBlocked(ownerApp, scan, adsMatch, blocked = true)
        repository.setSdkBlocked(ownerApp, scan, trackerMatch, blocked = true)
        val published = client.syncedPolicies.last().blockedSdks.single { it.sdkId == "com.example.tracker" }

        val unreadable = scanResult(matches = listOf(adsMatch, trackerMatch.copy(startupMetadataReadable = false)))
        assertThat(repository.setSdkBlocked(ownerApp, unreadable, adsMatch, blocked = false)).isEqualTo(SdkHookToggleResult.Applied)
        assertThat(client.syncedPolicies.last().blockedSdks).containsExactly(published)
    }

    @Test
    fun givenStaleOrMismatchedScan_whenToggling_thenRejectsWithoutClearingValidPolicy() = runTest {
        val validScan = scanResult(matches = listOf(adsMatch))
        assertThat(repository.setSdkBlocked(ownerApp, validScan, adsMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.Applied)

        // Match absent from scan
        val emptyScan = scanResult(matches = emptyList())
        assertThat(repository.setSdkBlocked(ownerApp, emptyScan, adsMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.StaleScan)

        // Missing signers / lightweight scan must be rejected as stale.
        val missingSignersScan = scanResult(matches = listOf(adsMatch), signers = "")
        assertThat(repository.setSdkBlocked(ownerApp, missingSignersScan, adsMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.StaleScan)

        val lightScan = scanResult(matches = listOf(adsMatch), startupScanned = false)
        assertThat(repository.setSdkBlocked(ownerApp, lightScan, adsMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.StaleScan)

        // Stored intent and remote policy remain untouched.
        assertThat(prefs.getIntent(ownerApp.key)?.blockedSdkIds).containsExactly("com.example.ads")
        assertThat(client.syncedPolicies).hasSize(1)

        // Cold-start / offline verified catalog (fresh=false, recognitionRevision=null) still works.
        val offlineMatch = adsMatch.copy(recognitionRevision = null)
        val offlineScan = scanResult(matches = listOf(offlineMatch), fresh = false)
        assertThat(repository.setSdkBlocked(ownerApp, offlineScan, offlineMatch, blocked = false))
            .isEqualTo(SdkHookToggleResult.Applied)
        assertThat(prefs.getIntent(ownerApp.key)).isNull()
    }

    @Test
    fun givenDelayedRefreshFromOlderInstall_whenReinstalled_thenDoesNotEraseNewInstallIntent() = runTest {
        val oldApp = ownerApp
        val oldScan = scanResult(matches = listOf(adsMatch), signers = "signer-a", firstInstallMs = 1_000L)

        // Reinstall app and block SDK on the new installation.
        val newApp = installedApp("com.example.target", UserId.SYSTEM, firstInstallMs = 9_999L)
        liveInstall = LiveInstallIdentity(
            signers = "signer-b",
            firstInstallTimeMs = 9_999L,
            versionCode = 1L,
            runtimeTargetIdentity = runtimeIdentity,
        )
        val newScan = scanResult(matches = listOf(adsMatch), signers = "signer-b", firstInstallMs = 9_999L)
        assertThat(repository.setSdkBlocked(newApp, newScan, adsMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.Applied)

        // Delayed refresh carrying the old install snapshot must NOT invalidate or clear.
        val status = repository.refreshAndReconcile(oldApp, oldScan)
        assertThat(status).isEqualTo(SdkHookExtensionStatus.Ready)
        assertThat(prefs.getIntent(ownerApp.key)?.blockedSdkIds).containsExactly("com.example.ads")
        assertThat(client.syncedPolicies).hasSize(1)
    }

    @Test
    fun givenLightweightScanOrTemporaryUnreadableSdk_whenRefreshingOrToggling_thenPreservesUnrelatedProtection() = runTest {
        val fullScan = scanResult(matches = listOf(adsMatch, trackerMatch))
        assertThat(repository.setSdkBlocked(ownerApp, fullScan, adsMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.Applied)

        // Lightweight scan must NOT clear remote policy.
        val lightScan = scanResult(matches = listOf(adsMatch, trackerMatch), startupScanned = false)
        assertThat(repository.refreshAndReconcile(ownerApp, lightScan)).isEqualTo(SdkHookExtensionStatus.Ready)
        assertThat(client.syncedPolicies).hasSize(1)

        // Temporary startup metadata failure on adsMatch must NOT drop adsMatch when toggling trackerMatch.
        val partialScan = scanResult(matches = listOf(adsMatch.copy(startupMetadataReadable = false), trackerMatch))
        assertThat(repository.setSdkBlocked(ownerApp, partialScan, trackerMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.Failed)
        assertThat(prefs.getIntent(ownerApp.key)?.blockedSdkIds).containsExactly("com.example.ads")
        assertThat(client.syncedPolicies).hasSize(1)
    }

    @Test
    fun givenDataStoreWriteFailureAfterRemoteCommit_whenToggling_thenRollsBackRemoteAndReturnsFailed() = runTest {
        val scan = scanResult(matches = listOf(adsMatch))
        store.failWrites = true

        val result = repository.setSdkBlocked(ownerApp, scan, adsMatch, blocked = true)
        assertThat(result).isEqualTo(SdkHookToggleResult.Failed)
        assertThat(prefs.getIntent(ownerApp.key)).isNull()
        // First sync committed block, second sync rolled back to clear.
        assertThat(client.syncedPolicies).hasSize(2)
        assertThat(client.syncedPolicies.last().blockedSdks).isEmpty()
    }

    @Test
    fun givenCallerCancelledDuringRemoteUnblock_whenReconciling_thenPreservesCommittedUnblock() = runTest {
        val scan = scanResult(matches = listOf(adsMatch))
        assertThat(repository.setSdkBlocked(ownerApp, scan, adsMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.Applied)

        var callerJob: Job? = null
        val cancellingClient = object : SdkHookExtensionClient by client {
            override suspend fun syncPolicy(policy: PackageHookPolicy): ExtensionBridgeReply = withContext(Dispatchers.IO) {
                val reply = client.syncPolicy(policy)
                // Simulate screen navigation cancelling the caller coroutine right after remote commit.
                callerJob?.cancel(CancellationException("screen popped"))
                reply
            }
        }
        val cancelRepo = LocalSdkHookRepository(
            preferences = prefs,
            extensionClient = cancellingClient,
            liveInstallLookup = { liveInstall },
            ownUserIdProvider = { UserId.SYSTEM },
        )

        callerJob = launch {
            cancelRepo.setSdkBlocked(ownerApp, scan, adsMatch, blocked = false)
        }
        callerJob.join()

        // Local intent must reflect the committed unblock, and subsequent reconciliation must NOT re-block.
        assertThat(prefs.getIntent(ownerApp.key)).isNull()
        assertThat(client.publishedBlockedSdkIds).isEmpty()
        assertThat(repository.refreshAndReconcile(ownerApp, scan)).isEqualTo(SdkHookExtensionStatus.Ready)
        assertThat(client.publishedBlockedSdkIds).isEmpty()
    }

    @Test
    fun givenExtensionNotInstalled_whenToggling_thenDoesNotPersistAndReturnsBlockedByStatus() = runTest {
        client.nextStatus = SdkHookExtensionStatus.NotInstalled
        client.syncApplied = false
        val scan = scanResult(matches = listOf(adsMatch))

        val result = repository.setSdkBlocked(ownerApp, scan, adsMatch, blocked = true)
        assertThat(result).isEqualTo(SdkHookToggleResult.BlockedByStatus(SdkHookExtensionStatus.NotInstalled))
        assertThat(prefs.getIntent(ownerApp.key)).isNull()
    }

    @Test
    fun givenWorkProfileApp_whenObservingRefreshingOrToggling_thenReturnsUnsupportedProfileWithoutIpc() = runTest {
        val workMatch = adsMatch.copy(app = workApp.key)
        val workScan = scanResult(matches = listOf(workMatch))

        assertThat(repository.observeAppState(workApp.key).first().status)
            .isEqualTo(SdkHookExtensionStatus.UnsupportedProfile)
        assertThat(repository.refreshAndReconcile(workApp, workScan))
            .isEqualTo(SdkHookExtensionStatus.UnsupportedProfile)
        assertThat(repository.setSdkBlocked(workApp, workScan, workMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.BlockedByStatus(SdkHookExtensionStatus.UnsupportedProfile))
        assertThat(client.statusCalls).isEmpty()
        assertThat(client.syncedPolicies).isEmpty()
    }

    @Test
    fun givenReinstalledTarget_whenRefreshing_thenClearsStaleIntentAndIssuesSingleRemoteClear() = runTest {
        val initialScan = scanResult(matches = listOf(adsMatch), signers = "signer-a", firstInstallMs = 1_000L)
        assertThat(repository.setSdkBlocked(ownerApp, initialScan, adsMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.Applied)

        val reinstalledApp = installedApp("com.example.target", UserId.SYSTEM, firstInstallMs = 9_999L)
        liveInstall = LiveInstallIdentity(
            signers = "signer-b",
            firstInstallTimeMs = 9_999L,
            versionCode = 1L,
            runtimeTargetIdentity = runtimeIdentity,
        )
        val reinstalledScan = scanResult(matches = listOf(adsMatch), signers = "signer-b", firstInstallMs = 9_999L)

        val status = repository.refreshAndReconcile(reinstalledApp, reinstalledScan)
        assertThat(status).isEqualTo(SdkHookExtensionStatus.Ready)
        assertThat(prefs.getIntent(ownerApp.key)).isNull()
        // Exactly 1 initial block + 1 clear (no double clear).
        assertThat(client.syncedPolicies).hasSize(2)
        assertThat(client.syncedPolicies.last().blockedSdks).isEmpty()
    }

    @Test
    fun givenRemoteRevisionDrift_whenRefreshing_thenAutomaticallyReconcilesDesiredPolicy() = runTest {
        val scan = scanResult(matches = listOf(adsMatch))
        assertThat(repository.setSdkBlocked(ownerApp, scan, adsMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.Applied)

        client.publishedRevision = null
        client.publishedBlockedSdkIds = emptySet()

        val status = repository.refreshAndReconcile(ownerApp, scan)
        assertThat(status).isEqualTo(SdkHookExtensionStatus.Ready)
        assertThat(client.syncedPolicies).hasSize(2)
        assertThat(client.syncedPolicies.last().blockedSdks.map { it.sdkId }).containsExactly("com.example.ads")
    }

    @Test
    fun givenSameVersionApkUpdate_whenDelayedOfflineScanArrives_thenDoesNotOverwriteNewRemotePolicy() = runTest {
        val updatedIdentity = checkNotNull(
            computeRuntimeTargetIdentity(10123, listOf(RuntimeApkFile("base.apk", 2048L, 3_000L))),
        )
        val offlineMatch = adsMatch.copy(recognitionRevision = null)
        val oldScan = scanResult(matches = listOf(offlineMatch), fresh = false)
        val updatedScan = scanResult(matches = listOf(offlineMatch), fresh = false).copy(
            runtimeTargetIdentity = updatedIdentity,
        )
        liveInstall = LiveInstallIdentity(
            signers = "signer-a",
            firstInstallTimeMs = 1_000L,
            versionCode = 1L,
            runtimeTargetIdentity = updatedIdentity,
        )
        assertThat(repository.setSdkBlocked(ownerApp, updatedScan, offlineMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.Applied)

        // Delayed scan from the old same-version APK must not overwrite the newer remote policy.
        assertThat(repository.refreshAndReconcile(ownerApp, oldScan)).isEqualTo(SdkHookExtensionStatus.Ready)
        assertThat(client.syncedPolicies).hasSize(1)
        assertThat(client.syncedPolicies.single().targetApkIdentity).isEqualTo(updatedIdentity)
        // Manual toggle with the stale same-version scan must also be rejected.
        assertThat(repository.setSdkBlocked(ownerApp, oldScan, offlineMatch, blocked = false))
            .isEqualTo(SdkHookToggleResult.StaleScan)
    }

    @Test
    fun givenOfflineScanWithoutRuntimeIdentity_whenRemotePolicyPresent_thenDoesNotClearRemotePolicy() = runTest {
        client.publishedRevision = "remote-rev-1"
        client.publishedBlockedSdkIds = setOf("com.example.ads")
        val missingIdentityScan = scanResult(matches = listOf(adsMatch.copy(recognitionRevision = null)), fresh = false)
            .copy(runtimeTargetIdentity = null)

        assertThat(repository.refreshAndReconcile(ownerApp, missingIdentityScan))
            .isEqualTo(SdkHookExtensionStatus.Ready)
        assertThat(client.syncedPolicies).isEmpty()
    }

    @Test
    fun givenPartialScanMissingPreviouslyBlockedSdk_whenReconciling_thenPreservesRemoteProtection() = runTest {
        val fullScan = scanResult(matches = listOf(adsMatch, trackerMatch))
        assertThat(repository.setSdkBlocked(ownerApp, fullScan, adsMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.Applied)
        assertThat(client.publishedBlockedSdkIds).containsExactly("com.example.ads")

        // Partial DEX scan misses adsMatch; reconciliation must NOT silently drop existing protection.
        val partialScan = scanResult(
            matches = listOf(trackerMatch.copy(dexCoverage = SdkDexCoverage.PARTIAL)),
            dexCoverage = SdkDexCoverage.PARTIAL,
        )
        assertThat(repository.refreshAndReconcile(ownerApp, partialScan))
            .isEqualTo(SdkHookExtensionStatus.Ready)
        assertThat(client.syncedPolicies).hasSize(1)
        assertThat(client.publishedBlockedSdkIds).containsExactly("com.example.ads")

        // Complete DEX scan with unreadable manifest declarations must also preserve existing protection (H1).
        val unreadableManifestScan = scanResult(
            matches = emptyList(),
            dexCoverage = SdkDexCoverage.COMPLETE,
            manifestDeclarationsReadable = false,
        )
        assertThat(repository.refreshAndReconcile(ownerApp, unreadableManifestScan))
            .isEqualTo(SdkHookExtensionStatus.Ready)
        assertThat(client.syncedPolicies).hasSize(1)
        assertThat(client.publishedBlockedSdkIds).containsExactly("com.example.ads")
    }

    @Test
    fun givenStrongerPublishedPolicy_whenPartialScanReconciles_thenDoesNotDowngradeExistingPolicy() = runTest {
        val sdkWithInitAndMethod = SdkMatch(
            app = ownerApp.key,
            rule = SdkRule(
                id = "com.example.movable",
                name = "Movable",
                match = listOf(
                    SdkMatchClause(
                        allOf = listOf("class:com.example.movable.Client"),
                        initialization = listOf(
                            SdkInitSpec(SdkStartup.AUTOMATIC, "initializer:com.example.movable.MovableInitializer"),
                            SdkInitSpec(SdkStartup.EXPLICIT, "method:Lcom/example/movable/Client;->start()V"),
                        ),
                    ),
                ),
            ),
            initialization = listOf(
                SdkInitialization(SdkStartup.AUTOMATIC, SdkEntryPoint.Initializer("com.example.movable.MovableInitializer"), concrete = true),
                SdkInitialization(SdkStartup.EXPLICIT, SdkEntryPoint.StaticMethod("Lcom/example/movable/Client;->start()V"), concrete = true),
            ),
            metadataReadable = true,
            startupMetadataReadable = true,
            callers = emptyList(),
            callersTruncated = false,
            apkSetRevision = "apk-rev-1",
            recognitionRevision = "rec-rev-1",
        )
        val fullScan = scanResult(matches = listOf(sdkWithInitAndMethod))
        assertThat(repository.setSdkBlocked(ownerApp, fullScan, sdkWithInitAndMethod, blocked = true))
            .isEqualTo(SdkHookToggleResult.Applied)
        val strongRevision = client.publishedRevision
        assertThat(client.syncedPolicies.last().blockedSdks.single().groups.single().mode)
            .isEqualTo(HookResolutionMode.EXACT_ALL)

        // Later partial scan derives weaker ANY_PRESENT (without initializer); automatic reconcile must preserve strong policy.
        val partialMatch = sdkWithInitAndMethod.copy(
            dexCoverage = SdkDexCoverage.PARTIAL,
            initialization = emptyList(),
            startupMetadataReadable = false,
        )
        val partialScan = scanResult(matches = listOf(partialMatch, trackerMatch), dexCoverage = SdkDexCoverage.PARTIAL)
        assertThat(repository.refreshAndReconcile(ownerApp, partialScan))
            .isEqualTo(SdkHookExtensionStatus.Ready)
        assertThat(client.syncedPolicies).hasSize(1)
        assertThat(client.publishedRevision).isEqualTo(strongRevision)

        // Toggling another SDK during a partial scan must also preserve existing EXACT_ALL protection (H2).
        assertThat(repository.setSdkBlocked(ownerApp, partialScan, trackerMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.Applied)
        val preservedMovable = client.syncedPolicies.last().blockedSdks.single { it.sdkId == "com.example.movable" }
        assertThat(preservedMovable.groups.single().mode).isEqualTo(HookResolutionMode.EXACT_ALL)
        assertThat(preservedMovable.entryPoints).contains("initializer:com.example.movable.MovableInitializer")

        // If DataStore write fails when unblocking tracker during a partial scan, rollback must restore the previous published policy.
        val revisionBeforeFailure = client.publishedRevision
        store.failWrites = true
        assertThat(repository.setSdkBlocked(ownerApp, partialScan, trackerMatch, blocked = false))
            .isEqualTo(SdkHookToggleResult.Failed)
        assertThat(client.publishedRevision).isEqualTo(revisionBeforeFailure)
        assertThat(client.publishedBlockedSdkIds).containsExactly("com.example.movable", "com.example.tracker")
    }

    @Test
    fun givenTwoDegradedBlockedSdks_whenExplicitlyUnblockingOneByOne_thenSucceedsWithoutDeadlock() = runTest {
        val fullScan = scanResult(matches = listOf(adsMatch, trackerMatch))
        assertThat(repository.setSdkBlocked(ownerApp, fullScan, adsMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.Applied)
        assertThat(repository.setSdkBlocked(ownerApp, fullScan, trackerMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.Applied)
        assertThat(client.publishedBlockedSdkIds).containsExactly("com.example.ads", "com.example.tracker")

        // Both SDKs degrade simultaneously during a partial/unreadable scan.
        val degradedAds = adsMatch.copy(
            evidence = SdkEvidence.EXCLUSIVE_MANIFEST,
            dexCoverage = SdkDexCoverage.UNREADABLE,
            initialization = emptyList(),
            startupMetadataReadable = false,
            metadataReadable = false,
        )
        val degradedTracker = trackerMatch.copy(
            evidence = SdkEvidence.EXCLUSIVE_MANIFEST,
            dexCoverage = SdkDexCoverage.UNREADABLE,
            initialization = emptyList(),
            startupMetadataReadable = false,
            metadataReadable = false,
        )
        val degradedScan = scanResult(
            matches = listOf(degradedAds, degradedTracker),
            dexCoverage = SdkDexCoverage.UNREADABLE,
        )

        // Unblocking ads must surgically remove ads while keeping tracker intact from same-APK published policy.
        assertThat(repository.setSdkBlocked(ownerApp, degradedScan, degradedAds, blocked = false))
            .isEqualTo(SdkHookToggleResult.Applied)
        assertThat(client.publishedBlockedSdkIds).containsExactly("com.example.tracker")
        assertThat(prefs.getIntent(ownerApp.key)?.blockedSdkIds).containsExactly("com.example.tracker")

        // Unblocking tracker then clears everything cleanly.
        assertThat(repository.setSdkBlocked(ownerApp, degradedScan, degradedTracker, blocked = false))
            .isEqualTo(SdkHookToggleResult.Applied)
        assertThat(client.publishedBlockedSdkIds).isEmpty()
        assertThat(prefs.getIntent(ownerApp.key)).isNull()
    }

    @Test
    fun givenDegradedEligibility_whenExplicitlyUnblockingSdk_thenRemovesAndClearsPolicy() = runTest {
        val fullScan = scanResult(matches = listOf(adsMatch))
        assertThat(repository.setSdkBlocked(ownerApp, fullScan, adsMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.Applied)
        assertThat(client.publishedBlockedSdkIds).containsExactly("com.example.ads")

        val degradedMatch = adsMatch.copy(
            evidence = SdkEvidence.EXCLUSIVE_MANIFEST,
            dexCoverage = SdkDexCoverage.UNREADABLE,
            initialization = emptyList(),
            startupMetadataReadable = false,
            metadataReadable = false,
        )
        val unreadableScan = scanResult(
            matches = listOf(degradedMatch),
            dexCoverage = SdkDexCoverage.UNREADABLE,
        )

        val unblockResult = repository.setSdkBlocked(ownerApp, unreadableScan, degradedMatch, blocked = false)
        assertThat(unblockResult).isEqualTo(SdkHookToggleResult.Applied)
        assertThat(prefs.getIntent(ownerApp.key)).isNull()
        assertThat(client.publishedBlockedSdkIds).isEmpty()
    }

    @Test
    fun givenV1OnlyExtension_whenBlockingExactAllVsAnyPresent_thenEmitsV1OrReturnsIncompatible() = runTest {
        client.maxPolicySchemaVersion = SdkHookContract.POLICY_SCHEMA_VERSION_V1

        // EXACT_ALL verified SDK works seamlessly on a v1 Extension Pack using schema v1.
        val verifiedScan = scanResult(matches = listOf(adsMatch))
        assertThat(repository.setSdkBlocked(ownerApp, verifiedScan, adsMatch, blocked = true))
            .isEqualTo(SdkHookToggleResult.Applied)
        assertThat(client.syncedPolicies.last().schemaVersion).isEqualTo(SdkHookContract.POLICY_SCHEMA_VERSION_V1)

        // ANY_PRESENT candidate SDK must NEVER silently downgrade to v1; report Incompatible instead.
        val packedMatch = SdkMatch(
            app = ownerApp.key,
            rule = SdkRule(
                id = "com.example.packed",
                name = "Packed",
                match = listOf(
                    SdkMatchClause(
                        allOf = listOf("class:com.example.packed.Main"),
                        initialization = listOf(
                            SdkInitSpec(SdkStartup.EXPLICIT, "method:Lcom/example/packed/Main;->init()V"),
                        ),
                    ),
                ),
            ),
            evidence = SdkEvidence.EXCLUSIVE_MANIFEST,
            dexCoverage = SdkDexCoverage.UNREADABLE,
            initialization = emptyList(),
            metadataReadable = true,
            startupMetadataReadable = false,
            callers = emptyList(),
            callersTruncated = false,
            apkSetRevision = "apk-rev-1",
            recognitionRevision = "rec-rev-1",
        )
        val packedScan = scanResult(matches = listOf(adsMatch, packedMatch), dexCoverage = SdkDexCoverage.PARTIAL)
        val toggleResult = repository.setSdkBlocked(ownerApp, packedScan, packedMatch, blocked = true)
        assertThat(toggleResult).isEqualTo(SdkHookToggleResult.BlockedByStatus(SdkHookExtensionStatus.Incompatible))
        assertThat(client.syncedPolicies).hasSize(1)

        // Upgrading Extension Pack to v2 immediately allows syncing ANY_PRESENT policy in schema v2.
        client.maxPolicySchemaVersion = SdkHookContract.POLICY_SCHEMA_VERSION
        val upgradedResult = repository.setSdkBlocked(ownerApp, packedScan, packedMatch, blocked = true)
        assertThat(upgradedResult).isEqualTo(SdkHookToggleResult.Applied)
        assertThat(client.syncedPolicies.last().schemaVersion).isEqualTo(SdkHookContract.POLICY_SCHEMA_VERSION)
        val packedPolicy = client.syncedPolicies.last().blockedSdks.single { it.sdkId == "com.example.packed" }
        assertThat(packedPolicy.groups.single().mode).isEqualTo(HookResolutionMode.ANY_PRESENT)
    }

    private fun sdkMatch(sdkId: String, descriptor: String) = SdkMatch(
        app = ownerApp.key,
        rule = SdkRule(
            id = sdkId,
            name = sdkId,
            match = listOf(SdkMatchClause(allOf = listOf("class:$sdkId.Main"))),
        ),
        initialization = listOf(
            SdkInitialization(
                route = SdkStartup.EXPLICIT,
                entryPoint = SdkEntryPoint.StaticMethod(descriptor),
                concrete = true,
            ),
        ),
        metadataReadable = true,
        startupMetadataReadable = true,
        callers = emptyList(),
        callersTruncated = false,
        apkSetRevision = "apk-rev-1",
        recognitionRevision = "rec-rev-1",
    )

    private fun scanResult(
        matches: List<SdkMatch>,
        signers: String = "signer-a",
        firstInstallMs: Long = 1_000L,
        fresh: Boolean = true,
        startupScanned: Boolean = true,
        dexCoverage: SdkDexCoverage = SdkDexCoverage.COMPLETE,
        manifestDeclarationsReadable: Boolean = true,
    ) = SdkCodeResult.Scanned(
        matches = matches,
        supportedCount = 1,
        sequence = 1L,
        fresh = fresh,
        startupScanned = startupScanned,
        dexCoverage = dexCoverage,
        manifestDeclarationsReadable = manifestDeclarationsReadable,
        runtimeTargetIdentity = runtimeIdentity,
        targetSigners = signers,
        firstInstallTimeMs = firstInstallMs,
    )

    private fun installedApp(
        packageName: String,
        userId: UserId,
        firstInstallMs: Long,
    ) = InstalledApp(
        key = AppKey(packageName, userId),
        uid = 10123,
        label = "Target",
        versionName = "1.0",
        versionCode = 1L,
        isSystem = false,
        enabled = true,
        enabledSetting = AppEnabledSetting.DEFAULT,
        apkPath = "/data/app/base.apk",
        dataDir = "/data/user/0/$packageName",
        firstInstallTime = Instant.fromEpochMilliseconds(firstInstallMs),
        lastUpdateTime = Instant.fromEpochMilliseconds(firstInstallMs),
        minSdk = 26,
        targetSdk = 35,
    )
}

private class FailingDataStore(
    private val delegate: InMemoryDataStore<SdkHookPreferences>,
) : DataStore<SdkHookPreferences> {
    var failWrites: Boolean = false
    override val data: Flow<SdkHookPreferences> get() = delegate.data
    override suspend fun updateData(transform: suspend (t: SdkHookPreferences) -> SdkHookPreferences): SdkHookPreferences {
        if (failWrites) throw IOException("Simulated disk full")
        return delegate.updateData(transform)
    }
}

private class FakeExtensionClient : SdkHookExtensionClient {
    var nextStatus: SdkHookExtensionStatus = SdkHookExtensionStatus.Ready
    var syncApplied: Boolean = true
    var publishedRevision: String? = null
    var publishedBlockedSdkIds: Set<String> = emptySet()
    var publishedPolicyJson: String? = null
    var maxPolicySchemaVersion: Int = SdkHookContract.POLICY_SCHEMA_VERSION
    val statusCalls = mutableListOf<String>()
    val scopeRequests = mutableListOf<String>()
    val syncedPolicies = mutableListOf<PackageHookPolicy>()

    override suspend fun getStatus(targetPackage: String): ExtensionBridgeReply {
        statusCalls += targetPackage
        return ExtensionBridgeReply(
            status = nextStatus,
            publishedRevision = publishedRevision,
            publishedBlockedSdkIds = publishedBlockedSdkIds,
            publishedPolicyJson = publishedPolicyJson,
            maxPolicySchemaVersion = maxPolicySchemaVersion,
            bridgeResponded = nextStatus != SdkHookExtensionStatus.NotInstalled &&
                nextStatus != SdkHookExtensionStatus.Untrusted,
        )
    }

    override suspend fun requestScope(targetPackage: String): ExtensionBridgeReply {
        scopeRequests += targetPackage
        return ExtensionBridgeReply(status = nextStatus, bridgeResponded = true)
    }

    override suspend fun syncPolicy(policy: PackageHookPolicy): ExtensionBridgeReply {
        syncedPolicies += policy
        if (syncApplied) {
            publishedRevision = policy.policyRevision.takeIf { policy.blockedSdks.isNotEmpty() }
            publishedBlockedSdkIds = policy.blockedSdks.map { it.sdkId }.toSet()
            publishedPolicyJson = if (policy.blockedSdks.isEmpty()) null else encodePackageHookPolicy(policy)
        }
        return ExtensionBridgeReply(
            status = nextStatus,
            syncApplied = syncApplied,
            publishedRevision = publishedRevision,
            publishedBlockedSdkIds = publishedBlockedSdkIds,
            publishedPolicyJson = publishedPolicyJson,
            maxPolicySchemaVersion = maxPolicySchemaVersion,
            bridgeResponded = nextStatus != SdkHookExtensionStatus.NotInstalled &&
                nextStatus != SdkHookExtensionStatus.Untrusted,
        )
    }
}
