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

import android.content.pm.PackageManager
import com.merxury.blocker.core.data.device.SdkCodeResult
import com.merxury.blocker.core.data.device.packageSigners
import com.merxury.blocker.core.data.device.packageSigningFlags
import com.merxury.blocker.core.datastore.SdkHookPreferencesDataSource
import com.merxury.blocker.core.datastore.StoredSdkHookIntent
import com.merxury.blocker.core.extension.getVersionCode
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.sdk.SdkHookAppState
import com.merxury.blocker.core.model.sdk.SdkHookEligibility
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.model.sdk.SdkHookToggleResult
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.sdkhook.contract.BlockedSdkPolicy
import com.merxury.blocker.core.sdkhook.contract.PackageHookPolicy
import com.merxury.blocker.core.sdkhook.contract.RuntimeApkFile
import com.merxury.blocker.core.sdkhook.contract.buildPackageHookPolicy
import com.merxury.blocker.core.sdkhook.contract.computeRuntimeTargetIdentity
import com.merxury.blocker.core.system.PlatformPackages
import com.merxury.blocker.core.system.UserNotReachableException
import com.merxury.blocker.core.utils.currentUserId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates SDK initialization hook intent in Blocker and derived execution policies published
 * to the independent Blocker Extension Pack.
 */
interface SdkHookRepository {
    fun observeAppState(app: AppKey): Flow<SdkHookAppState>

    suspend fun refreshAndReconcile(
        app: InstalledApp,
        scan: SdkCodeResult.Scanned?,
    ): SdkHookExtensionStatus

    suspend fun setSdkBlocked(
        app: InstalledApp,
        scan: SdkCodeResult.Scanned,
        match: SdkMatch,
        blocked: Boolean,
    ): SdkHookToggleResult
}

internal data class LiveInstallIdentity(
    val signers: String,
    val firstInstallTimeMs: Long,
    val versionCode: Long,
    val runtimeTargetIdentity: String? = null,
)

