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

import android.app.ApplicationExitInfo
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

class ProcessExitReasonProviderTest {
    @Test
    fun givenMoreThanTenNormalExitsBeforeCrash_whenCollected_thenStillIncludesOlderCrash() {
        val normalExits = (1..15).map { index ->
            record(
                timestampMillis = 2_000_000L - index * 1000L,
                pid = 1000 + index,
                reason = ApplicationExitInfo.REASON_USER_REQUESTED,
            )
        }
        val olderCrash = record(
            timestampMillis = 1_000_000L,
            pid = 42,
            reason = ApplicationExitInfo.REASON_CRASH,
            description = "NullPointerException",
        )

        val diagnostics = checkNotNull(
            AndroidProcessExitReasonProvider.collectExitDiagnostics(normalExits + olderCrash),
        )

        assertThat(diagnostics.summary).contains("Reason: CRASH")
        assertThat(diagnostics.summary).contains("pid=42")
        assertThat(diagnostics.summary).contains("Description: NullPointerException")
        assertThat(diagnostics.binaryTraces).isEmpty()
    }

    @Test
    fun givenNativeCrashWithBinaryTombstone_whenCollected_thenExportsExactProtobufBytes() {
        val binaryTombstone = byteArrayOf(0x0A, 0x04, 0x80.toByte(), 0xFF.toByte(), 0x00, 0xFE.toByte())
        val nativeCrash = record(
            timestampMillis = 1_700_000_000_000L,
            pid = 777,
            reason = ApplicationExitInfo.REASON_CRASH_NATIVE,
            openTraceStream = { ByteArrayInputStream(binaryTombstone) },
        )

        val diagnostics = checkNotNull(
            AndroidProcessExitReasonProvider.collectExitDiagnostics(listOf(nativeCrash)),
        )

        assertThat(diagnostics.summary).contains("Reason: CRASH_NATIVE")
        assertThat(diagnostics.summary).contains("tombstone-777-1700000000000.pb")
        assertThat(diagnostics.binaryTraces.keys).containsExactly("tombstone-777-1700000000000.pb")
        assertThat(diagnostics.binaryTraces["tombstone-777-1700000000000.pb"]).isEqualTo(binaryTombstone)
    }

    @Test
    fun givenOversizedNativeTombstone_whenCollected_thenOmitsIncompleteBinaryTrace() {
        val oversized = ByteArray(100) { it.toByte() }
        val nativeCrash = record(
            timestampMillis = 1_700_000_000_000L,
            pid = 888,
            reason = ApplicationExitInfo.REASON_CRASH_NATIVE,
            openTraceStream = { ByteArrayInputStream(oversized) },
        )

        val diagnostics = checkNotNull(
            AndroidProcessExitReasonProvider.collectExitDiagnostics(
                records = listOf(nativeCrash),
                maxBinaryTraceBytes = 64,
            ),
        )

        assertThat(diagnostics.binaryTraces).isEmpty()
        assertThat(diagnostics.summary).contains("omitted (native tombstone exceeded 64 bytes)")
    }

    @Test
    fun givenNativeCrashWithRetainedAnrTextTrace_whenCollected_thenExportsAsTextNotProtobuf() {
        val retainedAnrText = "----- pid 555 at 2026-05-08 12:00:00 -----\nCmd line: com.merxury.blocker\n\"main\" prio=5\n"
        val nativeCrash = record(
            timestampMillis = 1_700_000_000_000L,
            pid = 555,
            reason = ApplicationExitInfo.REASON_CRASH_NATIVE,
            openTraceStream = { ByteArrayInputStream(retainedAnrText.encodeToByteArray()) },
        )

        val diagnostics = checkNotNull(
            AndroidProcessExitReasonProvider.collectExitDiagnostics(listOf(nativeCrash)),
        )

        assertThat(diagnostics.binaryTraces).isEmpty()
        assertThat(diagnostics.summary).contains("Trace:\n----- pid 555")
    }

    @Test
    fun givenOversizedAnrTextTrace_whenCollected_thenTruncatesOnValidUtf8Boundary() {
        // Place a 4-byte emoji so the byte limit cuts right through the middle of it.
        val prefix = "A".repeat(14)
        val text = "$prefix🚀trailing"
        val anr = record(
            timestampMillis = 1_700_000_000_000L,
            pid = 999,
            reason = ApplicationExitInfo.REASON_ANR,
            openTraceStream = { ByteArrayInputStream(text.encodeToByteArray()) },
        )

        val diagnostics = checkNotNull(
            AndroidProcessExitReasonProvider.collectExitDiagnostics(
                records = listOf(anr),
                maxTextTraceBytes = 16,
            ),
        )

        val decoded = diagnostics.summary.encodeToByteArray().decodeToString(throwOnInvalidSequence = true)
        assertThat(decoded).contains("Trace:\n$prefix\n[trace truncated]")
        assertThat(decoded).doesNotContain("\uFFFD")
    }

    @Test
    fun givenAbsentAndUnreadableTraces_whenCollected_thenStillReturnsMetadataSummary() {
        val absent = record(
            timestampMillis = 1_700_000_001_000L,
            pid = 101,
            reason = ApplicationExitInfo.REASON_ANR,
            description = "absent trace",
            openTraceStream = { null },
        )
        val unreadable = record(
            timestampMillis = 1_700_000_002_000L,
            pid = 102,
            reason = ApplicationExitInfo.REASON_ANR,
            description = "unreadable trace",
            openTraceStream = {
                object : InputStream() {
                    override fun read(): Int = throw IOException("permission denied")
                }
            },
        )
        val openFails = record(
            timestampMillis = 1_700_000_003_000L,
            pid = 103,
            reason = ApplicationExitInfo.REASON_CRASH_NATIVE,
            description = "open failed",
            openTraceStream = { throw IOException("stream unavailable") },
        )

        val diagnostics = checkNotNull(
            AndroidProcessExitReasonProvider.collectExitDiagnostics(listOf(absent, unreadable, openFails)),
        )

        assertThat(diagnostics.summary).contains("Description: absent trace")
        assertThat(diagnostics.summary).contains("Description: unreadable trace")
        assertThat(diagnostics.summary).contains("Description: open failed")
        assertThat(diagnostics.binaryTraces).isEmpty()
    }

    @Test
    fun givenMoreThanTenAbnormalExits_whenCollected_thenDoesNotOpenTracesBeyondLimit() {
        var openedCount = 0
        val exits = (1..12).map { index ->
            record(
                timestampMillis = 1_700_000_000_000L + index,
                pid = index,
                reason = ApplicationExitInfo.REASON_ANR,
                openTraceStream = {
                    openedCount++
                    ByteArrayInputStream("trace-$index".encodeToByteArray())
                },
            )
        }

        val diagnostics = checkNotNull(AndroidProcessExitReasonProvider.collectExitDiagnostics(exits))

        assertThat(openedCount).isEqualTo(MAX_EXIT_REASONS)
        assertThat(diagnostics.summary).contains("trace-10")
        assertThat(diagnostics.summary).doesNotContain("trace-11")
    }

    private fun record(
        timestampMillis: Long,
        pid: Int,
        reason: Int,
        description: String? = null,
        openTraceStream: () -> InputStream? = { null },
    ) = ProcessExitRecord(
        timestampMillis = timestampMillis,
        processName = "com.merxury.blocker",
        pid = pid,
        reason = reason,
        status = 0,
        importance = 100,
        description = description,
        openTraceStream = openTraceStream,
    )
}
