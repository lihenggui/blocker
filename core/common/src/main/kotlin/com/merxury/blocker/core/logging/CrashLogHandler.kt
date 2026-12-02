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

package com.merxury.blocker.core.logging

import android.annotation.SuppressLint
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import com.merxury.blocker.core.di.FilesDir
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PrintWriter
import java.io.Writer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock

private const val CRASH_LOG_PREFIX = "crash-"
private const val CRASH_LOG_TAG = "CrashLogHandler"
internal const val MAX_CRASH_REPORT_BYTES = 512 * 1024
internal const val MAX_CRASH_REPORT_FILES = 20
internal const val MAX_CRASH_TOTAL_BYTES = 8L * 1024 * 1024
internal val CRASH_FILE_PATTERN = Regex("""crash-(\d{4}-\d{2}-\d{2})-(\d{6})(?:-(\d+))?\.log""")
private val CRASH_TRUNCATION_MARKER = "\n[crash report truncated]\n".encodeToByteArray()

/**
 * Installs a [Thread.UncaughtExceptionHandler] that writes fatal crash reports synchronously to
 * [LOG_DIR] before delegating to the previous handler.
 *
 * Writing synchronously avoids losing the stack trace when the process terminates before
 * [ReleaseTree]'s asynchronous channel can flush to disk. Reports are written via a temporary file
 * and atomically renamed under a JVM monitor (independent of [LogFileLock.mutex]) so concurrent
 * crashes cannot overwrite each other and log exports never observe half-written crash reports.
 */
