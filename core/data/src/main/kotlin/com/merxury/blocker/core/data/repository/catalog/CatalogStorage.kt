// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.data.repository.catalog

import com.merxury.blocker.core.di.FilesDir
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.inject.Inject

/** Manages versioned on-disk catalog payload directories (`files/catalog/icon-<sequence>/`). */
internal class CatalogStorage @Inject constructor(@FilesDir filesDir: File) {
    private val root = filesDir.resolve("catalog")

    fun directory(sequence: Long): File = root.resolve("icon-$sequence")

    fun manifestFile(sequence: Long): File = directory(sequence).resolve(CATALOG_MANIFEST)

    fun sdksFile(sequence: Long): File = directory(sequence).resolve(CATALOG_SDKS)

    fun prepare(directory: File) {
        // A process can stop before committing and leave this sequence's files on disk.
        if (!directory.deleteRecursively() || !directory.mkdirs()) {
            throw IOException("Cannot prepare catalog directory ${directory.name}")
        }
    }

    /**
     * Atomically writes [target] via a sibling temporary file in the same directory so crashes or
     * concurrent readers never observe a missing or partially written file.
     */
    suspend fun writeFileAtomically(target: File, write: suspend (File) -> Unit) {
        val parent = checkNotNull(target.parentFile)
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IOException("Cannot create parent directory for ${target.name}")
        }
        val tmp = parent.resolve(".${target.name}.${UUID.randomUUID()}.tmp")
        try {
            write(tmp)
            if (!tmp.renameTo(target)) {
                throw IOException("Cannot replace catalog file ${target.name}")
            }
        } finally {
            if (tmp.exists() && !tmp.delete()) {
                Timber.w("Cannot delete temporary catalog file %s", tmp.name)
            }
        }
    }

    fun resolve(sequence: Long, path: String): File? {
        if (!isIconPath(path)) return null
        return directory(sequence).resolve(path).takeIf { it.isFile }
    }

    fun deleteOlderThan(sequence: Long) {
        val directories = root.listFiles()
        if (directories == null && root.exists()) Timber.w("Cannot list catalog directories")
        directories.orEmpty().forEach { file ->
            if (file.name.startsWith("icon-")) {
                val suffix = file.name.removePrefix("icon-")
                val dirSeq = suffix.toLongOrNull()
                if (dirSeq != null && dirSeq < sequence) {
                    delete(file)
                } else if (dirSeq == sequence) {
                    cleanupTempFiles(file)
                }
            }
        }
    }

    fun delete(directory: File) {
        if (directory.exists() && !directory.deleteRecursively()) {
            Timber.w("Cannot delete catalog directory %s", directory.name)
        }
    }

    private fun cleanupTempFiles(directory: File) {
        directory.walkBottomUp().forEach { file ->
            if (file.isFile && file.name.startsWith(".") && file.name.endsWith(".tmp") && !file.delete()) {
                Timber.w("Cannot delete orphaned temp catalog file %s", file.name)
            }
        }
    }
}
