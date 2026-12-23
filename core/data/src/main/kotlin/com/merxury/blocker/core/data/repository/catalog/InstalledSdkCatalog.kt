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

package com.merxury.blocker.core.data.repository.catalog

import android.database.sqlite.SQLiteException
import com.merxury.blocker.core.data.device.SdkRuleIndex
import com.merxury.blocker.core.database.catalog.CatalogDao
import com.merxury.blocker.core.database.catalog.CatalogStateEntity
import com.merxury.blocker.core.di.FilesDir
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext

private const val SDK_SCANNER_FORMAT = 5

/** Identifies the installed SDK catalog snapshot and whether the latest refresh confirmed it. */
data class SdkCatalogVersion(
    val revision: String,
    val fresh: Boolean,
)

internal data class SdkSnapshot(
    val index: SdkRuleIndex,
    val sequence: Long,
    val digest: String,
    val fresh: Boolean,
    val size: Long,
    val format: Int = SDK_SCANNER_FORMAT,
) {
    /**
     * DEX scan cache revision keyed on scanner format and sdks.json SHA-256 so
     * translation, icon, or component-description updates do not invalidate cached DEX scans.
     */
    val catalogRevision: String get() = "sdk-scanner/$format:$digest"
    val recognitionRevision: String? get() = if (fresh) catalogRevision else null
    val version: SdkCatalogVersion get() = SdkCatalogVersion(catalogRevision, fresh)
}

internal fun interface SdkSnapshotSource {
    suspend fun current(): SdkSnapshot?

    val version: Flow<SdkCatalogVersion?> get() = flow { emit(current()?.version) }
}

/**
 * Loads and caches the active [SdkRuleIndex] from the unified catalog directory
 * (`files/catalog/icon-<sequence>/sdks.json`), synchronized with [CatalogInstaller]
 * and [CatalogDownloader].
 */
