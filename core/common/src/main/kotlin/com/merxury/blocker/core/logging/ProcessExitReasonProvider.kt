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
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.os.Build
import timber.log.Timber
import java.io.InputStream
import javax.inject.Inject
import kotlin.time.Instant

internal const val MAX_EXIT_REASONS = 10
internal const val MAX_TEXT_TRACE_BYTES = 64 * 1024
internal const val MAX_BINARY_TRACE_BYTES = 512 * 1024
private const val TEXT_SNIFF_BYTES = 4096

/**
 * Diagnostic summary and any binary native crash tombstones collected from Android's
 * [ApplicationExitInfo] history.
 */
class ProcessExitDiagnostics(
    val summary: String,
    val binaryTraces: Map<String, ByteArray> = emptyMap(),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ProcessExitDiagnostics) return false
        if (summary != other.summary) return false
        if (binaryTraces.keys != other.binaryTraces.keys) return false
        return binaryTraces.all { (key, value) -> value.contentEquals(other.binaryTraces[key]) }
    }

    override fun hashCode(): Int {
        var result = summary.hashCode()
        for ((key, value) in binaryTraces.entries.sortedBy { it.key }) {
            result = 31 * result + key.hashCode()
            result = 31 * result + value.contentHashCode()
        }
        return result
    }
}

/** Reads recent abnormal process exits (crashes, native crashes, ANRs) for diagnostic log exports. */
fun interface ProcessExitReasonProvider {
    fun readExitDiagnostics(): ProcessExitDiagnostics?
}

internal data class ProcessExitRecord(
    val timestampMillis: Long,
    val processName: String,
    val pid: Int,
    val reason: Int,
    val status: Int,
    val importance: Int,
    val description: String?,
    val openTraceStream: () -> InputStream?,
)