@Singleton
class CrashLogHandler internal constructor(
    filesDir: File,
    private val appHeaderProvider: () -> String,
    private val deviceHeaderProvider: () -> String,
    private val clock: Clock,
    private val timeZone: TimeZone,
    private val maxReportBytes: Int = MAX_CRASH_REPORT_BYTES,
    private val maxCrashFiles: Int = MAX_CRASH_REPORT_FILES,
    private val maxTotalBytes: Long = MAX_CRASH_TOTAL_BYTES,
) {
    @Inject
    constructor(
        app: Application,
        @FilesDir filesDir: File,
    ) : this(
        filesDir = filesDir,
        appHeaderProvider = { formatAppHeader(app) },
        deviceHeaderProvider = ::formatDeviceHeader,
        clock = Clock.System,
        timeZone = TimeZone.currentSystemDefault(),
    )

    private val logDir = filesDir.resolve(LOG_DIR)
    private val installed = AtomicBoolean()

    @Volatile
    private var cachedAppHeader: String? = null

    @Volatile
    private var cachedDeviceHeader: String? = null

    fun install() {
        if (!installed.compareAndSet(false, true)) return
        // Cache app and device metadata during normal startup so we avoid PackageManager IPC
        // while the process is crashing.
        cachedAppHeader = runCatching { appHeaderProvider() }.getOrDefault("unknown")
        cachedDeviceHeader = runCatching { deviceHeaderProvider() }.getOrDefault("unknown")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeCrashReport(thread, throwable)
            } finally {
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    @SuppressLint("LogNotTimber")
    internal fun writeCrashReport(thread: Thread, throwable: Throwable): File? {
        var tempFile: File? = null
        return try {
            if (!logDir.isDirectory) {
                logDir.mkdirs()
                if (!logDir.isDirectory) {
                    throw IOException("Cannot create crash log directory $logDir")
                }
            }
            val now = clock.now()
            val local = now.toLocalDateTime(timeZone)
            val appHeader = cachedAppHeader ?: runCatching { appHeaderProvider() }.getOrDefault("unknown")
            val deviceHeader = cachedDeviceHeader ?: runCatching { deviceHeaderProvider() }.getOrDefault("unknown")

            tempFile = File.createTempFile(CRASH_LOG_PREFIX, ".tmp", logDir)
            BufferedOutputStream(FileOutputStream(tempFile)).use { output ->
                BoundedUtf8Writer(output, maxReportBytes, CRASH_TRUNCATION_MARKER).use { bounded ->
                    PrintWriter(bounded).use { writer ->
                        writer.println("Timestamp: $now")
                        writer.println("App: $appHeader")
                        writer.println("Device: $deviceHeader")
                        @Suppress("DEPRECATION")
                        writer.println("Thread: ${thread.name} (id=${thread.id})")
                        writer.println()
                        throwable.printStackTrace(writer)
                        writer.flush()
                    }
                }
            }

            synchronized(crashFileLock) {
                val target = nextCrashFile(local)
                if (!tempFile.renameTo(target)) {
                    throw IOException("Cannot finalize crash report $target")
                }
                tempFile = null
                pruneCrashReports(
                    logDir = logDir,
                    keep = target,
                    maxFiles = maxCrashFiles,
                    maxTotalBytes = maxTotalBytes,
                )
                target
            }
        } catch (secondary: Throwable) {
            Log.e(CRASH_LOG_TAG, "Failed to persist crash report", secondary)
            null
        } finally {
            tempFile?.let { file ->
                runCatching {
                    if (file.exists() && !file.delete()) {
                        Log.w(CRASH_LOG_TAG, "Cannot delete temporary crash report $file")
                    }
                }
            }
        }
    }

    private fun nextCrashFile(local: LocalDateTime): File {
        val dateText = local.date.toString()
        val timeText = String.format(Locale.US, "%02d%02d%02d", local.hour, local.minute, local.second)
        val stamp = "$dateText-$timeText"
        val maxExistingSuffix = logDir.listFiles().orEmpty()
            .mapNotNull { file ->
                val match = CRASH_FILE_PATTERN.matchEntire(file.name) ?: return@mapNotNull null
                if (match.groupValues[1] == dateText && match.groupValues[2] == timeText) {
                    match.groupValues[3].toIntOrNull() ?: 0
                } else {
                    null
                }
            }
            .maxOrNull()
        val nextSuffix = if (maxExistingSuffix == null) 0 else maxExistingSuffix + 1
        var candidate = crashFileFor(stamp, nextSuffix)
        var suffix = nextSuffix
        while (candidate.exists()) {
            suffix++
            candidate = crashFileFor(stamp, suffix)
        }
        return candidate
    }

    private fun crashFileFor(stamp: String, suffix: Int): File = if (suffix == 0) {
        logDir.resolve("$CRASH_LOG_PREFIX$stamp.log")
    } else {
        logDir.resolve("$CRASH_LOG_PREFIX$stamp-$suffix.log")
    }

    internal companion object {
        private val crashFileLock = Any()

        @SuppressLint("LogNotTimber")
        internal fun pruneCrashReports(
            logDir: File,
            keep: File? = null,
            maxFiles: Int = MAX_CRASH_REPORT_FILES,
            maxTotalBytes: Long = MAX_CRASH_TOTAL_BYTES,
        ) {
            if (!logDir.isDirectory) return
            val crashFiles = logDir.listFiles().orEmpty()
                .mapNotNull { file ->
                    if (!file.isFile) return@mapNotNull null
                    val match = CRASH_FILE_PATTERN.matchEntire(file.name) ?: return@mapNotNull null
                    val date = match.groupValues[1]
                    val time = match.groupValues[2]
                    val suffix = match.groupValues[3].toIntOrNull() ?: 0
                    CrashFileEntry(file, date, time, suffix)
                }
                .sortedWith(
                    compareByDescending<CrashFileEntry> { it.date }
                        .thenByDescending { it.time }
                        .thenByDescending { it.suffix },
                )

            val keepPath = keep?.absoluteFile?.normalize()
            val keptEntry = keepPath?.let { path ->
                crashFiles.firstOrNull { it.file.absoluteFile.normalize() == path }
            }
            // Reserve budget for the newly written report first so clock rollbacks cannot exceed
            // the file-count or total-byte limits.
            var keptFiles = if (keptEntry != null) 1 else 0
            var keptBytes = keptEntry?.file?.length() ?: 0L
            for (entry in crashFiles) {
                if (keptEntry != null && entry.file.absoluteFile.normalize() == keepPath) {
                    continue
                }
                val size = entry.file.length()
                if (keptFiles < maxFiles && keptBytes + size <= maxTotalBytes) {
                    keptFiles++
                    keptBytes += size
                } else if (!entry.file.delete() && entry.file.exists()) {
                    Log.w(CRASH_LOG_TAG, "Cannot prune old crash report ${entry.file}")
                }
            }
        }

        fun formatAppHeader(app: Application): String {
            val packageName = app.packageName
            return try {
                val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    app.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    app.packageManager.getPackageInfo(packageName, 0)
                }
                val versionName = info.versionName.orEmpty()
                val versionCode = PackageInfoCompat.getLongVersionCode(info)
                "$packageName $versionName ($versionCode)"
            } catch (_: Throwable) {
                packageName
            }
        }

        fun formatDeviceHeader(): String {
            val abis = Build.SUPPORTED_ABIS.joinToString(",")
            return "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT}, ABIs: $abis)"
        }
    }

    private data class CrashFileEntry(
        val file: File,
        val date: String,
        val time: String,
        val suffix: Int,
    )
}

