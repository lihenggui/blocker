// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.data.repository.catalog

import android.database.sqlite.SQLiteException
import com.merxury.blocker.core.data.device.SdkRuleIndex
import com.merxury.blocker.core.database.catalog.CatalogComponentWithText
import com.merxury.blocker.core.database.catalog.CatalogDao
import com.merxury.blocker.core.database.catalog.CatalogRuleWithText
import com.merxury.blocker.core.database.catalog.CatalogStateEntity
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class CatalogInstaller @Inject constructor(
    private val dao: CatalogDao,
    private val storage: CatalogStorage,
    private val sdkCatalog: InstalledSdkCatalog,
    @Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
) {
    private val mutex = Mutex()
    private val _repairVersion = MutableStateFlow(0L)
    private var cleanedRetiredDirectories = false

    /** Increments whenever an in-place same-sequence file repair completes. */
    val repairVersion: StateFlow<Long> = _repairVersion.asStateFlow()

    suspend fun install(source: CatalogSource, markFresh: Boolean = false): CatalogInstallResult = withContext(ioDispatcher) {
        mutex.withLock {
            var sequence: Long? = null
            try {
                val manifestBytes = inCatalogFile(CATALOG_MANIFEST) { source.open(CATALOG_MANIFEST).use { it.readBytes() } }
                val manifest = CatalogManifest.parse(manifestBytes)
                sequence = manifest.state.sequence

                val active = dao.readState()
                // Screens can still hold an icon path after a newer sequence commits. Only
                // remove directories retired before this process started installing catalogs.
                if (!cleanedRetiredDirectories && active != null) {
                    storage.deleteOlderThan(active.sequence)
                }
                cleanedRetiredDirectories = true
                existingInstall(manifest, active, markFresh)?.let { return@withLock it }
                manifest.verifyPaths(source.paths())
                if (active != null && active.sequence == manifest.state.sequence) {
                    repairExistingFiles(source, manifest, manifestBytes, markFresh)
                } else {
                    val rules = source.readVerified(manifest.files.getValue(CATALOG_RULES)) {
                        readCatalogRules(it, manifest.files.keys)
                    }
                    installNew(source, manifest, manifestBytes, rules, markFresh)
                }
            } catch (e: InsufficientIndexMemory) {
                Timber.w(e, "Insufficient memory to install catalog sequence %s", sequence ?: "unknown")
                CatalogInstallResult.InsufficientMemory
            } catch (e: IOException) {
                reject(sequence, e)
            } catch (e: SQLiteException) {
                reject(sequence, e)
            }
        }
    }

    private suspend fun existingInstall(
        manifest: CatalogManifest,
        active: CatalogStateEntity?,
        markFresh: Boolean,
    ): CatalogInstallResult? {
        val sequence = manifest.state.sequence
        if (active == null || sequence > active.sequence) return null
        if (sequence == active.sequence) {
            verifyCatalog(active.manifestSha256 == manifest.manifestSha256) {
                "Sequence $sequence has a different manifest"
            }
            if (!hasIntactFiles(manifest, active)) return null
            if (markFresh) sdkCatalog.markFresh(active)
        }
        return CatalogInstallResult.SkippedNotNewer
    }

    /**
     * Verifies the stored manifest, `sdks.json`, and every listed icon file on disk by streaming
     * size and SHA-256 digests so even same-length corruption triggers repair.
     */
    internal suspend fun hasIntactFiles(manifest: CatalogManifest, active: CatalogStateEntity): Boolean {
        val context = currentCoroutineContext()
        val storedManifest = storage.manifestFile(active.sequence)
        if (!storedManifest.isFile) return false
        val manifestFile = CatalogFile(CATALOG_MANIFEST, storedManifest.length(), active.manifestSha256)
        if (!verifyDiskFile(storedManifest, manifestFile)) return false

        val directory = storage.directory(active.sequence)
        for (file in manifest.files.values) {
            context.ensureActive()
            if (file.path != CATALOG_SDKS && !isIconPath(file.path)) continue
            val diskFile = directory.resolve(file.path)
            if (!diskFile.isFile || diskFile.length() != file.size) return false
            if (!verifyDiskFile(diskFile, file)) return false
        }
        return true
    }

    private suspend fun verifyDiskFile(diskFile: File, expected: CatalogFile): Boolean {
        val context = currentCoroutineContext()
        return try {
            VerifiedCatalogFile(diskFile.inputStream().buffered(), expected).use { stream ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    context.ensureActive()
                    if (stream.read(buffer) < 0) break
                }
                stream.verify()
            }
            true
        } catch (e: InvalidCatalog) {
            Timber.w(e, "Corrupt installed catalog file %s", expected.path)
            false
        } catch (e: IOException) {
            Timber.w(e, "Cannot read installed catalog file %s", expected.path)
            false
        }
    }

    /**
     * Repairs damaged or missing on-disk files for the already-committed sequence by atomically
     * replacing individual verified files in place, without clearing Room or leaving a missing
     * directory window on crash.
     */
    private suspend fun repairExistingFiles(
        source: CatalogSource,
        manifest: CatalogManifest,
        manifestBytes: ByteArray,
        markFresh: Boolean,
    ): CatalogInstallResult {
        val state = manifest.state
        val sdksMeta = manifest.files.getValue(CATALOG_SDKS)
        val directory = storage.directory(state.sequence)
        val ruleIds = dao.readRules().map { it.rule.id }.toSet()
        var pendingBytes = 0L
        try {
            // Validate replacement sdks.json into a temp file before touching any active file.
            val sdksTarget = directory.resolve(CATALOG_SDKS)
            var decodedIndex: SdkRuleIndex? = null
            storage.writeFileAtomically(sdksTarget) { tmpSdks ->
                source.readVerified(sdksMeta) { input ->
                    tmpSdks.outputStream().buffered().use { input.copyTo(it) }
                }
                val index = sdkCatalog.decodeForInstall(
                    file = tmpSdks,
                    expected = sdksMeta,
                    allowedRuleIds = ruleIds,
                    context = currentCoroutineContext(),
                )
                pendingBytes = index.estimatedRetainedBytes
                decodedIndex = index
            }
            val sdkIndex = checkNotNull(decodedIndex)

            // Atomically replace any missing or corrupt icon files.
            for (file in manifest.files.values.filter { isIconPath(it.path) }) {
                currentCoroutineContext().ensureActive()
                val target = directory.resolve(file.path)
                if (target.isFile && target.length() == file.size && verifyDiskFile(target, file)) continue
                storage.writeFileAtomically(target) { tmpIcon ->
                    source.readVerified(file) { input ->
                        tmpIcon.outputStream().buffered().use { input.copyTo(it) }
                    }
                }
            }

            // Write catalog.json last so an interrupted repair is detected on next startup.
            storage.writeFileAtomically(directory.resolve(CATALOG_MANIFEST)) { tmpManifest ->
                tmpManifest.writeBytes(manifestBytes)
            }

            withContext(NonCancellable) {
                sdkCatalog.onInstalled(
                    snapshot = SdkSnapshot(
                        index = sdkIndex,
                        sequence = state.sequence,
                        digest = sdksMeta.sha256,
                        fresh = markFresh,
                        size = sdksMeta.size,
                    ),
                    manifestSha256 = manifest.manifestSha256,
                )
                _repairVersion.update { it + 1 }
            }
            return CatalogInstallResult.Installed(state)
        } finally {
            if (pendingBytes > 0L) sdkCatalog.releasePending(pendingBytes)
        }
    }

    private suspend fun installNew(
        source: CatalogSource,
        manifest: CatalogManifest,
        manifestBytes: ByteArray,
        rules: List<CatalogRuleWithText>,
        markFresh: Boolean,
    ): CatalogInstallResult {
        val state = manifest.state
        val sdksMeta = manifest.files.getValue(CATALOG_SDKS)
        val ruleIds = rules.map { it.rule.id }.toSet()
        val directory = storage.directory(state.sequence)
        var pendingBytes = 0L
        var preparedSnapshot: SdkSnapshot? = null
        try {
            storage.prepare(directory)
            writeIcons(source, manifest, directory)
            val sdksTarget = directory.resolve(CATALOG_SDKS)
            source.readVerified(sdksMeta) { input ->
                sdksTarget.outputStream().buffered().use { input.copyTo(it) }
            }
            val sdkIndex = sdkCatalog.decodeForInstall(
                file = sdksTarget,
                expected = sdksMeta,
                allowedRuleIds = ruleIds,
                context = currentCoroutineContext(),
            )
            pendingBytes = sdkIndex.estimatedRetainedBytes
            preparedSnapshot = SdkSnapshot(
                index = sdkIndex,
                sequence = state.sequence,
                digest = sdksMeta.sha256,
                fresh = markFresh,
                size = sdksMeta.size,
            )
            // Preserve the manifest bytes with the directory so integrity checks survive restarts.
            directory.resolve(CATALOG_MANIFEST).writeBytes(manifestBytes)
            return dao.writeTransaction {
                existingInstall(manifest, dao.readState(), markFresh)?.let { return@writeTransaction it }
                dao.clearAll()
                rules.chunked(IMPORT_BATCH_SIZE).forEach { batch ->
                    dao.insertRules(batch.map { it.rule })
                    dao.insertRuleTexts(batch.flatMap { it.texts })
                }
                importComponents(source, manifest, ruleIds, sdkIndex)
                dao.insertState(
                    CatalogStateEntity(
                        format = state.format,
                        sequence = state.sequence,
                        sourceCommit = state.sourceCommit,
                        publishedAt = state.publishedAt,
                        manifestSha256 = manifest.manifestSha256,
                        sdksSha256 = sdksMeta.sha256,
                    ),
                )
                CatalogInstallResult.Installed(state)
            }
        } finally {
            if (pendingBytes > 0L) sdkCatalog.releasePending(pendingBytes)
            // Cancellation can race the transaction's return. Reconcile against the committed Room
            // state under NonCancellable so committed installs always publish their SDK snapshot
            // and uncommitted directories are always deleted.
            withContext(NonCancellable) {
                finishInstall(state.sequence, manifest.manifestSha256, directory, preparedSnapshot)
            }
        }
    }

    private suspend fun writeIcons(source: CatalogSource, manifest: CatalogManifest, directory: File) {
        for (file in manifest.files.values.filter { isIconPath(it.path) }) {
            currentCoroutineContext().ensureActive()
            val output = directory.resolve(file.path)
            val parent = checkNotNull(output.parentFile)
            if (!parent.isDirectory && !parent.mkdirs()) {
                throw IOException("Cannot create parent directory for ${file.path}")
            }
            source.readVerified(file) { input -> output.outputStream().buffered().use { input.copyTo(it) } }
        }
    }

    private suspend fun importComponents(
        source: CatalogSource,
        manifest: CatalogManifest,
        ruleIds: Set<Long>,
        sdkIndex: SdkRuleIndex,
    ) {
        val batch = ArrayList<CatalogComponentWithText>(IMPORT_BATCH_SIZE)
        var previous: String? = null
        val seenSdkComponents = HashSet<String>(sdkIndex.knownComponentClasses.size)
        source.readVerified(manifest.files.getValue(CATALOG_COMPONENTS)) { input ->
            InputStreamReader(input, Charsets.UTF_8.newDecoder()).buffered().lineSequence().forEachIndexed { index, line ->
                currentCoroutineContext().ensureActive()
                val component = inCatalogFile("line ${index + 1}") {
                    val row = readCatalogComponent(line, ruleIds)
                    val name = row.component.name
                    verifyCatalog(previous?.precedes(name) != false) { "Component names must be sorted and unique" }
                    previous = name
                    if (name in sdkIndex.sharedComponentClasses) {
                        verifyCatalog(row.component.sdkRuleId == null) {
                            "Shared SDK component $name must not have sdkRuleId"
                        }
                        seenSdkComponents.add(name)
                    } else if (name in sdkIndex.exclusiveComponentRuleIds) {
                        val expectedRuleId = sdkIndex.exclusiveComponentRuleIds[name]
                        if (expectedRuleId != null) {
                            verifyCatalog(row.component.sdkRuleId == expectedRuleId.toLong()) {
                                "SDK component $name must link to sdkRuleId $expectedRuleId"
                            }
                        }
                        seenSdkComponents.add(name)
                    }
                    row
                }
                batch.add(component)
                if (batch.size == IMPORT_BATCH_SIZE) insertComponentBatch(batch)
            }
            if (batch.isNotEmpty()) insertComponentBatch(batch)
        }
        if (seenSdkComponents.size != sdkIndex.knownComponentClasses.size) {
            val missing = (sdkIndex.knownComponentClasses - seenSdkComponents).first()
            throw InvalidCatalog("Missing component description for SDK component $missing")
        }
    }

    private suspend fun insertComponentBatch(batch: MutableList<CatalogComponentWithText>) {
        dao.insertComponents(batch.map { it.component })
        dao.insertComponentTexts(batch.flatMap { it.texts })
        batch.clear()
    }

    private suspend fun finishInstall(
        sequence: Long,
        manifestSha256: String,
        directory: File,
        preparedSnapshot: SdkSnapshot?,
    ) {
        val active = try {
            dao.readState()
        } catch (e: SQLiteException) {
            // If commit status is unknown, the next install can clean up these files.
            Timber.w(e, "Cannot read catalog state while cleaning up sequence %d", sequence)
            return
        }
        if (active != null && active.sequence == sequence && active.manifestSha256 == manifestSha256) {
            if (preparedSnapshot != null) {
                sdkCatalog.onInstalled(preparedSnapshot, manifestSha256)
            }
        } else if (active?.sequence != sequence) {
            storage.delete(directory)
        }
    }

    private fun reject(sequence: Long?, e: Exception): CatalogInstallResult.Rejected {
        Timber.w(e, "Catalog install failed for sequence %s", sequence ?: "unknown")
        return CatalogInstallResult.Rejected(e.message ?: e.javaClass.simpleName)
    }
}

private const val IMPORT_BATCH_SIZE = 400