@Singleton
internal class InstalledSdkCatalog internal constructor(
    private val dao: CatalogDao,
    private val storage: CatalogStorage,
    @FilesDir private val filesDir: File,
    @Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
    private val availableHeap: () -> Long,
) : SdkSnapshotSource {
    @Inject
    constructor(
        dao: CatalogDao,
        storage: CatalogStorage,
        @FilesDir filesDir: File,
        @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    ) : this(dao, storage, filesDir, ioDispatcher, ::availableHeapBytes)

    private val mutex = Mutex()
    private val snapshotState = MutableStateFlow<SdkSnapshot?>(null)
    private var freshSequence: Long? = null
    private var freshManifestSha256: String? = null
    private var initialBudget: Long? = null
    private var pendingRetainedBytes: Long = 0L
    private var cleanedLegacyFiles = false

    override val version: Flow<SdkCatalogVersion?> = snapshotState.map { it?.version }.distinctUntilChanged()

    override suspend fun current(): SdkSnapshot? = withContext(ioDispatcher) {
        val active = try {
            dao.readState()
        } catch (e: SQLiteException) {
            Timber.w(e, "Cannot read catalog state for SDK snapshot")
            return@withContext null
        } ?: return@withContext null

        val cached = snapshotState.value
        if (cached != null && cached.sequence == active.sequence && cached.digest == active.sdksSha256) {
            return@withContext cached
        }

        mutex.withLock {
            val latest = try {
                dao.readState()
            } catch (e: SQLiteException) {
                Timber.w(e, "Cannot read catalog state for SDK snapshot")
                return@withLock null
            } ?: return@withLock null

            val existing = snapshotState.value
            if (existing != null && existing.sequence == latest.sequence && existing.digest == latest.sdksSha256) {
                return@withLock existing
            }

            val file = storage.sdksFile(latest.sequence)
            if (!file.isFile) {
                snapshotState.value = null
                return@withLock null
            }

            try {
                val expected = CatalogFile(CATALOG_SDKS, file.length(), latest.sdksSha256)
                val index = decodeVerifiedUnlocked(file, expected, currentCoroutineContext(), SdkRuleIndex.Companion::decodeInstalled)
                val isFresh = freshSequence == latest.sequence && freshManifestSha256 == latest.manifestSha256
                SdkSnapshot(
                    index = index,
                    sequence = latest.sequence,
                    digest = latest.sdksSha256,
                    fresh = isFresh,
                    size = file.length(),
                ).also { snapshotState.value = it }
            } catch (e: InsufficientIndexMemory) {
                Timber.w(e, "Insufficient memory to open installed SDK catalog")
                null
            } catch (e: InvalidCatalog) {
                Timber.w(e, "Corrupt installed SDK catalog for sequence %d", latest.sequence)
                snapshotState.value = null
                null
            } catch (e: IOException) {
                Timber.w(e, "Cannot read installed SDK catalog for sequence %d", latest.sequence)
                null
            } catch (e: IllegalArgumentException) {
                Timber.w(e, "Invalid installed SDK catalog for sequence %d", latest.sequence)
                snapshotState.value = null
                null
            }
        }
    }

    /**
     * Validates and decodes [file] for an in-flight install while reserving its estimated retained
     * heap footprint until the caller invokes [releasePending] (or commits via [onInstalled]).
     */
    suspend fun decodeForInstall(
        file: File,
        expected: CatalogFile,
        allowedRuleIds: Set<Long>?,
        context: CoroutineContext,
    ): SdkRuleIndex = mutex.withLock {
        val index = decodeVerifiedUnlocked(file, expected, context) { SdkRuleIndex.decode(it, allowedRuleIds) }
        pendingRetainedBytes += index.estimatedRetainedBytes
        index
    }

    suspend fun releasePending(bytes: Long) = withContext(NonCancellable) {
        mutex.withLock {
            pendingRetainedBytes = (pendingRetainedBytes - bytes).coerceAtLeast(0L)
        }
    }

    suspend fun onInstalled(snapshot: SdkSnapshot, manifestSha256: String) = withContext(NonCancellable) {
        mutex.withLock {
            if (snapshot.fresh) {
                freshSequence = snapshot.sequence
                freshManifestSha256 = manifestSha256
            } else if (freshSequence != snapshot.sequence || freshManifestSha256 != manifestSha256) {
                freshSequence = null
                freshManifestSha256 = null
            }
            snapshotState.value = snapshot
            cleanupLegacyFiles()
        }
    }

    /** Marks the installed catalog fresh only if Room still points to [state]. */
    suspend fun markFresh(state: CatalogStateEntity) = withContext(NonCancellable) {
        mutex.withLock {
            val active = try {
                dao.readState()
            } catch (e: SQLiteException) {
                Timber.w(e, "Cannot verify active catalog state while marking fresh")
                return@withLock
            }
            if (active == null || active.sequence != state.sequence || active.manifestSha256 != state.manifestSha256) {
                return@withLock
            }
            freshSequence = state.sequence
            freshManifestSha256 = state.manifestSha256
            val current = snapshotState.value
            if (current != null && current.sequence == state.sequence && current.digest == state.sdksSha256 && !current.fresh) {
                snapshotState.value = current.copy(fresh = true)
            }
            cleanupLegacyFiles()
        }
    }

    /**
     * Marks freshness stale unless a newer installation than [expectedSequence]/[expectedManifestSha256]
     * has already been committed.
     */
    suspend fun markStale(expectedSequence: Long? = null, expectedManifestSha256: String? = null) = withContext(NonCancellable) {
        mutex.withLock {
            if (expectedSequence != null) {
                val active = try {
                    dao.readState()
                } catch (e: SQLiteException) {
                    null
                }
                if (active != null &&
                    (
                        active.sequence > expectedSequence ||
                            (expectedManifestSha256 != null && active.sequence == expectedSequence && active.manifestSha256 != expectedManifestSha256)
                        )
                ) {
                    return@withLock
                }
            }
            freshSequence = null
            freshManifestSha256 = null
            val current = snapshotState.value
            if (current != null && current.fresh) {
                snapshotState.value = current.copy(fresh = false)
            }
        }
    }

    private fun decodeVerifiedUnlocked(
        file: File,
        expected: CatalogFile,
        context: CoroutineContext,
        decode: (InputStream) -> SdkRuleIndex,
    ): SdkRuleIndex {
        FileInputStream(file).use { stream ->
            verifyCatalog(stream.channel.size() == expected.size) {
                "SDK catalog size mismatch: expected ${expected.size}, got ${stream.channel.size()}"
            }
            val verified = VerifiedCatalogFile(stream, expected)
            val currentAvailable = availableHeap()
            val retained = snapshotState.value?.index?.estimatedRetainedBytes ?: 0L
            // Bound by both the cold startup budget (minus retained + pending indexes) and live
            // heap availability without deducting the already-allocated pending index twice.
            val coldRemaining = initialBudget?.minus(retained)?.minus(pendingRetainedBytes) ?: currentAvailable
            val remaining = minOf(currentAvailable, coldRemaining).coerceAtLeast(0L)
            try {
                checkSdkIndexCapacity(verified, context, remaining)
            } catch (e: CharacterCodingException) {
                throw InvalidCatalog("Invalid UTF-8 in $CATALOG_SDKS", e)
            }
            verified.verify()
            stream.channel.position(0)
            val index = try {
                decode(
                    object : FilterInputStream(stream) {
                        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                            context.ensureActive()
                            return super.read(buffer, offset, length)
                        }

                        override fun read(): Int {
                            context.ensureActive()
                            return super.read()
                        }
                    },
                )
            } catch (e: IllegalArgumentException) {
                // Covers both SerializationException (subclass of IllegalArgumentException) and require() checks.
                throw InvalidCatalog("Invalid $CATALOG_SDKS: ${e.message}", e)
            }
            context.ensureActive()
            if (initialBudget == null) initialBudget = currentAvailable
            return index
        }
    }

    private fun cleanupLegacyFiles() {
        if (cleanedLegacyFiles) return
        cleanedLegacyFiles = true
        for (name in listOf("sdk-catalog-v1", "sdk-catalog-v2")) {
            val legacy = filesDir.resolve(name)
            if (legacy.exists() && !legacy.delete()) {
                Timber.w("Cannot delete obsolete %s", name)
            }
        }
    }
}