/**
 * Streaming UTF-8 [Writer] that caps output to [maxBytes], preserving the start of the stream and
 * truncating cleanly on a Unicode scalar boundary with [marker].
 */
private class BoundedUtf8Writer(
    private val output: OutputStream,
    maxBytes: Int,
    private val marker: ByteArray,
) : Writer() {
    private val contentLimit = (maxBytes - marker.size).coerceAtLeast(0)
    private var writtenBytes = 0
    private var truncated = false
    private var pendingHighSurrogate: Char? = null

    override fun write(c: Int) {
        if (truncated) return
        writeChar(c.toChar())
    }

    override fun write(str: String, off: Int, len: Int) {
        if (truncated || len <= 0) return
        val end = off + len
        for (i in off until end) {
            if (truncated) return
            writeChar(str[i])
        }
    }

    override fun write(cbuf: CharArray, off: Int, len: Int) {
        if (truncated || len <= 0) return
        val end = off + len
        for (i in off until end) {
            if (truncated) return
            writeChar(cbuf[i])
        }
    }

    private fun writeChar(ch: Char) {
        val high = pendingHighSurrogate
        if (high != null) {
            pendingHighSurrogate = null
            if (Character.isLowSurrogate(ch)) {
                writeCodePoint(Character.toCodePoint(high, ch))
                return
            } else if (!writeCodePoint(REPLACEMENT_CHAR)) {
                return
            }
        }
        when {
            Character.isHighSurrogate(ch) -> pendingHighSurrogate = ch
            Character.isLowSurrogate(ch) -> writeCodePoint(REPLACEMENT_CHAR)
            else -> writeCodePoint(ch.code)
        }
    }

    private fun writeCodePoint(codePoint: Int): Boolean {
        val utf8Len = when {
            codePoint <= 0x7F -> 1
            codePoint <= 0x7FF -> 2
            codePoint <= 0xFFFF -> 3
            else -> 4
        }
        if (writtenBytes + utf8Len > contentLimit) {
            if (!truncated) {
                truncated = true
                output.write(marker)
            }
            return false
        }
        when (utf8Len) {
            1 -> output.write(codePoint)

            2 -> {
                output.write(0xC0 or (codePoint shr 6))
                output.write(0x80 or (codePoint and 0x3F))
            }

            3 -> {
                output.write(0xE0 or (codePoint shr 12))
                output.write(0x80 or ((codePoint shr 6) and 0x3F))
                output.write(0x80 or (codePoint and 0x3F))
            }

            else -> {
                output.write(0xF0 or (codePoint shr 18))
                output.write(0x80 or ((codePoint shr 12) and 0x3F))
                output.write(0x80 or ((codePoint shr 6) and 0x3F))
                output.write(0x80 or (codePoint and 0x3F))
            }
        }
        writtenBytes += utf8Len
        return true
    }

    override fun flush() {
        output.flush()
    }

    override fun close() {
        if (pendingHighSurrogate != null && !truncated) {
            pendingHighSurrogate = null
            writeCodePoint(REPLACEMENT_CHAR)
        }
        output.flush()
    }

    private companion object {
        const val REPLACEMENT_CHAR = 0xFFFD
    }
}
