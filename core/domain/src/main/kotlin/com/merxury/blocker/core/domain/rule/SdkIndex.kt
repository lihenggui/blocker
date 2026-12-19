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

package com.merxury.blocker.core.domain.rule

import com.merxury.blocker.core.data.device.InstalledAppRepository
import com.merxury.blocker.core.data.device.SdkCodeRepository
import com.merxury.blocker.core.data.device.SelectedUserRepository
import com.merxury.blocker.core.data.repository.userdata.UserDataRepository
import com.merxury.blocker.core.di.AppPackageName
import com.merxury.blocker.core.di.ApplicationScope
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.privileged.PrivilegedChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Instant
import kotlin.time.TimeSource

/**
 * Coordinates cross-app SDK DEX indexing per user for the Rules, Rule Detail, and Search screens.
 *
 * One coordinator job per user owns both passive cache hydration and active APK scanning:
 * - Passive consumers ([matches], [snapshot]) hydrate cached DEX matches from memory/Room without
 *   scanning any APK bytecode (for example during Search).
 * - Active screens ([keepScanned]) additionally scan uncached shown APKs sequentially on a
 *   background dispatcher, publishing updates in small batches and stopping APK scans as soon as
 *   no active screen remains observed.
 * - Previously failed APK reads are retried on a new active session or when privileged access
 *   becomes ready, and never overwrite a valid same-revision result.
 */