class AndroidProcessExitReasonProvider @Inject constructor(
    private val app: Application,
) : ProcessExitReasonProvider {
    override fun readExitDiagnostics(): ProcessExitDiagnostics? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val activityManager = app.getSystemService(ActivityManager::class.java) ?: return null
        val exits = try {
            // Pass maxNum = 0 to retrieve all retained history before filtering abnormal exits,
            // so recent ordinary exits cannot hide older crashes or ANRs.
            activityManager.getHistoricalProcessExitReasons(app.packageName, 0, 0)
        } catch (e: Exception) {
            Timber.w(e, "Failed to read historical process exit reasons")
            return null
        }
        val records = exits.map { info ->
            ProcessExitRecord(
                timestampMillis = info.timestamp,
                processName = info.processName,
                pid = info.pid,
                reason = info.reason,
                status = info.status,
                importance = info.importance,
                description = info.description,
                openTraceStream = { info.traceInputStream },
            )
        }
        return collectExitDiagnostics(records)
    }

    internal companion object {
        @SuppressLint("InlinedApi")
        const val REASON_CRASH = ApplicationExitInfo.REASON_CRASH

        @SuppressLint("InlinedApi")
        const val REASON_CRASH_NATIVE = ApplicationExitInfo.REASON_CRASH_NATIVE

        @SuppressLint("InlinedApi")
        const val REASON_ANR = ApplicationExitInfo.REASON_ANR

        @SuppressLint("InlinedApi")
        const val REASON_LOW_MEMORY = ApplicationExitInfo.REASON_LOW_MEMORY

        @SuppressLint("InlinedApi")
        const val REASON_EXCESSIVE_RESOURCE_USAGE = ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE

        @SuppressLint("InlinedApi")
        const val REASON_SIGNALED = ApplicationExitInfo.REASON_SIGNALED

        private val ABNORMAL_EXIT_REASONS = setOf(
            REASON_CRASH,
            REASON_CRASH_NATIVE,
            REASON_ANR,
            REASON_LOW_MEMORY,
            REASON_EXCESSIVE_RESOURCE_USAGE,
            REASON_SIGNALED,
        )

        internal fun collectExitDiagnostics(
            records: List<ProcessExitRecord>,
            maxExits: Int = MAX_EXIT_REASONS,
            maxTextTraceBytes: Int = MAX_TEXT_TRACE_BYTES,
            maxBinaryTraceBytes: Int = MAX_BINARY_TRACE_BYTES,
        ): ProcessExitDiagnostics? {
            val abnormal = records
                .asSequence()
                .filter { it.reason in ABNORMAL_EXIT_REASONS }
                .take(maxExits)
                .toList()
            if (abnormal.isEmpty()) return null

            val binaryTraces = linkedMapOf<String, ByteArray>()
            val summary = buildString {
                abnormal.forEachIndexed { index, info ->
                    if (index > 0) appendLine("---")
                    appendLine("Timestamp: ${Instant.fromEpochMilliseconds(info.timestampMillis)}")
                    appendLine("Process: ${info.processName} (pid=${info.pid})")
                    appendLine(
                        "Reason: ${reasonName(info.reason)} " +
                            "(code=${info.reason}, status=${info.status}, importance=${info.importance})",
                    )
                    info.description?.takeIf { it.isNotBlank() }?.let { appendLine("Description: $it") }
                    when (val trace = readTrace(info, maxTextTraceBytes, maxBinaryTraceBytes)) {
                        is TraceResult.Text -> {
                            appendLine("Trace:")
                            appendLine(trace.content)
                        }

                        is TraceResult.Binary -> {
                            val entryName = uniqueEntryName(
                                base = "tombstone-${info.pid}-${info.timestampMillis}",
                                extension = ".pb",
                                existing = binaryTraces.keys,
                            )
                            binaryTraces[entryName] = trace.bytes
                            appendLine("Trace: attached as $entryName (${trace.bytes.size} bytes)")
                        }

                        TraceResult.OversizedBinary -> {
                            appendLine(
                                "Trace: omitted (native tombstone exceeded $maxBinaryTraceBytes bytes)",
                            )
                        }

                        TraceResult.Absent -> Unit
                    }
                }
            }
            return ProcessExitDiagnostics(summary = summary, binaryTraces = binaryTraces)
        }

        private fun uniqueEntryName(
            base: String,
            extension: String,
            existing: Set<String>,
        ): String {
            var candidate = "$base$extension"
            var suffix = 0
            while (candidate in existing) {
                suffix++
                candidate = "$base-$suffix$extension"
            }
            return candidate
        }

        private fun readTrace(
            info: ProcessExitRecord,
            maxTextBytes: Int,
            maxBinaryBytes: Int,
        ): TraceResult {
            val stream = openTraceStreamSafely(info) ?: return TraceResult.Absent
            return try {
                stream.use { input ->
                    val maxRead = if (info.reason == REASON_CRASH_NATIVE) {
                        maxOf(maxTextBytes, maxBinaryBytes)
                    } else {
                        maxTextBytes
                    }
                    val readResult = readBoundedBytes(input, maxRead)
                    if (readResult.total == 0) return@use TraceResult.Absent

                    // Android 12+ returns binary protobuf tombstones for native crashes, but a
                    // process that previously experienced an ANR before dying natively may retain
                    // a plain-text ANR trace instead. Inspect the payload before choosing .pb.
                    val treatAsBinary = info.reason == REASON_CRASH_NATIVE &&
                        !looksLikeTextTrace(readResult.bytes, minOf(readResult.total, maxRead))
                    if (treatAsBinary) {
                        if (readResult.total > maxBinaryBytes) {
                            TraceResult.OversizedBinary
                        } else {
                            TraceResult.Binary(readResult.bytes.copyOf(readResult.total))
                        }
                    } else {
                        val truncated = readResult.total > maxTextBytes
                        val validEnd = if (truncated) {
                            utf8SafePrefixLength(readResult.bytes, maxTextBytes)
                        } else {
                            readResult.total
                        }
                        val text = readResult.bytes.decodeToString(startIndex = 0, endIndex = validEnd)
                        TraceResult.Text(if (truncated) "$text\n[trace truncated]" else text)
                    }
                }
            } catch (e: Exception) {
                Timber.w(e, "Failed to read exit trace stream")
                TraceResult.Absent
            }
        }

        internal fun looksLikeTextTrace(bytes: ByteArray, length: Int): Boolean {
            if (length <= 0) return false
            val sampleLen = minOf(length, TEXT_SNIFF_BYTES)
            for (i in 0 until sampleLen) {
                val b = bytes[i].toInt() and 0xFF
                if (b == 0x00) return false
                if (b < 0x20 && b != '\t'.code && b != '\n'.code && b != '\r'.code) {
                    return false
                }
            }
            val safeLen = if (sampleLen < length) utf8SafePrefixLength(bytes, sampleLen) else sampleLen
            if (safeLen == 0) return false
            return try {
                bytes.decodeToString(startIndex = 0, endIndex = safeLen, throwOnInvalidSequence = true)
                true
            } catch (_: CharacterCodingException) {
                false
            }
        }

        private fun openTraceStreamSafely(info: ProcessExitRecord): InputStream? = try {
            info.openTraceStream()
        } catch (e: Exception) {
            Timber.w(e, "Failed to open exit trace stream")
            null
        }

        private fun readBoundedBytes(input: InputStream, maxBytes: Int): BoundedRead {
            val buffer = ByteArray(maxBytes + 1)
            var total = 0
            while (total < buffer.size) {
                val read = input.read(buffer, total, buffer.size - total)
                if (read == -1) break
                total += read
            }
            return BoundedRead(bytes = buffer, total = total)
        }

        internal fun utf8SafePrefixLength(bytes: ByteArray, limit: Int): Int {
            if (limit <= 0) return 0
            var leadIndex = limit - 1
            // Walk back across UTF-8 continuation bytes (10xxxxxx) to the character's leading byte.
            var continuationCount = 0
            while (leadIndex > 0 && (bytes[leadIndex].toInt() and 0xC0) == 0x80 && continuationCount < 3) {
                leadIndex--
                continuationCount++
            }
            val lead = bytes[leadIndex].toInt() and 0xFF
            val expectedLen = when {
                (lead and 0x80) == 0 -> 1
                (lead and 0xE0) == 0xC0 -> 2
                (lead and 0xF0) == 0xE0 -> 3
                (lead and 0xF8) == 0xF0 -> 4
                else -> return leadIndex
            }
            return if (leadIndex + expectedLen > limit) leadIndex else limit
        }

        private fun reasonName(reason: Int): String = when (reason) {
            REASON_CRASH -> "CRASH"
            REASON_CRASH_NATIVE -> "CRASH_NATIVE"
            REASON_ANR -> "ANR"
            REASON_LOW_MEMORY -> "LOW_MEMORY"
            REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
            REASON_SIGNALED -> "SIGNALED"
            else -> "OTHER"
        }
    }

    private data class BoundedRead(
        val bytes: ByteArray,
        val total: Int,
    )

    private sealed interface TraceResult {
        data object Absent : TraceResult
        data object OversizedBinary : TraceResult
        data class Text(val content: String) : TraceResult
        data class Binary(val bytes: ByteArray) : TraceResult
    }
}
