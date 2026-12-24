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
import com.merxury.blocker.core.model.sdk.SdkDexCoverage
import com.merxury.blocker.core.model.sdk.SdkHookAppState
import com.merxury.blocker.core.model.sdk.SdkHookEligibility
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.model.sdk.SdkHookTargetGroup
import com.merxury.blocker.core.model.sdk.SdkHookTargetMode
import com.merxury.blocker.core.model.sdk.SdkHookToggleResult
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.sdkhook.contract.BlockedSdkPolicy
import com.merxury.blocker.core.sdkhook.contract.HookResolutionMode
import com.merxury.blocker.core.sdkhook.contract.HookTargetGroup
import com.merxury.blocker.core.sdkhook.contract.PackageHookPolicy
import com.merxury.blocker.core.sdkhook.contract.RuntimeApkFile
import com.merxury.blocker.core.sdkhook.contract.SdkHookContract
import com.merxury.blocker.core.sdkhook.contract.buildPackageHookPolicy
import com.merxury.blocker.core.sdkhook.contract.computeRuntimeTargetIdentity
import com.merxury.blocker.core.sdkhook.contract.decodePackageHookPolicy
import com.merxury.blocker.core.system.PlatformPackages
import com.merxury.blocker.core.system.UserNotReachableException
import com.merxury.blocker.core.utils.currentUserId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates SDK initialization hook intent in Blocker and derived execution policies published
 * to the independent Blocker Extension Pack.
 */
interface SdkHookRepository {
    fun observeAppState(app: AppKey): Flow<SdkHookAppState>

    fun observeAllAppStates(): Flow<Map<AppKey, SdkHookAppState>>

    /** Probes whether the Extension Pack is installed and active without targeting a specific app. */
    suspend fun probeExtensionStatus(): SdkHookExtensionStatus = SdkHookExtensionStatus.Unknown