@Singleton
class SdkIndex @Inject constructor(
    private val installedApps: InstalledAppRepository,
    private val sdkCode: SdkCodeRepository,
    private val userData: UserDataRepository,
    private val channel: PrivilegedChannel,
    selectedUsers: SelectedUserRepository,
    @AppPackageName appPackageName: String,
    @Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private val self = AppKey(appPackageName, selectedUsers.ownUser)
    private val stores = ConcurrentHashMap<UserId, UserScanStore>()
    private val lock = Any()

    /** How far active DEX scanning for [user] has progressed. */
    fun state(user: UserId): Flow<SdkIndexState> = storeOf(user).stateFlow

    /**
     * Passive DEX-detected SDK product IDs per package name for [user], tagged with the catalog
     * revision they belong to so downstream matchers never mix revisions.
     */
    fun snapshot(user: UserId): Flow<SdkDexSnapshot> = flow {
        val store = storeOf(user)
        acquireObserver(user, store, active = false)
        try {
            emitAll(store.snapshotFlow)
        } finally {
            releaseObserver(user, store, active = false)
        }
    }.distinctUntilChanged()

    /** Passive DEX-detected SDK product IDs per package name for [user]. */
    fun matches(user: UserId): Flow<Map<String, Set<String>>> = snapshot(user)
        .map { it.matchesByPackage }
        .distinctUntilChanged()

    /**
     * Keeps [user]'s shown apps scanned for SDK DEX identities while this coroutine remains
     * active. Multiple concurrent callers for the same user share one coordinator; cancelling
     * the last active caller stops APK scanning immediately while preserving cached results.
     */
    suspend fun keepScanned(user: UserId): Nothing {
        val store = storeOf(user)
        acquireObserver(user, store, active = true)
        try {
            awaitCancellation()
        } finally {
            releaseObserver(user, store, active = true)
        }
    }

    private fun acquireObserver(user: UserId, store: UserScanStore, active: Boolean) = synchronized(lock) {
        if (active) {
            store.activeCount++
            if (store.activeCount == 1) {
                // Start a fresh active session so transient APK read failures from earlier sessions retry.
                store.activeSession.update { it + 1L }
                store.activeFlow.value = true
            }
        } else {
            store.passiveCount++
        }
        if (store.coordinatorJob?.isActive != true) {
            store.coordinatorJob = scope.launch(ioDispatcher) {
                runCoordinator(user, store)
            }
        }
    }

    private fun releaseObserver(user: UserId, store: UserScanStore, active: Boolean) = synchronized(lock) {
        if (active) {
            store.activeCount = (store.activeCount - 1).coerceAtLeast(0)
            if (store.activeCount == 0) {
                store.activeFlow.value = false
                if (store.stateFlow.value is SdkIndexState.Scanning) {
                    store.stateFlow.value = SdkIndexState.Idle
                }
            }
        } else {
            store.passiveCount = (store.passiveCount - 1).coerceAtLeast(0)
        }
        if (store.passiveCount == 0 && store.activeCount == 0) {
            store.coordinatorJob?.cancel()
            store.coordinatorJob = null
        }
    }

    private suspend fun runCoordinator(user: UserId, store: UserScanStore) {
        val signals = combine(
            installedApps.apps(user),
            userData.userData.map { it.showSystemApps }.distinctUntilChanged(),
            sdkCode.catalogVersion.map { it?.revision }.distinctUntilChanged(),
            sdkCode.dexCacheUpdates,
            channel.state.map { it is ChannelState.Ready }.distinctUntilChanged(),
        ) { apps, showSystemApps, _, cacheToken, accessReady ->
            CoordinatorInput(
                shownApps = apps.filter { it.isShown(showSystemApps) },
                cacheToken = cacheToken,
                accessReady = accessReady,
            )
        }
        combine(
            signals,
            store.activeFlow,
            store.activeSession,
        ) { input, active, session ->
            CoordinatorTick(
                shownApps = input.shownApps,
                cacheToken = input.cacheToken,
                accessReady = input.accessReady,
                active = active,
                session = session,
            )
        }
            .retryWhen { cause, _ ->
                if (cause is CancellationException) return@retryWhen false
                Timber.w(cause, "SDK index observer failed for user %d; retrying", user.value)
                store.stateFlow.value = SdkIndexState.Idle
                delay(RETRY_MILLIS)
                true
            }
            .collectLatest { tick ->
                processTick(user, store, tick)
            }
    }

    private suspend fun processTick(
        user: UserId,
        store: UserScanStore,
        tick: CoordinatorTick,
    ) {
        val catalogRevision = readCatalogRevision() ?: run {
            store.clear()
            store.stateFlow.value = SdkIndexState.Idle
            return
        }
        val retryFailures = tick.active &&
            (tick.session != store.lastActiveSession || (tick.accessReady && !store.lastAccessReady))
        if (retryFailures) {
            store.clearFailures()
        }
        store.lastActiveSession = tick.session
        store.lastAccessReady = tick.accessReady

        val missingForCache = store.syncAndFindMissing(
            revision = catalogRevision,
            shownApps = tick.shownApps,
            includeFailed = true,
        )
        if (missingForCache.isNotEmpty()) {
            val cached = try {
                sdkCode.cachedDexIds(user, missingForCache)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Cannot read cached SDK DEX matches for user %d", user.value)
                emptyMap()
            }
            if (cached.isNotEmpty()) {
                val byKey = missingForCache.associateBy { it.key }
                for ((appKey, sdkIds) in cached) {
                    val app = byKey[appKey] ?: continue
                    store.recordSuccess(app, sdkIds)
                }
                store.publishSnapshot(tick.shownApps)
            }
        }

        if (!tick.active) {
            if (store.stateFlow.value is SdkIndexState.Scanning) {
                store.stateFlow.value = SdkIndexState.Idle
            }
            return
        }

        val remaining = store.syncAndFindMissing(
            revision = catalogRevision,
            shownApps = tick.shownApps,
            includeFailed = false,
        )
        val total = tick.shownApps.size
        var done = total - remaining.size
        if (remaining.isEmpty()) {
            store.stateFlow.value = SdkIndexState.Ready(total = total, failed = store.failedCount(tick.shownApps))
            return
        }
        store.stateFlow.value = SdkIndexState.Scanning(done = done, total = total)
        val pendingBatch = ArrayList<Pair<InstalledApp, Set<String>?>>(PUBLISH_BATCH_SIZE)
        var lastPublish = TimeSource.Monotonic.markNow()
        for (app in remaining) {
            currentCoroutineContext().ensureActive()
            val ids = try {
                sdkCode.scanDexIds(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Cannot scan SDK DEX IDs for %s", app.key)
                null
            }
            pendingBatch.add(app to ids)
            done++
            val shouldPublish = pendingBatch.size >= PUBLISH_BATCH_SIZE ||
                lastPublish.elapsedNow().inWholeMilliseconds >= PUBLISH_INTERVAL_MILLIS ||
                done == total
            if (shouldPublish) {
                for ((scannedApp, scannedIds) in pendingBatch) {
                    if (scannedIds != null) {
                        store.recordSuccess(scannedApp, scannedIds)
                    } else {
                        store.recordFailure(scannedApp)
                    }
                }
                pendingBatch.clear()
                store.publishSnapshot(tick.shownApps)
                lastPublish = TimeSource.Monotonic.markNow()
                store.stateFlow.value = if (done >= total) {
                    SdkIndexState.Ready(total = total, failed = store.failedCount(tick.shownApps))
                } else {
                    SdkIndexState.Scanning(done = done, total = total)
                }
            }
        }
    }

    private suspend fun readCatalogRevision(): String? = try {
        sdkCode.manifestCatalog().catalogRevision
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "Cannot read active SDK catalog revision")
        null
    }

    private fun storeOf(user: UserId): UserScanStore = stores.computeIfAbsent(user) { UserScanStore() }

    private fun InstalledApp.isShown(showSystemApps: Boolean): Boolean = key != self && (showSystemApps || !isSystem)

    private data class CoordinatorInput(
        val shownApps: List<InstalledApp>,
        val cacheToken: Long,
        val accessReady: Boolean,
    )

    private data class CoordinatorTick(
        val shownApps: List<InstalledApp>,
        val cacheToken: Long,
        val accessReady: Boolean,
        val active: Boolean,
        val session: Long,
    )

    private class UserScanStore {
        // Guarded by SdkIndex.lock:
        var passiveCount = 0
        var activeCount = 0
        var coordinatorJob: Job? = null

        val activeFlow = MutableStateFlow(false)
        val activeSession = MutableStateFlow(0L)
        val snapshotFlow = MutableStateFlow(SdkDexSnapshot())
        val stateFlow = MutableStateFlow<SdkIndexState>(SdkIndexState.Idle)

        // Accessed solely by the single coordinator coroutine for this user:
        var catalogRevision: String? = null
        var lastActiveSession = -1L
        var lastAccessReady = false
        private val entries = HashMap<String, ScannedEntry>()

        fun clear() {
            catalogRevision = null
            entries.clear()
            snapshotFlow.value = SdkDexSnapshot()
        }

        fun clearFailures() {
            entries.entries.removeAll { it.value.sdkIds == null }
        }

        fun failedCount(shownApps: List<InstalledApp>): Int = shownApps.count { app ->
            val entry = entries[app.key.packageName]
            entry != null && entry.revision == app.revision() && entry.sdkIds == null
        }

        fun syncAndFindMissing(
            revision: String,
            shownApps: List<InstalledApp>,
            includeFailed: Boolean,
        ): List<InstalledApp> {
            if (catalogRevision != revision) {
                catalogRevision = revision
                entries.clear()
            }
            val shownByPkg = shownApps.associateBy { it.key.packageName }
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val (pkg, entry) = iterator.next()
                val app = shownByPkg[pkg]
                if (app == null || entry.revision != app.revision()) {
                    iterator.remove()
                }
            }
            publishSnapshot(shownApps)
            return shownApps.filter { app ->
                val existing = entries[app.key.packageName]
                when {
                    existing == null -> true
                    existing.revision != app.revision() -> true
                    includeFailed && existing.sdkIds == null -> true
                    else -> false
                }
            }
        }

        fun recordSuccess(app: InstalledApp, sdkIds: Set<String>) {
            entries[app.key.packageName] = ScannedEntry(app.revision(), sdkIds)
        }

        /** Records a failed read without overwriting a valid result for the same app revision. */
        fun recordFailure(app: InstalledApp) {
            val revision = app.revision()
            val existing = entries[app.key.packageName]
            if (existing != null && existing.revision == revision && existing.sdkIds != null) return
            entries[app.key.packageName] = ScannedEntry(revision, sdkIds = null)
        }

        fun publishSnapshot(shownApps: List<InstalledApp>) {
            val matches = buildMap<String, Set<String>> {
                for (app in shownApps) {
                    val pkg = app.key.packageName
                    val entry = this@UserScanStore.entries[pkg]
                    if (entry != null && entry.revision == app.revision() && !entry.sdkIds.isNullOrEmpty()) {
                        put(pkg, entry.sdkIds)
                    }
                }
            }
            snapshotFlow.value = SdkDexSnapshot(
                catalogRevision = catalogRevision,
                matchesByPackage = matches,
            )
        }
    }

    internal companion object {
        const val PUBLISH_BATCH_SIZE = 4
        const val PUBLISH_INTERVAL_MILLIS = 300L
        const val RETRY_MILLIS = 5_000L
    }
}

