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

import com.merxury.blocker.core.data.device.SdkRuleIndex
import com.merxury.blocker.core.di.FilesDir
import com.merxury.blocker.core.model.preference.RuleServerProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

private const val HEADER_LIMIT = 4096
private const val BODY_LIMIT = 4 * 1024 * 1024

@Serializable
private data class SdkHeader(val format: Int, val sequence: Long, val size: Int, val sha256: String) {
    init {
        require(format == 1 && sequence > 0 && size in 1..BODY_LIMIT && sha256.matches(Regex("[0-9a-f]{64}")))
    }

    fun verify(body: ByteArray) {
        require(body.size == size && MessageDigest.getInstance("SHA-256").digest(body).toHexString() == sha256)
    }
}

internal data class SdkSnapshot(
    val index: SdkRuleIndex,
    val sequence: Long,
    val digest: String,
    val fresh: Boolean,
    val size: Int,
) {
    val recognitionRevision: String? get() = if (fresh) "sdk-scanner/1:$sequence:$digest" else null
}

internal fun interface SdkSnapshotSource {
    fun current(): SdkSnapshot?
}

/** Runs on the IO dispatcher. Network requests leave the local snapshot available to readers. */
@Singleton
internal class SdkCatalog @Inject constructor(
    @FilesDir filesDir: File,
    private val fetcher: CatalogHttpFetcher,
) : SdkSnapshotSource {
    private val file = filesDir.resolve("sdk-catalog-v1")
    private val refreshLock = Mutex()
    private val localLock = Any()
    private var installed: SdkSnapshot? = null
    private var storedHeader: SdkHeader? = null

    override fun current(): SdkSnapshot? = synchronized(localLock) {
        installed ?: if (file.exists()) {
            try {
                readStored().also { installed = it }
            } catch (e: IOException) {
                Timber.w(e, "Unreadable SDK catalog, waiting for refresh")
                null
            } catch (e: IllegalArgumentException) {
                Timber.w("Invalid stored SDK catalog, waiting for refresh")
                null
            }
        } else {
            null
        }
    }

    /** If the refresh fails, readers can still use the last valid snapshot, marked stale. */
    suspend fun refresh(provider: RuleServerProvider): CatalogUpdateResult.Failed? = refreshLock.withLock {
        val root = when (provider) {
            RuleServerProvider.GITHUB -> "https://raw.githubusercontent.com/lihenggui/blocker-catalog/sdk-v1"
            RuleServerProvider.GITLAB -> "https://gitlab.com/mercuryli/blocker-catalog/-/raw/sdk-v1"
        }
        try {
            val raw = download("$root/manifest.json", HEADER_LIMIT)
            val header = decodeHeader(raw)
            val previous = current()
            val floor = synchronized(localLock) { storedHeader }
            require(floor == null || header.sequence > floor.sequence || header == floor)
            if (previous != null && header.sequence == previous.sequence) {
                require(header.sha256 == previous.digest && header.size == previous.size)
                currentCoroutineContext().ensureActive()
                synchronized(localLock) { if (!previous.fresh) installed = previous.copy(fresh = true) }
            } else {
                val body = download("$root/rules/${header.sha256}.json", header.size)
                header.verify(body)
                val snapshot = SdkSnapshot(SdkRuleIndex.decode(body), header.sequence, header.sha256, true, header.size)
                currentCoroutineContext().ensureActive()
                commit(raw, body, snapshot)
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            invalidate()
            val reason = when (e) {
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
        installed = installed?.copy(fresh = false)
    }

    private suspend fun download(url: String, limit: Int): ByteArray {
        val context = currentCoroutineContext()
        val output = ByteArrayOutputStream()
        fetcher.fetch(url) { input, length ->
            output.reset()
            verifyCatalog(length <= limit) { "Oversized SDK catalog" }
            input.copyCatalogBytes(output, limit.toLong(), "SDK catalog", context)
        }
        return output.toByteArray()
    }

    private fun decodeHeader(raw: ByteArray) = Json.decodeFromString<SdkHeader>(raw.decodeToString(throwOnInvalidSequence = true))

    private fun readStored(): SdkSnapshot = DataInputStream(FileInputStream(file).buffered()).use { input ->
        val size = input.readInt()
        require(size in 1..HEADER_LIMIT)
        val header = decodeHeader(ByteArray(size).also(input::readFully))
        storedHeader = header
        val body = ByteArray(header.size).also(input::readFully)
        require(input.read() == -1)
        header.verify(body)
        SdkSnapshot(SdkRuleIndex.decode(body), header.sequence, header.sha256, false, header.size)
    }

    private suspend fun commit(header: ByteArray, body: ByteArray, snapshot: SdkSnapshot) {
        val stage = File.createTempFile("sdk-", ".tmp", file.parentFile)
        try {
            FileOutputStream(stage).use { stream ->
                val output = DataOutputStream(stream)
                output.writeInt(header.size)
                output.write(header)
                output.write(body)
                stream.fd.sync()
            }
            val context = currentCoroutineContext()
            synchronized(localLock) {
                context.ensureActive()
                if (!stage.renameTo(file)) throw IOException("Cannot install SDK catalog")
                storedHeader = SdkHeader(1, snapshot.sequence, snapshot.size, snapshot.digest)
                installed = snapshot
            }
        } finally {
            if (stage.exists() && !stage.delete()) Timber.w("Cannot clean up SDK catalog staging file")
        }
    }
}
