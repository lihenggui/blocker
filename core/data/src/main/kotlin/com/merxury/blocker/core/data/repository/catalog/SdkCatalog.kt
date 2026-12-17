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

import android.annotation.SuppressLint
import com.merxury.blocker.core.data.device.SdkRuleIndex
import com.merxury.blocker.core.di.FilesDir
import com.merxury.blocker.core.model.preference.RuleServerProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

private const val SDK_FORMAT = 2
private const val HEADER_LIMIT = 4096

@Serializable
private data class SdkHeader(val format: Int, val sequence: Long, val size: Long, val sha256: String) {
    init {
        require(sequence > 0 && size > 0 && sha256.matches(Regex("[0-9a-f]{64}")))
    }
}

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
    val format: Int = SDK_FORMAT,
) {
    val catalogRevision: String get() = "sdk-scanner/$format:$sequence:$digest"
    val recognitionRevision: String? get() = if (fresh) catalogRevision else null
    val version: SdkCatalogVersion get() = SdkCatalogVersion(catalogRevision, fresh)
}

internal fun interface SdkSnapshotSource {
    fun current(): SdkSnapshot?

    val version: Flow<SdkCatalogVersion?> get() = flowOf(current()?.version)
}

/** Runs on the IO dispatcher. Network requests leave the local snapshot available to readers. */
@Singleton
internal class SdkCatalog(
    filesDir: File,
    private val availableHeap: () -> Long,
    private val bundled: BundledSdkCatalogSource?,
    private val fetcher: CatalogHttpFetcher,
) : SdkSnapshotSource {
    internal constructor(
        filesDir: File,
        fetcher: CatalogHttpFetcher,
    ) : this(filesDir, ::availableHeapBytes, null, fetcher)

    @Inject
    constructor(
        @FilesDir filesDir: File,
        bundled: BundledSdkCatalogSource,
        fetcher: CatalogHttpFetcher,
    ) : this(filesDir, ::availableHeapBytes, bundled, fetcher)

    private val file = filesDir.resolve("sdk-catalog-v$SDK_FORMAT")
    private val legacy = filesDir.resolve("sdk-catalog-v1")
    private val refreshLock = Mutex()
    private val localLock = Any()

    private val snapshotState = MutableStateFlow<SdkSnapshot?>(null)
    private var storedHeader: SdkHeader? = null
    private var initialBudget: Long? = null

    override val version: Flow<SdkCatalogVersion?> = snapshotState.map { it?.version }.distinctUntilChanged()

    override fun current(): SdkSnapshot? = try {
        loadCurrent(EmptyCoroutineContext)
    } catch (e: InsufficientIndexMemory) {
        Timber.w(e, "Insufficient memory to open the SDK catalog")
        null
    }

    private fun loadCurrent(context: CoroutineContext): SdkSnapshot? = snapshotState.value ?: synchronized(localLock) {
        snapshotState.value ?: readLocal { stream, header ->
            readSnapshot(stream, header, fresh = false, context).also { snapshotState.value = it }
        }
    }

    private fun <T> readLocal(read: (FileInputStream, SdkHeader) -> T): T? {
        val source = if (file.exists()) file else legacy
        if (!source.exists()) return null
        return try {
            FileInputStream(source).use { stream ->
                val input = DataInputStream(stream)
                val size = input.readInt()
                require(size in 1..HEADER_LIMIT)
                val header = decodeHeader(ByteArray(size).also(input::readFully))
                require(header.format == if (source == file) SDK_FORMAT else 1)
                storedHeader = header
                read(stream, header)
            }
        } catch (e: IOException) {
            Timber.w(e, "Unreadable SDK catalog, waiting for refresh")
            null
        } catch (e: IllegalArgumentException) {
            Timber.w("Invalid stored SDK catalog, waiting for refresh")
            null
        }
    }

    /**
     * Installs the bundled offline SDK catalog seed when no equal or newer v2 catalog is already
     * stored locally. Leaves the installed snapshot marked stale (`fresh = false`) until a remote
     * refresh confirms or supersedes it.
     */
    suspend fun installBundled(): Boolean = refreshLock.withLock {
        val source = bundled ?: return@withLock false
        val context = currentCoroutineContext()
        try {
            val raw = source.openManifest()?.use { input ->
                val output = ByteArrayOutputStream()
                input.copyCatalogBytes(output, HEADER_LIMIT.toLong(), "Bundled SDK catalog", context)
                output.toByteArray()
            } ?: return@withLock false
            val header = decodeHeader(raw)
            require(header.format == SDK_FORMAT)
            val (floor, hasExistingV2) = synchronized(localLock) {
                val existing = storedHeader ?: readLocal { _, stored -> stored }
                existing to file.exists()
            }
            if (floor != null && floor.format == SDK_FORMAT && floor.sequence >= header.sequence) {
                return@withLock false
            }
            if (floor == null && hasExistingV2) {
                Timber.w("Skipping bundled SDK catalog because existing local v%d file could not be read", SDK_FORMAT)
                return@withLock false
            }
            val rulesStream = source.openRules() ?: return@withLock false
            rulesStream.use { input ->
                installToStage(raw, header, fresh = false) { stage ->
                    writeStageFile(stage, raw, input, header.size, "Bundled SDK catalog", context)
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            context.ensureActive()
            Timber.w(e, "Cannot install bundled SDK catalog")
            false
        }
    }

    /** If the refresh fails, readers can still use the last valid snapshot, marked stale. */
    suspend fun refresh(provider: RuleServerProvider): CatalogUpdateResult.Failed? = refreshLock.withLock {
        val root = when (provider) {
            RuleServerProvider.GITHUB -> "https://raw.githubusercontent.com/lihenggui/blocker-catalog/sdk-v$SDK_FORMAT"
            RuleServerProvider.GITLAB -> "https://gitlab.com/mercuryli/blocker-catalog/-/raw/sdk-v$SDK_FORMAT"
        }
        try {
            val raw = downloadHeader("$root/manifest.json")
            val header = decodeHeader(raw)
            require(header.format == SDK_FORMAT)
            // A cold update needs the rollback floor, not a second copy of the old index.
            val floor = synchronized(localLock) { storedHeader ?: readLocal { _, stored -> stored } }
            // Each format has its own sequence. A verified v1 cache is usable offline until the first v2 install.
            require(floor == null || floor.format < header.format || header.sequence > floor.sequence || header == floor)
            val previous = if (header == floor) loadCurrent(currentCoroutineContext()) else null
            if (previous != null) {
                require(header.sequence == previous.sequence && header.sha256 == previous.digest && header.size == previous.size)
                currentCoroutineContext().ensureActive()
                synchronized(localLock) { if (!previous.fresh) snapshotState.value = previous.copy(fresh = true) }
            } else {
                install(root, raw, header)
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            invalidate()
            val reason = when (e) {
                is InsufficientIndexMemory -> CatalogUpdateResult.Reason.INSUFFICIENT_MEMORY
                is CatalogNetworkException -> CatalogUpdateResult.Reason.NETWORK
                is InvalidCatalog, is IllegalArgumentException, is CharacterCodingException -> CatalogUpdateResult.Reason.INVALID_DATA
                is IOException, is SecurityException -> CatalogUpdateResult.Reason.LOCAL_STORAGE
                else -> throw e
            }
            Timber.w("SDK catalog update failed for %s (%s)", provider.name, reason)
            CatalogUpdateResult.Failed(reason, "SDK catalog")
        }
    }

    private fun invalidate() = synchronized(localLock) {
        snapshotState.value = snapshotState.value?.copy(fresh = false)
    }

    private suspend fun downloadHeader(url: String): ByteArray {
        val context = currentCoroutineContext()
        val output = ByteArrayOutputStream()
        fetcher.fetch(url) { input, length ->
            output.reset()
            verifyCatalog(length <= HEADER_LIMIT) { "Oversized SDK catalog" }
            input.copyCatalogBytes(output, HEADER_LIMIT.toLong(), "SDK catalog", context)
        }
        return output.toByteArray()
    }

    private fun decodeHeader(raw: ByteArray) = Json.decodeFromString<SdkHeader>(raw.decodeToString(throwOnInvalidSequence = true))

    private fun readSnapshot(
        stream: FileInputStream,
        header: SdkHeader,
        fresh: Boolean,
        context: CoroutineContext,
    ): SdkSnapshot {
        val start = stream.channel.position()
        verifyCatalog(stream.channel.size() - start == header.size) { "SDK catalog size mismatch" }
        val metadata = CatalogFile("sdk/rules.json", header.size, header.sha256)
        val verified = VerifiedCatalogFile(stream, metadata)
        // Sample the host's heap use before building the first index. Later readings
        // can include temporary objects from the last decode awaiting collection.
        val budget = initialBudget ?: availableHeap()
        val retained = snapshotState.value?.index?.estimatedRetainedBytes ?: 0L
        checkSdkIndexCapacity(verified, context, budget - retained)
        verified.verify()
        stream.channel.position(start)
        val index = SdkRuleIndex.decode(object : FilterInputStream(stream) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                context.ensureActive()
                return super.read(buffer, offset, length)
            }

            override fun read(): Int {
                context.ensureActive()
                return super.read()
            }
        })
        context.ensureActive()
        initialBudget = budget
        return SdkSnapshot(index, header.sequence, header.sha256, fresh, header.size, header.format)
    }

    // An optional catalog refresh should not evict cached files to make space.
    private suspend fun install(root: String, raw: ByteArray, header: SdkHeader) {
        val context = currentCoroutineContext()
        installToStage(raw, header, fresh = true) { stage ->
            fetcher.fetch("$root/rules/${header.sha256}.json") { input, length ->
                verifyCatalog(length == -1L || length == header.size) { "SDK catalog size mismatch" }
                writeStageFile(stage, raw, input, header.size, "SDK catalog", context)
            }
        }
    }

    @SuppressLint("UsableSpace")
    private suspend fun installToStage(
        raw: ByteArray,
        header: SdkHeader,
        fresh: Boolean,
        populateStage: suspend (File) -> Unit,
    ) {
        val context = currentCoroutineContext()
        val stage = File.createTempFile("sdk-", ".tmp", file.parentFile)
        try {
            if (header.size > synchronized(localLock) { initialBudget ?: availableHeap() }) throw InsufficientIndexMemory()
            val prefixSize = Int.SIZE_BYTES + raw.size.toLong()
            if (header.size > stage.usableSpace - prefixSize) throw IOException("Insufficient space for SDK catalog")
            populateStage(stage)
            synchronized(localLock) {
                val snapshot = FileInputStream(stage).use { stream ->
                    stream.channel.position(prefixSize)
                    readSnapshot(stream, header, fresh = fresh, context)
                }
                context.ensureActive()
                if (!stage.renameTo(file)) throw IOException("Cannot install SDK catalog")
                storedHeader = header
                snapshotState.value = snapshot
            }
        } finally {
            if (stage.exists() && !stage.delete()) Timber.w("Cannot clean up SDK catalog staging file")
        }
    }

    private fun writeStageFile(
        stage: File,
        raw: ByteArray,
        input: InputStream,
        expectedSize: Long,
        label: String,
        context: CoroutineContext,
    ) {
        FileOutputStream(stage).use { stream ->
            val output = DataOutputStream(stream)
            output.writeInt(raw.size)
            output.write(raw)
            input.copyCatalogBytes(output, expectedSize, label, context)
            stream.fd.sync()
        }
    }
}