    /** Returns the SDK IDs currently marked as blocked for [app] in local intent storage. */
    suspend fun getBlockedSdkIds(app: AppKey): Set<String> = emptySet()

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
        data object IncompatibleSchema : DerivedPolicyResult
        data object Incomplete : DerivedPolicyResult
        data object Invalid : DerivedPolicyResult
    }

    private val appMutexes = ConcurrentHashMap<AppKey, Mutex>()
    private val runtimeStates = ConcurrentHashMap<AppKey, MutableStateFlow<RuntimeState>>()
    private val runtimeStatesSnapshot = MutableStateFlow<Map<AppKey, RuntimeState>>(emptyMap())
    private val uncertainApps = ConcurrentHashMap.newKeySet<AppKey>()
    private val knownMaxPolicySchema = AtomicInteger(0)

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

    override fun observeAllAppStates(): Flow<Map<AppKey, SdkHookAppState>> {
        val ownUser = ownUserIdProvider()
        val resilientIntents = preferences.observeAllIntents().retryWhen { error, _ ->
            if (error is IOException) {
                Timber.w(error, "Cannot observe stored SDK hook intents; retrying")
                delay(OBSERVE_RETRY_DELAY_MS)
                true
            } else {
                false
            }
        }
        return combine(resilientIntents, runtimeStatesSnapshot) { intents, runtime ->
            val keys = buildSet {
                intents.keys.filterTo(this) { it.userId == ownUser }
                runtime.keys.filterTo(this) { it.userId == ownUser }
            }
            keys.associateWith { app ->
                val rt = runtime[app]
                SdkHookAppState(
                    status = rt?.status ?: SdkHookExtensionStatus.Unknown,
                    blockedSdkIds = intents[app]?.blockedSdkIds.orEmpty(),
                    pendingSdkIds = rt?.pendingSdkIds.orEmpty(),
                )
            }
        }
    }

    override suspend fun probeExtensionStatus(): SdkHookExtensionStatus {
        val reply = extensionClient.getStatus(EXTENSION_PROBE_PACKAGE)
        recordReplyCapabilities(reply)
        return reply.status
    }

    override suspend fun getBlockedSdkIds(app: AppKey): Set<String> {
        if (app.userId != ownUserIdProvider()) return emptySet()
        return try {
            preferences.getIntent(app)?.blockedSdkIds.orEmpty()
        } catch (e: IOException) {
            Timber.w(e, "Cannot read stored SDK hook intent for %s", app)
            emptySet()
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
            recordReplyCapabilities(statusReply)
            var effectiveStatus = statusReply.status
            val targetSchema = negotiatedSchemaVersion(statusReply.maxPolicySchemaVersion)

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
                    val clearReply = extensionClient.syncPolicy(clearPolicy(app.key.packageName, targetSchema))
                    recordReplyCapabilities(clearReply)
                    effectiveStatus = clearReply.status
                    if (clearReply.syncApplied) uncertainApps.remove(app.key)
                } else if (statusReply.publishedRevision == null) {
                    uncertainApps.remove(app.key)
                }
                updateStatus(app.key, effectiveStatus)
                return@withLock effectiveStatus
            }

            // Reconcile remote policy only when we have a full startup scan matching the
            // live installation, and never overwrite remote state during lightweight scans.
            // Note: scan.fresh tracks whether the catalog was refreshed online in this process;
            // an already-installed SHA-256 verified catalog on cold start/offline is still valid.
            val scanMatchesLive = scan != null &&
                live != null &&
                scan.startupScanned &&
                scanMatchesInstall(scan, app, live)

            if (scanMatchesLive && canMutateRemote(effectiveStatus)) {
                val desiredIds = stored?.blockedSdkIds.orEmpty()
                val scanIncomplete = isScanIncomplete(checkNotNull(scan))
                val publishedPolicy = statusReply.publishedPolicyJson?.let(::decodePackageHookPolicy)
                val publishedSameApk = publishedPolicy != null &&
                    publishedPolicy.targetPackage == app.key.packageName &&
                    publishedPolicy.targetApkIdentity == scan.runtimeTargetIdentity
                val preservePublishedOnDegradedScan = scanIncomplete &&
                    desiredIds.isNotEmpty() &&
                    statusReply.publishedRevision != null &&
                    (publishedSameApk || (publishedPolicy == null && statusReply.publishedBlockedSdkIds == desiredIds))

                if (!preservePublishedOnDegradedScan) {
                    when (val derived = derivePolicy(app.key.packageName, scan, desiredIds, targetSchema)) {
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
                                recordReplyCapabilities(syncReply)
                                effectiveStatus = syncReply.status
                                if (syncReply.syncApplied) {
                                    uncertainApps.remove(app.key)
                                }
                            } else if (!needsSync) {
                                uncertainApps.remove(app.key)
                            }
                        }

                        DerivedPolicyResult.IncompatibleSchema -> {
                            effectiveStatus = SdkHookExtensionStatus.Incompatible
                        }

                        DerivedPolicyResult.Incomplete,
                        DerivedPolicyResult.Invalid,
                        -> Unit
                    }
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
        // Always allow explicit unblocking even if the SDK's current eligibility degraded.
        if (blocked && eligibility !is SdkHookEligibility.Supported) {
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

                val probeResult = resolveTargetSchemaForToggle(app.key, scan, nextBlocked)
                    ?: return@withLock SdkHookToggleResult.BlockedByStatus(runtimeStateFlow(app.key).value.status)
                val targetSchema = probeResult.targetSchema
                val scanIncomplete = isScanIncomplete(scan)
                val needsPublishedPolicy = (scanIncomplete && baseBlocked.isNotEmpty()) ||
                    (!blocked && nextBlocked.isNotEmpty())
                val statusReplyForContext = if (needsPublishedPolicy) {
                    probeResult.statusReply ?: extensionClient.getStatus(app.key.packageName).also(::recordReplyCapabilities)
                } else {
                    probeResult.statusReply
                }
                val previousPublished = statusReplyForContext?.publishedPolicyJson
                    ?.let(::decodePackageHookPolicy)
                    ?.takeIf {
                        it.targetPackage == app.key.packageName &&
                            it.targetApkIdentity == live.runtimeTargetIdentity
                    }

                // When explicitly unblocking and the Extension Pack has no published policy at all,
                // clean up local intent directly rather than deadlocking on degraded remaining SDKs.
                if (!blocked &&
                    statusReplyForContext != null &&
                    statusReplyForContext.publishedRevision == null &&
                    statusReplyForContext.status != SdkHookExtensionStatus.StorageFailed
                ) {
                    val derived = derivePolicy(
                        targetPackage = app.key.packageName,
                        scan = scan,
                        desiredBlockedSdkIds = nextBlocked,
                        targetSchemaVersion = targetSchema,
                        preservedExisting = previousPublished,
                        rebuiltSdkId = null,
                    )
                    if (derived == DerivedPolicyResult.Incomplete) {
                        val persisted = persistLocalIntentOnly(app.key, live, nextBlocked)
                        return@withLock if (persisted) {
                            SdkHookToggleResult.Applied
                        } else {
                            updateStatus(app.key, SdkHookExtensionStatus.StorageFailed)
                            SdkHookToggleResult.Failed
                        }
                    }
                }

                val derived = derivePolicy(
                    targetPackage = app.key.packageName,
                    scan = scan,
                    desiredBlockedSdkIds = nextBlocked,
                    targetSchemaVersion = targetSchema,
                    preservedExisting = if (scanIncomplete) previousPublished else null,
                    rebuiltSdkId = if (blocked) sdkId else null,
                )
                val policy = when (derived) {
                    is DerivedPolicyResult.Valid -> derived.policy

                    DerivedPolicyResult.IncompatibleSchema -> {
                        updateStatus(app.key, SdkHookExtensionStatus.Incompatible)
                        return@withLock SdkHookToggleResult.BlockedByStatus(SdkHookExtensionStatus.Incompatible)
                    }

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
                    recordReplyCapabilities(reply)
                    updateStatus(app.key, reply.status)
                    if (reply.syncApplied) {
                        val persisted = persistIntentOrRollback(
                            app = app.key,
                            live = live,
                            nextBlocked = nextBlocked,
                            previousBlocked = baseBlocked,
                            previousPublished = previousPublished,
                            scan = scan,
                            targetSchema = targetSchema,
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
                            SdkHookExtensionStatus.BridgeUnavailable,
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

    private data class ToggleSchemaProbe(
        val targetSchema: Int,
        val statusReply: ExtensionBridgeReply?,
    )

    /**
     * Ensures we know the Extension Pack's maximum supported policy schema before encoding a
     * toggle policy. Re-probes when no capability has been observed yet or when a previously v1
     * Extension Pack is about to receive a v2-only policy (in case the user just updated it).
     * Returns null when the bridge reported a blocking status (already stored into [runtimeStates]).
     */
    private suspend fun resolveTargetSchemaForToggle(
        app: AppKey,
        scan: SdkCodeResult.Scanned,
        nextBlocked: Set<String>,
    ): ToggleSchemaProbe? {
        val currentKnown = knownMaxPolicySchema.get()
        val shouldProbe = currentKnown == 0 ||
            (currentKnown < SdkHookContract.POLICY_SCHEMA_VERSION && requiresSchemaV2(scan, nextBlocked))
        if (!shouldProbe) {
            return ToggleSchemaProbe(negotiatedSchemaVersion(currentKnown), statusReply = null)
        }
        val statusReply = extensionClient.getStatus(app.packageName)
        recordReplyCapabilities(statusReply)
        updateStatus(app, statusReply.status)
        val blockedByStatus = when (statusReply.status) {
            SdkHookExtensionStatus.Ready,
            SdkHookExtensionStatus.StorageFailed,
            -> false

            SdkHookExtensionStatus.OutOfScope -> nextBlocked.isNotEmpty()

            SdkHookExtensionStatus.NotInstalled,
            SdkHookExtensionStatus.BridgeUnavailable,
            SdkHookExtensionStatus.NotActive,
            SdkHookExtensionStatus.RemotePrefsUnavailable,
            SdkHookExtensionStatus.Untrusted,
            SdkHookExtensionStatus.Incompatible,
            SdkHookExtensionStatus.UnsupportedProfile,
            SdkHookExtensionStatus.Unknown,
            -> true
        }
        if (blockedByStatus) return null
        return ToggleSchemaProbe(
            targetSchema = negotiatedSchemaVersion(statusReply.maxPolicySchemaVersion),
            statusReply = statusReply,
        )
    }

    private fun requiresSchemaV2(scan: SdkCodeResult.Scanned, desiredIds: Set<String>): Boolean {
        if (desiredIds.isEmpty()) return false
        for (match in scan.matches) {
            if (match.sdkId !in desiredIds) continue
            val eligibility = evaluateSdkHookEligibility(match)
            if (eligibility is SdkHookEligibility.Supported &&
                eligibility.groups.any { it.mode != SdkHookTargetMode.EXACT_ALL }
            ) {
                return true
            }
        }
        return false
    }

    private suspend fun persistLocalIntentOnly(
        app: AppKey,
        live: LiveInstallIdentity,
        nextBlocked: Set<String>,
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
            Timber.w(e, "Failed to persist SDK hook intent for %s", app)
            false
        }
    }

    /**
     * Persists the already-committed desired intent non-cancellably so navigation/cancellation
     * between remote commit and DataStore write cannot silently diverge local and remote state.
     * On local storage [IOException], marks the app uncertain and attempts best-effort rollback
     * using [previousPublished] first (preserving stronger pre-existing protection on degraded
     * scans) before falling back to [derivePolicy].
     */
    private suspend fun persistIntentOrRollback(
        app: AppKey,
        live: LiveInstallIdentity,
        nextBlocked: Set<String>,
        previousBlocked: Set<String>,
        previousPublished: PackageHookPolicy?,
        scan: SdkCodeResult.Scanned,
        targetSchema: Int,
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
            val rollbackPolicy = when {
                previousBlocked.isEmpty() -> clearPolicy(app.packageName, targetSchema)

                previousPublished != null &&
                    previousPublished.blockedSdks.map { it.sdkId }.toSet() == previousBlocked &&
                    previousPublished.schemaVersion <= targetSchema -> previousPublished

                else -> (
                    derivePolicy(
                        targetPackage = app.packageName,
                        scan = scan,
                        desiredBlockedSdkIds = previousBlocked,
                        targetSchemaVersion = targetSchema,
                        preservedExisting = previousPublished,
                        rebuiltSdkId = null,
                    ) as? DerivedPolicyResult.Valid
                    )?.policy
            }
            if (rollbackPolicy != null) {
                val rollbackReply = extensionClient.syncPolicy(rollbackPolicy)
                recordReplyCapabilities(rollbackReply)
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
        targetSchemaVersion: Int,
        preservedExisting: PackageHookPolicy? = null,
        rebuiltSdkId: String? = null,
    ): DerivedPolicyResult {
        if (desiredBlockedSdkIds.isEmpty()) {
            return DerivedPolicyResult.Valid(clearPolicy(targetPackage, targetSchemaVersion))
        }
        val targetIdentity = scan.runtimeTargetIdentity ?: return DerivedPolicyResult.Invalid
        val matchesById = scan.matches.associateBy { it.sdkId }
        val preservedById = preservedExisting
            ?.takeIf { it.targetPackage == targetPackage && it.targetApkIdentity == targetIdentity }
            ?.blockedSdks
            ?.associateBy { it.sdkId }
            .orEmpty()
        val scanIncomplete = isScanIncomplete(scan)
        val blockedPolicies = mutableListOf<BlockedSdkPolicy>()
        for (sdkId in desiredBlockedSdkIds.sorted()) {
            // Preserve already-published same-APK protection for untouched SDKs during degraded
            // scans so toggling one SDK never weakens or deadlocks on another SDK.
            val preserved = if (sdkId != rebuiltSdkId) preservedById[sdkId] else null
            if (preserved != null) {
                blockedPolicies += preserved
                continue
            }
            val match = matchesById[sdkId]
            if (match == null) {
                // Never drop a previously blocked SDK when DEX or manifest coverage was incomplete.
                if (scanIncomplete) return DerivedPolicyResult.Incomplete
                continue
            }
            when (val eligibility = evaluateSdkHookEligibility(match)) {
                is SdkHookEligibility.Supported -> {
                    blockedPolicies += BlockedSdkPolicy(
                        sdkId = match.sdkId,
                        groups = eligibility.groups.map { it.toContractGroup() },
                    )
                }

                SdkHookEligibility.MetadataIncomplete -> {
                    // Never drop an unrelated desired SDK due to temporary unreadable startup metadata.
                    return DerivedPolicyResult.Incomplete
                }

                SdkHookEligibility.Unsupported -> {
                    if (scanIncomplete) return DerivedPolicyResult.Incomplete
                }
            }
        }
        if (targetSchemaVersion < SdkHookContract.POLICY_SCHEMA_VERSION &&
            blockedPolicies.any { it.requiresSchemaV2() }
        ) {
            return DerivedPolicyResult.IncompatibleSchema
        }
        return try {
            DerivedPolicyResult.Valid(
                buildPackageHookPolicy(
                    targetPackage = targetPackage,
                    targetApkIdentity = if (blockedPolicies.isEmpty()) "" else targetIdentity,
                    blockedSdks = blockedPolicies,
                    schemaVersion = targetSchemaVersion,
                ),
            )
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "Cannot build derived SDK hook policy for %s", targetPackage)
            DerivedPolicyResult.Invalid
        }
    }

    private fun isScanIncomplete(scan: SdkCodeResult.Scanned): Boolean = scan.dexCoverage != SdkDexCoverage.COMPLETE || !scan.manifestDeclarationsReadable

    private fun clearPolicy(targetPackage: String, schemaVersion: Int): PackageHookPolicy = buildPackageHookPolicy(
        targetPackage = targetPackage,
        targetApkIdentity = "",
        blockedSdks = emptyList(),
        schemaVersion = negotiatedSchemaVersion(schemaVersion),
    )

    private fun recordReplyCapabilities(reply: ExtensionBridgeReply) {
        if (reply.bridgeResponded) {
            knownMaxPolicySchema.set(
                reply.maxPolicySchemaVersion.coerceAtLeast(SdkHookContract.POLICY_SCHEMA_VERSION_V1),
            )
        }
    }

    private fun negotiatedSchemaVersion(remoteMaxSchema: Int): Int = remoteMaxSchema.coerceIn(
        SdkHookContract.POLICY_SCHEMA_VERSION_V1,
        SdkHookContract.POLICY_SCHEMA_VERSION,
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
        val updated = runtimeStateFlow(app).let { flow ->
            flow.update { it.copy(status = status) }
            flow.value
        }
        runtimeStatesSnapshot.update { it + (app to updated) }
    }

    private fun markPending(app: AppKey, sdkId: String, pending: Boolean) {
        val updated = runtimeStateFlow(app).let { flow ->
            flow.update { current ->
                val next = if (pending) current.pendingSdkIds + sdkId else current.pendingSdkIds - sdkId
                current.copy(pendingSdkIds = next)
            }
            flow.value
        }
        runtimeStatesSnapshot.update { it + (app to updated) }
    }

    private companion object {
        const val OBSERVE_RETRY_DELAY_MS = 2_000L
        const val EXTENSION_PROBE_PACKAGE = SdkHookContract.BLOCKER_PACKAGE_RELEASE
    }
}

private fun SdkHookTargetGroup.toContractGroup(): HookTargetGroup = HookTargetGroup(
    mode = when (mode) {
        SdkHookTargetMode.EXACT_ALL -> HookResolutionMode.EXACT_ALL
        SdkHookTargetMode.ANY_PRESENT -> HookResolutionMode.ANY_PRESENT
    },
    entryPoints = entryPoints,
)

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
