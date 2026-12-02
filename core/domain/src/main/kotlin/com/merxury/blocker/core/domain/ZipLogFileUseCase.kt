/*
 * Copyright 2025 Blocker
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

package com.merxury.blocker.core.domain

import com.merxury.blocker.core.di.CacheDir
import com.merxury.blocker.core.di.FilesDir
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.logging.LOG_DIR
import com.merxury.blocker.core.logging.LogFileLock
import com.merxury.blocker.core.logging.ProcessExitReasonProvider
import com.merxury.blocker.core.utils.ZipArchiver
import com.merxury.blocker.core.utils.isSymbolicLink
import com.merxury.blocker.core.utils.listFilesRecursively
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.inject.Inject

private const val EXIT_REASONS_FILE = "exit-reasons.txt"
private const val STAGING_DIR_PREFIX = "log-stage-"
private const val STALE_STAGING_AGE_MS = 24L * 60 * 60 * 1000

class ZipLogFileUseCase
@Inject
constructor(
    @CacheDir private val cacheDir: File,
    @FilesDir private val filesDir: File,
    @Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
    private val processExitReasonProvider: ProcessExitReasonProvider,
) {
    suspend operator fun invoke(): File? = withContext(ioDispatcher) {
        val logFolder = filesDir.resolve(LOG_DIR)
        val diagnostics = try {
            processExitReasonProvider.readExitDiagnostics()
                ?.takeIf { it.summary.isNotBlank() || it.binaryTraces.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Failed to read process exit diagnostics; continuing with log files")
            null
        }
        val extraEntries = buildMap<String, ByteArray> {
            if (diagnostics != null) {
                if (diagnostics.summary.isNotBlank()) {
                    put(EXIT_REASONS_FILE, diagnostics.summary.encodeToByteArray())
                }
                putAll(diagnostics.binaryTraces)
            }
        }

        var stagingDir: File? = null
        try {
            // Snapshot finalized log files while holding LogFileLock so we capture a consistent
            // view across log rotation, then release the lock before ZIP compression runs.
            val stagedFiles = LogFileLock.mutex.withLock {
                if (!logFolder.isDirectory || logFolder.isSymbolicLink()) {
                    if (extraEntries.isEmpty()) {
                        Timber.w("Log folder does not exist or is a symbolic link: $logFolder")
                        return@withContext null
                    }
                    emptyList()
                } else {
                    val canonicalLogDir = logFolder.canonicalFile
                    val finalized = logFolder.listFilesRecursively()
                        .filter { file ->
                            if (!file.isFile || file.isSymbolicLink() || file.name.endsWith(".tmp")) {
                                return@filter false
                            }
                            val canonicalFile = runCatching { file.canonicalFile }.getOrNull()
                                ?: return@filter false
                            if (!canonicalFile.startsWith(canonicalLogDir)) {
                                Timber.w("Skipping log file outside log directory: %s", file)
                                return@filter false
                            }
                            val relativePath = file.relativeTo(logFolder).invariantSeparatorsPath
                            extraEntries.keys.none { key ->
                                relativePath == key ||
                                    relativePath.startsWith("$key/") ||
                                    key.startsWith("$relativePath/")
                            }
                        }
                    if (finalized.isEmpty()) {
                        emptyList()
                    } else {
                        val dir = createStagingDir(cacheDir).also { stagingDir = it }
                        finalized.map { source ->
                            val relative = source.relativeTo(logFolder).path
                            val dest = dir.resolve(relative)
                            dest.parentFile?.mkdirs()
                            source.copyTo(dest, overwrite = true)
                            dest.setLastModified(source.lastModified())
                            dest
                        }
                    }
                }
            }

            exportZipArchive(cacheDir, "Blocker-log-") { target ->
                ZipArchiver.zipEntries(
                    targetZip = target,
                    baseDir = stagingDir,
                    files = stagedFiles,
                    extraEntries = extraEntries,
                    dispatcher = ioDispatcher,
                )
            }.getOrElse {
                Timber.e(it, "Failed to zip logs in $logFolder")
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Failed to export logs from $logFolder")
            null
        } finally {
            stagingDir?.let(::deleteTreeWithoutFollowingSymlinks)
            pruneStaleStagingDirs(cacheDir, keep = stagingDir)
        }
    }

    private fun createStagingDir(parent: File): File {
        if (!parent.isDirectory) {
            parent.mkdirs()
            if (!parent.isDirectory) {
                throw IOException("Cannot create cache directory $parent")
            }
        }
        repeat(16) {
            val candidate = parent.resolve("$STAGING_DIR_PREFIX${UUID.randomUUID()}")
            if (candidate.mkdir()) return candidate
        }
        throw IOException("Cannot create log staging directory in $parent")
    }

    private fun pruneStaleStagingDirs(parent: File, keep: File?) {
        if (!parent.isDirectory) return
        val cutoff = System.currentTimeMillis() - STALE_STAGING_AGE_MS
        val keepPath = keep?.absoluteFile?.normalize()
        for (entry in parent.listFiles().orEmpty()) {
            if (entry.isDirectory &&
                !entry.isSymbolicLink() &&
                entry.name.startsWith(STAGING_DIR_PREFIX) &&
                entry.absoluteFile.normalize() != keepPath &&
                entry.lastModified() < cutoff
            ) {
                runCatching { deleteTreeWithoutFollowingSymlinks(entry) }
            }
        }
    }

    private fun deleteTreeWithoutFollowingSymlinks(root: File) {
        if (!root.exists() && !root.isSymbolicLink()) return
        if (root.isDirectory && !root.isSymbolicLink()) {
            for (child in root.listFiles().orEmpty()) {
                deleteTreeWithoutFollowingSymlinks(child)
            }
        }
        root.delete()
    }
}