private data class ScannedEntry(
    val revision: AppRevision,
    val sdkIds: Set<String>?,
)

private data class AppRevision(
    val versionCode: Long,
    val lastUpdateTime: Instant,
    val firstInstallTime: Instant,
    val apkPath: String?,
    val uid: Int?,
)

private fun InstalledApp.revision(): AppRevision = AppRevision(
    versionCode = versionCode,
    lastUpdateTime = lastUpdateTime,
    firstInstallTime = firstInstallTime,
    apkPath = apkPath,
    uid = uid,
)

/** DEX-detected SDK product IDs keyed by package name for one catalog revision. */
data class SdkDexSnapshot(
    val catalogRevision: String? = null,
    val matchesByPackage: Map<String, Set<String>> = emptyMap(),
)

/** Progress of active background DEX scanning for one user. */
sealed interface SdkIndexState {
    /** Not actively scanning (either unobserved or no SDK catalog loaded). */
    data object Idle : SdkIndexState

    /** Actively scanning shown apps sequentially; [done] of [total] apps are accounted for. */
    data class Scanning(val done: Int, val total: Int) : SdkIndexState

    /** All [total] shown apps are accounted for in the current catalog revision; [failed] could not be read. */
    data class Ready(val total: Int, val failed: Int = 0) : SdkIndexState
}
