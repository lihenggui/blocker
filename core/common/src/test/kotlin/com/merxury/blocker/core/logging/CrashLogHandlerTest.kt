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

import com.google.common.truth.Truth.assertThat
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Clock

@RunWith(RobolectricTestRunner::class)
class CrashLogHandlerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val originalHandler = Thread.getDefaultUncaughtExceptionHandler()
    private val logDir: File get() = tempFolder.root.resolve(LOG_DIR)

    @After
    fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(originalHandler)
    }

    @Test
    fun givenUncaughtException_whenHandlerRuns_thenWritesCompleteReportBeforeDelegating() {
        var delegatedThread: Thread? = null
        var delegatedError: Throwable? = null
        var reportContentInsidePreviousHandler: String? = null
        val expectedReport = logDir.resolve("crash-2026-05-08-140509.log")
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            delegatedThread = thread
            delegatedError = throwable
            if (expectedReport.isFile) {
                reportContentInsidePreviousHandler = expectedReport.readText()
            }
        }
        val appProviderCalls = AtomicInteger(0)
        val deviceProviderCalls = AtomicInteger(0)
        val handler = createHandler(
            localTime = "2026-05-08T14:05:09",
            appHeaderProvider = {
                appProviderCalls.incrementAndGet()
                "com.merxury.blocker 3.0.1 (1)"
            },
            deviceHeaderProvider = {
                deviceProviderCalls.incrementAndGet()
                "Test Device"
            },
        )
        handler.install()
        assertThat(appProviderCalls.get()).isEqualTo(1)
        assertThat(deviceProviderCalls.get()).isEqualTo(1)
        val crash = IllegalStateException("fatal boom")

        Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), crash)

        // The complete crash report must already be finalized on disk before delegation.
        val content = checkNotNull(reportContentInsidePreviousHandler)
        assertThat(content).contains("App: com.merxury.blocker 3.0.1 (1)")
        assertThat(content).contains("Device: Test Device")
        assertThat(content).contains("Thread: ${Thread.currentThread().name}")
        assertThat(content).contains("IllegalStateException: fatal boom")
        assertThat(delegatedThread).isSameInstanceAs(Thread.currentThread())
        assertThat(delegatedError).isSameInstanceAs(crash)
        // Metadata was cached during install(), not re-queried during the crash.
        assertThat(appProviderCalls.get()).isEqualTo(1)
        assertThat(deviceProviderCalls.get()).isEqualTo(1)
    }

    @Test
    fun givenConcurrentCrashesInSameSecond_whenWrittenSimultaneously_thenPreservesAllDistinctReports() {
        val threadCount = 8
        val handler = createHandler("2026-05-08T14:05:09")
        val barrier = CyclicBarrier(threadCount)
        val written = CopyOnWriteArrayList<File>()
        val errors = CopyOnWriteArrayList<Throwable>()

        val threads = (0 until threadCount).map { index ->
            thread(name = "crash-worker-$index") {
                try {
                    barrier.await()
                    val file = handler.writeCrashReport(
                        Thread.currentThread(),
                        RuntimeException("concurrent-boom-$index"),
                    )
                    if (file != null) written.add(file)
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }
        }
        threads.forEach { it.join(10_000) }

        assertThat(errors).isEmpty()
        assertThat(written).hasSize(threadCount)
        assertThat(written.map { it.name }.toSet()).hasSize(threadCount)
        val allContents = written.map { it.readText() }
        for (index in 0 until threadCount) {
            assertThat(allContents.any { "concurrent-boom-$index" in it }).isTrue()
        }
        assertThat(logDir.list().orEmpty().filter { it.endsWith(".tmp") }).isEmpty()
    }

    @Test
    fun givenOversizedCrashMessage_whenWritten_thenPreservesHeaderAndTruncatesAtUtf8Boundary() {
        val maxBytes = 512
        val handler = createHandler("2026-05-08T14:05:09", maxReportBytes = maxBytes)
        val hugeMessage = "é🚀".repeat(500)

        val file = checkNotNull(handler.writeCrashReport(Thread.currentThread(), IllegalStateException(hugeMessage)))

        assertThat(file.length()).isAtMost(maxBytes.toLong())
        val content = file.readBytes().decodeToString(throwOnInvalidSequence = true)
        assertThat(content).startsWith("Timestamp: 2026-05-08T14:05:09Z")
        assertThat(content).contains("App: com.merxury.blocker 3.0.1 (1)")
        assertThat(content).contains("IllegalStateException: ")
        assertThat(content).endsWith("\n[crash report truncated]\n")
        assertThat(content).doesNotContain("\uFFFD")
    }

    @Test
    fun givenCrashLoopExceedingFileLimit_whenWritten_thenPrunesOldestReports() {
        val handler = createHandler(
            localTime = "2026-05-08T14:05:09",
            maxCrashFiles = 3,
        )

        val written = (1..5).map { index ->
            checkNotNull(handler.writeCrashReport(Thread.currentThread(), RuntimeException("crash-$index")))
        }

        val remaining = logDir.listFiles().orEmpty().filter { it.name.endsWith(".log") }.map { it.name }
        assertThat(remaining).containsExactly(
            written[2].name,
            written[3].name,
            written[4].name,
        )
    }

    @Test
    fun givenClockRollback_whenWritingNewCrashAtLimit_thenRespectsFileCountLimitAndKeepsNewReport() {
        var currentTime = "2026-05-08T14:05:10"
        val handler = CrashLogHandler(
            filesDir = tempFolder.root,
            appHeaderProvider = { "com.merxury.blocker 3.0.1 (1)" },
            deviceHeaderProvider = { "Test Device" },
            clock = object : Clock {
                override fun now() = LocalDateTime.parse(currentTime).toInstant(TimeZone.UTC)
            },
            timeZone = TimeZone.UTC,
            maxCrashFiles = 2,
        )
        val first = checkNotNull(handler.writeCrashReport(Thread.currentThread(), RuntimeException("t10")))
        currentTime = "2026-05-08T14:05:11"
        val second = checkNotNull(handler.writeCrashReport(Thread.currentThread(), RuntimeException("t11")))
        // Roll the clock backwards before the two existing reports.
        currentTime = "2026-05-08T14:05:01"
        val rolledBack = checkNotNull(handler.writeCrashReport(Thread.currentThread(), RuntimeException("t01")))

        val remaining = logDir.listFiles().orEmpty().filter { it.name.endsWith(".log") }.map { it.name }
        assertThat(remaining).hasSize(2)
        assertThat(remaining).containsExactly(second.name, rolledBack.name)
        assertThat(first.exists()).isFalse()
    }

    @Test
    fun givenUnwritableLogDirectory_whenUncaughtExceptionOccurs_thenStillDelegatesToPreviousHandler() {
        logDir.writeText("blocking file")
        var delegated = false
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> delegated = true }
        val handler = createHandler("2026-05-08T14:05:09")
        handler.install()

        Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), RuntimeException("boom"))

        assertThat(delegated).isTrue()
    }

    private fun createHandler(
        localTime: String,
        appHeaderProvider: () -> String = { "com.merxury.blocker 3.0.1 (1)" },
        deviceHeaderProvider: () -> String = { "Test Device" },
        maxReportBytes: Int = MAX_CRASH_REPORT_BYTES,
        maxCrashFiles: Int = MAX_CRASH_REPORT_FILES,
        maxTotalBytes: Long = MAX_CRASH_TOTAL_BYTES,
    ) = CrashLogHandler(
        filesDir = tempFolder.root,
        appHeaderProvider = appHeaderProvider,
        deviceHeaderProvider = deviceHeaderProvider,
        clock = object : Clock {
            override fun now() = LocalDateTime.parse(localTime).toInstant(TimeZone.UTC)
        },
        timeZone = TimeZone.UTC,
        maxReportBytes = maxReportBytes,
        maxCrashFiles = maxCrashFiles,
        maxTotalBytes = maxTotalBytes,
    )
}