@Singleton
internal class LocalSdkHookRepository internal constructor(
    private val preferences: SdkHookPreferencesDataSource,
    private val extensionClient: SdkHookExtensionClient,
    private val liveInstallLookup: suspend (AppKey) -> LiveInstallIdentity?,
    private val ownUserIdProvider: () -> UserId,
) : SdkHookRepository {
    @Inject
    constructor(
        preferences: SdkHookPreferencesDataSource,
        extensionClient: SdkHookExtensionClient,
        packages: PlatformPackages,
    ) : this(
        preferences = preferences,
        extensionClient = extensionClient,
        liveInstallLookup = { app -> readLiveInstallIdentity(packages, app) },
        ownUserIdProvider = ::currentUserId,
    )

    private data class RuntimeState(
        val status: SdkHookExtensionStatus = SdkHookExtensionStatus.Unknown,
        val pendingSdkIds: Set<String> = emptySet(),
    )

    private sealed interface DerivedPolicyResult {
        data class Valid(val policy: PackageHookPolicy) : DerivedPolicyResult
        data object Incomplete : DerivedPolicyResult
        data object Invalid : DerivedPolicyResult
    }

    private val appMutexes = ConcurrentHashMap<AppKey, Mutex>()
    private val runtimeStates = ConcurrentHashMap<AppKey, MutableStateFlow<RuntimeState>>()
    private val uncertainApps = ConcurrentHashMap.newKeySet<AppKey>()

    override fun observeAppState(app: AppKey): Flow<SdkHookAppState> {
        if (app.userId != ownUserIdProvider()) {
            return flowOf(SdkHookAppState(status = SdkHookExtensionStatus.UnsupportedProfile))
        }
        val safeIntentFlow = preferences.observeIntent(app).catch { error ->
            if (error is IOException) {
                Timber.w(error, "Cannot observe stored SDK hook intent for %s", app)
                updateStatus(app, SdkHookExtensionStatus.StorageFailed)
                emit(null)
            } else {
                throw error
            }
        }
        return combine(
            safeIntentFlow,
            runtimeStateFlow(app),
        ) { stored, runtime ->
            SdkHookAppState(
                status = runtime.status,
                blockedSdkIds = stored?.blockedSdkIds.orEmpty(),
                pendingSdkIds = runtime.pendingSdkIds,
            )
        }
    }

    override suspend fun refreshAndReconcile(
        app: InstalledApp,
        scan: SdkCodeResult.Scanned?,
    ): SdkHookExtensionStatus {
        if (app.key.userId != ownUserIdProvider()) {
            return SdkHookExtensionStatus.UnsupportedProfile
        }
        return mutexFor(app.key).withLock {
            val statusReply = extensionClient.getStatus(app.key.packageName)
            var effectiveStatus = statusReply.status

            // Always verify against the live PackageManager installation identity so a delayed
            // snapshot from an older install can never invalidate a newer installation's intent.
            val live = liveInstallLookup(app.key)
            val stored = try {
                preferences.getIntent(app.key)
            } catch (e: IOException) {
                Timber.w(e, "Cannot read stored SDK hook intent for %s", app.key)
                updateStatus(app.key, SdkHookExtensionStatus.StorageFailed)
                return@withLock SdkHookExtensionStatus.StorageFailed
            }

            if (stored != null && live != null && isReinstalled(stored, live)) {
                try {
                    preferences.clearIntent(app.key)
                } catch (e: IOException) {
                    Timber.w(e, "Cannot clear stale SDK hook intent for %s", app.key)
                    uncertainApps.add(app.key)
                    updateStatus(app.key, SdkHookExtensionStatus.StorageFailed)
                    return@withLock SdkHookExtensionStatus.StorageFailed
                }
                if (canMutateRemote(statusReply.status) &&
                    (statusReply.publishedRevision != null || statusReply.status == SdkHookExtensionStatus.StorageFailed)
                ) {
                    val clearReply = extensionClient.syncPolicy(clearPolicy(app.key.packageName))
                    effectiveStatus = clearReply.status
                    if (clearReply.syncApplied) uncertainApps.remove(app.key)
                } else if (statusReply.publishedRevision == null) {
                    uncertainApps.remove(app.key)
                }
                updateStatus(app.key, effectiveStatus)
                return@withLock effectiveStatus
            }

            // Reconcile remote policy only when we have a full startup scan matching the
            // live installation, and never overwrite remote state during partial/lightweight scans.
            // Note: scan.fresh tracks whether the catalog was refreshed online in this process;
            // an already-installed SHA-256 verified catalog on cold start/offline is still valid.
            val scanMatchesLive = scan != null &&
                live != null &&
                scan.startupScanned &&
                scanMatchesInstall(scan, app, live)

            if (scanMatchesLive && canMutateRemote(effectiveStatus)) {
                val desiredIds = stored?.blockedSdkIds.orEmpty()
                when (val derived = derivePolicy(app.key.packageName, checkNotNull(scan), desiredIds)) {
                    is DerivedPolicyResult.Valid -> {
                        val expected = derived.policy
                        val expectedRevision = expected.policyRevision.takeIf { expected.blockedSdks.isNotEmpty() }
                        val expectedSdkIds = expected.blockedSdks.map { it.sdkId }.toSet()
                        val needsSync = app.key in uncertainApps ||
                            effectiveStatus == SdkHookExtensionStatus.StorageFailed ||
                            statusReply.publishedRevision != expectedRevision ||
                            statusReply.publishedBlockedSdkIds != expectedSdkIds
                        if (needsSync && (effectiveStatus != SdkHookExtensionStatus.OutOfScope || expected.blockedSdks.isEmpty())) {
                            val syncReply = extensionClient.syncPolicy(expected)
                            effectiveStatus = syncReply.status
                            if (syncReply.syncApplied) {
                                uncertainApps.remove(app.key)
                            }
                        } else if (!needsSync) {
                            uncertainApps.remove(app.key)
                        }
                    }

                    DerivedPolicyResult.Incomplete,
                    DerivedPolicyResult.Invalid,
                    -> Unit
                }
            }

            if (app.key in uncertainApps && effectiveStatus == SdkHookExtensionStatus.Ready) {
                effectiveStatus = SdkHookExtensionStatus.StorageFailed
            }
            updateStatus(app.key, effectiveStatus)
            effectiveStatus
        }
    }

    override suspend fun setSdkBlocked(
        app: InstalledApp,
        scan: SdkCodeResult.Scanned,
        match: SdkMatch,
        blocked: Boolean,
    ): SdkHookToggleResult {
        if (app.key.userId != ownUserIdProvider()) {
            return SdkHookToggleResult.BlockedByStatus(SdkHookExtensionStatus.UnsupportedProfile)
        }
        if (!scan.startupScanned || scan.runtimeTargetIdentity == null || scan.targetSigners.isNullOrBlank()) {
            return SdkHookToggleResult.StaleScan
        }
        if (match.app != app.key || scan.matches.none { it == match }) {
            return SdkHookToggleResult.StaleScan
        }
        val eligibility = evaluateSdkHookEligibility(match)
        if (eligibility !is SdkHookEligibility.Supported) {
            return SdkHookToggleResult.UnsupportedSdk
        }

        val sdkId = match.sdkId
        return mutexFor(app.key).withLock {
            markPending(app.key, sdkId, pending = true)
            try {
                val live = liveInstallLookup(app.key)
                    ?: return@withLock SdkHookToggleResult.StaleScan
                if (!scanMatchesInstall(scan, app, live)) {
                    return@withLock SdkHookToggleResult.StaleScan
                }

                val stored = try {
                    preferences.getIntent(app.key)
                } catch (e: IOException) {
                    Timber.w(e, "Cannot read stored SDK hook intent for %s", app.key)
                    updateStatus(app.key, SdkHookExtensionStatus.StorageFailed)
                    return@withLock SdkHookToggleResult.Failed
                }

                val baseBlocked = if (stored != null && !isReinstalled(stored, live)) {
                    stored.blockedSdkIds
                } else {
                    emptySet()
                }
                val nextBlocked = if (blocked) baseBlocked + sdkId else baseBlocked - sdkId

                val derived = derivePolicy(app.key.packageName, scan, nextBlocked)
                val policy = when (derived) {
                    is DerivedPolicyResult.Valid -> derived.policy
                    DerivedPolicyResult.Incomplete -> return@withLock SdkHookToggleResult.Failed
                    DerivedPolicyResult.Invalid -> return@withLock SdkHookToggleResult.StaleScan
                }
                if (blocked && policy.blockedSdks.none { it.sdkId == sdkId }) {
                    return@withLock SdkHookToggleResult.StaleScan
                }

                // Honor cancellation before starting the remote mutation, then keep remote commit
                // and local persistence/rollback atomic so prompt cancellation from withContext(IO)
                // cannot discard a committed reply and cause reconciliation to undo the change.
                currentCoroutineContext().ensureActive()
                val outcome = withContext(NonCancellable) {
                    val reply = extensionClient.syncPolicy(policy)
                    updateStatus(app.key, reply.status)
                    if (reply.syncApplied) {
                        val persisted = persistIntentOrRollback(
                            app = app.key,
                            live = live,
                            nextBlocked = nextBlocked,
                            previousBlocked = baseBlocked,
                            scan = scan,
                        )
                        if (persisted) {
                            uncertainApps.remove(app.key)
                            SdkHookToggleResult.Applied
                        } else {
                            updateStatus(app.key, SdkHookExtensionStatus.StorageFailed)
                            SdkHookToggleResult.Failed
                        }
                    } else {
                        when (reply.status) {
                            SdkHookExtensionStatus.NotInstalled,
                            SdkHookExtensionStatus.NotActive,
                            SdkHookExtensionStatus.OutOfScope,
                            SdkHookExtensionStatus.RemotePrefsUnavailable,
                            SdkHookExtensionStatus.Untrusted,
                            SdkHookExtensionStatus.Incompatible,
                            SdkHookExtensionStatus.UnsupportedProfile,
                            -> SdkHookToggleResult.BlockedByStatus(reply.status)

                            SdkHookExtensionStatus.Ready,
                            SdkHookExtensionStatus.StorageFailed,
                            SdkHookExtensionStatus.Unknown,
                            -> SdkHookToggleResult.Failed
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                outcome
            } finally {
                markPending(app.key, sdkId, pending = false)
            }
        }
    }

    /**
     * Persists the already-committed desired intent non-cancellably so navigation/cancellation
     * between remote commit and DataStore write cannot silently diverge local and remote state.
     * On local storage [IOException], marks the app uncertain and attempts best-effort rollback.
     */
    private suspend fun persistIntentOrRollback(
        app: AppKey,
        live: LiveInstallIdentity,
        nextBlocked: Set<String>,
        previousBlocked: Set<String>,
        scan: SdkCodeResult.Scanned,
    ): Boolean = withContext(NonCancellable) {
        try {
            if (nextBlocked.isEmpty()) {
                preferences.clearIntent(app)
            } else {
                preferences.saveIntent(
                    StoredSdkHookIntent(
                        app = app,
                        targetSignersSha256 = live.signers,
                        firstInstallTimeMs = live.firstInstallTimeMs,
                        blockedSdkIds = nextBlocked,
                    ),
                )
            }
            true
        } catch (e: IOException) {
            Timber.w(e, "Failed to persist SDK hook intent for %s after remote commit; attempting rollback", app)
            uncertainApps.add(app)
            val rollback = derivePolicy(app.packageName, scan, previousBlocked)
            if (rollback is DerivedPolicyResult.Valid) {
                val rollbackReply = extensionClient.syncPolicy(rollback.policy)
                if (rollbackReply.syncApplied) {
                    uncertainApps.remove(app)
                }
            }
            false
        }
    }

    private fun derivePolicy(
        targetPackage: String,
        scan: SdkCodeResult.Scanned,
        desiredBlockedSdkIds: Set<String>,
    ): DerivedPolicyResult {
        if (desiredBlockedSdkIds.isEmpty()) {
            return DerivedPolicyResult.Valid(clearPolicy(targetPackage))
        }
        val targetIdentity = scan.runtimeTargetIdentity ?: return DerivedPolicyResult.Invalid
        val blockedPolicies = mutableListOf<BlockedSdkPolicy>()
        for (match in scan.matches) {
            if (match.sdkId !in desiredBlockedSdkIds) continue
            when (val eligibility = evaluateSdkHookEligibility(match)) {
                is SdkHookEligibility.Supported -> {
                    blockedPolicies += BlockedSdkPolicy(sdkId = match.sdkId, entryPoints = eligibility.entryPoints)
                }

                SdkHookEligibility.MetadataIncomplete -> {
                    // Never drop an unrelated desired SDK due to temporary unreadable startup metadata.
                    return DerivedPolicyResult.Incomplete
                }

                SdkHookEligibility.Unsupported -> Unit
            }
        }
        return try {
            DerivedPolicyResult.Valid(
                buildPackageHookPolicy(
                    targetPackage = targetPackage,
                    targetApkIdentity = if (blockedPolicies.isEmpty()) "" else targetIdentity,
                    blockedSdks = blockedPolicies,
                ),
            )
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "Cannot build derived SDK hook policy for %s", targetPackage)
            DerivedPolicyResult.Invalid
        }
    }

    private fun clearPolicy(targetPackage: String): PackageHookPolicy = buildPackageHookPolicy(
        targetPackage = targetPackage,
        targetApkIdentity = "",
        blockedSdks = emptyList(),
    )

    private fun scanMatchesInstall(
        scan: SdkCodeResult.Scanned,
        app: InstalledApp,
        live: LiveInstallIdentity,
    ): Boolean {
        val scanInstallTime = scan.firstInstallTimeMs ?: return false
        val scanSigners = scan.targetSigners?.takeIf { it.isNotBlank() } ?: return false
        val scanRuntimeIdentity = scan.runtimeTargetIdentity?.takeIf { it.isNotBlank() } ?: return false
        val liveRuntimeIdentity = live.runtimeTargetIdentity?.takeIf { it.isNotBlank() } ?: return false
        return scanInstallTime == live.firstInstallTimeMs &&
            app.firstInstallTime.toEpochMilliseconds() == live.firstInstallTimeMs &&
            app.versionCode == live.versionCode &&
            scanSigners == live.signers &&
            scanRuntimeIdentity == liveRuntimeIdentity
    }

    private fun isReinstalled(
        stored: StoredSdkHookIntent,
        live: LiveInstallIdentity,
    ): Boolean {
        if (stored.firstInstallTimeMs > 0L && live.firstInstallTimeMs > 0L && stored.firstInstallTimeMs != live.firstInstallTimeMs) {
            return true
        }
        if (stored.targetSignersSha256.isNotEmpty() && live.signers.isNotEmpty() && stored.targetSignersSha256 != live.signers) {
            return true
        }
        return false
    }

    private fun canMutateRemote(status: SdkHookExtensionStatus): Boolean = status == SdkHookExtensionStatus.Ready ||
        status == SdkHookExtensionStatus.OutOfScope ||
        status == SdkHookExtensionStatus.StorageFailed

    private fun mutexFor(app: AppKey): Mutex = appMutexes.computeIfAbsent(app) { Mutex() }

    private fun runtimeStateFlow(app: AppKey): MutableStateFlow<RuntimeState> = runtimeStates.computeIfAbsent(app) { MutableStateFlow(RuntimeState()) }

    private fun updateStatus(app: AppKey, status: SdkHookExtensionStatus) {
        runtimeStateFlow(app).update { it.copy(status = status) }
    }

    private fun markPending(app: AppKey, sdkId: String, pending: Boolean) {
        runtimeStateFlow(app).update { current ->
            val next = if (pending) current.pendingSdkIds + sdkId else current.pendingSdkIds - sdkId
            current.copy(pendingSdkIds = next)
        }
    }
}

private suspend fun readLiveInstallIdentity(
    packages: PlatformPackages,
    app: AppKey,
): LiveInstallIdentity? = try {
    val info = packages.packageInfo(app.packageName, packageSigningFlags, app.userId)
    val signers = info.packageSigners
    if (signers.isBlank()) {
        null
    } else {
        val installed = info.applicationInfo
        val base = installed?.sourceDir?.takeIf { it.isNotBlank() }
        val runtimeIdentity = if (installed != null && base != null) {
            val paths = listOf(base) + installed.splitSourceDirs.orEmpty().sorted()
            if (paths.size <= 256 && paths.none { it.isBlank() } && paths.distinct().size == paths.size) {
                computeRuntimeTargetIdentity(
                    targetUid = installed.uid,
                    apkFiles = paths.map { path ->
                        val file = File(path)
                        RuntimeApkFile(name = file.name, length = file.length(), lastModified = file.lastModified())
                    },
                )
            } else {
                null
            }
        } else {
            null
        }
        LiveInstallIdentity(
            signers = signers,
            firstInstallTimeMs = info.firstInstallTime,
            versionCode = info.getVersionCode(),
            runtimeTargetIdentity = runtimeIdentity,
        )
    }
} catch (e: CancellationException) {
    throw e
} catch (_: PackageManager.NameNotFoundException) {
    null
} catch (_: UserNotReachableException) {
    null
} catch (_: IOException) {
    null
} catch (_: RuntimeException) {
    null
}
