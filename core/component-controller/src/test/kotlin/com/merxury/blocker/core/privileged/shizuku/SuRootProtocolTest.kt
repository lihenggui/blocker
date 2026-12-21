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

package com.merxury.blocker.core.privileged.shizuku

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.privileged.CallResult
import com.merxury.blocker.core.privileged.EchoInPrivilegedProcess
import com.merxury.blocker.core.privileged.FakeSystemServices
import com.merxury.blocker.core.privileged.MeasureInPrivilegedProcess
import com.merxury.blocker.core.privileged.calls.ForceStop
import com.merxury.blocker.core.privileged.decodeOutcome
import com.merxury.blocker.core.privileged.marshallCall
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SuRootProtocolTest {

    @Test
    fun givenPreambleNoiseBeforeMagic_whenReadHandshake_thenReturnsUid() {
        val stream = ByteArrayOutputStream()
        // Include partial magic prefix 'B' and 'BLK' inside preamble noise.
        stream.write("WARNING: BLK something B".toByteArray(Charsets.US_ASCII))
        writeSuRootHandshake(stream, 0)

        val uid = readSuRootHandshake(ByteArrayInputStream(stream.toByteArray()))

        assertThat(uid).isEqualTo(0)
    }

    @Test
    fun givenEofBeforeHandshake_whenReadHandshake_thenThrowsIoException() {
        assertThrows(IOException::class.java) {
            readSuRootHandshake(ByteArrayInputStream("not allowed\n".toByteArray()))
        }
    }

    @Test
    fun givenMultipleAndLargeCalls_whenServeSuRootLoop_thenReturnsDecodedOutcomesAndExitsOnEof() {
        val system = FakeSystemServices()
        val toServer = PipedOutputStream()
        val serverIn = PipedInputStream(toServer, 64 * 1024)
        val serverOut = PipedOutputStream()
        val fromServer = PipedInputStream(serverOut, 64 * 1024)

        val serverThread = thread {
            serveSuRootLoop(serverIn, serverOut, system)
            serverOut.close()
        }

        val clientOut = DataOutputStream(toServer)
        val clientIn = DataInputStream(fromServer)

        val forceStop = ForceStop("com.example", UserId(0))
        writeSuRootFrame(clientOut, marshallCall(forceStop))
        assertThat(decodeOutcome(forceStop, readSuRootFrame(clientIn))).isEqualTo(CallResult.Success(Unit))

        val echo = EchoInPrivilegedProcess("hello")
        writeSuRootFrame(clientOut, marshallCall(echo))
        assertThat(decodeOutcome(echo, readSuRootFrame(clientIn)))
            .isEqualTo(CallResult.Success("hello for ${system.callerPackage}"))

        val large = MeasureInPrivilegedProcess("z".repeat(200_000))
        writeSuRootFrame(clientOut, marshallCall(large))
        assertThat(decodeOutcome(large, readSuRootFrame(clientIn))).isEqualTo(CallResult.Success(200_000))

        clientOut.close()
        serverThread.join(5_000)
        assertThat(serverThread.isAlive).isFalse()
        assertThat(system.activityManager.forceStopped).hasSize(1)
    }

    @Test
    fun givenClasspathWithQuotes_whenBuildLaunchCommand_thenSafelySingleQuoted() {
        val command = buildSuRootLaunchCommand(
            classpath = "/data/app/a'b/base.apk",
            appProcessPath = "/system/bin/app_process64",
            niceName = "com.merxury.blocker:shizuku_su_root",
            callerPackage = "com.merxury.blocker",
        )

        assertThat(command).contains("export CLASSPATH='/data/app/a'\\''b/base.apk';")
        assertThat(command).contains("exec '/system/bin/app_process64' /system/bin --nice-name='com.merxury.blocker:shizuku_su_root'")
        assertThat(command).contains(ShizukuSuRootMain::class.java.name)
        assertThat(command).endsWith("|| exit 127\n")
    }

    @Test
    fun givenFirstCandidateFailsAndSecondYieldsUidZero_whenCheckAndExecute_thenUsesWorkingCandidate() {
        val system = FakeSystemServices()
        val tried = mutableListOf<String>()
        val session = ProcessSuRootSession(
            classpath = "/data/app/base.apk",
            callerPackage = "com.merxury.blocker",
            appProcessPath = "/system/bin/app_process64",
            niceName = "com.merxury.blocker:shizuku_su_root",
            suCandidates = listOf("/missing/su", "/denied/su", "/working/su"),
            fileExists = { it != "/missing/su" },
            startProcess = { candidate ->
                tried += candidate
                if (candidate == "/denied/su") {
                    FakeExitedProcess(stderrText = "not allowed\n")
                } else {
                    FakeSuHelperProcess(uid = 0, system = system)
                }
            },
        )

        session.use {
            assertThat(it.checkAvailable()).isTrue()
            assertThat(tried).containsExactly("/denied/su", "/working/su").inOrder()

            val call = EchoInPrivilegedProcess("via-su")
            val reply = it.execute(marshallCall(call))
            assertThat(decodeOutcome(call, reply)).isEqualTo(CallResult.Success("via-su for ${system.callerPackage}"))
            // Reused the warm helper without starting another process.
            assertThat(tried).hasSize(2)
        }
    }

    @Test
    fun givenCandidateRunsAsNonRootUid_whenCheckAvailable_thenReturnsFalse() {
        val session = ProcessSuRootSession(
            classpath = "/data/app/base.apk",
            callerPackage = "com.merxury.blocker",
            appProcessPath = "/system/bin/app_process64",
            niceName = "com.merxury.blocker:shizuku_su_root",
            suCandidates = listOf("/nonroot/su"),
            fileExists = { true },
            startProcess = { FakeSuHelperProcess(uid = 2000, system = FakeSystemServices()) },
        )

        session.use {
            assertThat(it.checkAvailable()).isFalse()
            assertThrows(SuRootUnavailableException::class.java) {
                it.execute(marshallCall(EchoInPrivilegedProcess("hi")))
            }
        }
    }
}

private class FakeExitedProcess(stderrText: String) : Process() {
    private val out = ByteArrayOutputStream()
    private val inp = ByteArrayInputStream(ByteArray(0))
    private val err = ByteArrayInputStream(stderrText.toByteArray())

    override fun getOutputStream(): OutputStream = out
    override fun getInputStream(): InputStream = inp
    override fun getErrorStream(): InputStream = err
    override fun waitFor(): Int = 1
    override fun exitValue(): Int = 1
    override fun destroy() = Unit
    override fun isAlive(): Boolean = false
}

private class FakeSuHelperProcess(
    private val uid: Int,
    private val system: FakeSystemServices,
) : Process() {
    private val stdinOut = PipedOutputStream()
    private val stdinIn = PipedInputStream(stdinOut, 64 * 1024)
    private val stdoutOut = PipedOutputStream()
    private val stdoutIn = PipedInputStream(stdoutOut, 64 * 1024)
    private val errIn = ByteArrayInputStream(ByteArray(0))

    @Volatile
    private var alive = true

    private val worker = thread(isDaemon = true) {
        try {
            // Consume the single launch command line written by ProcessSuRootSession.
            val line = StringBuilder()
            while (true) {
                val ch = stdinIn.read()
                if (ch < 0 || ch == '\n'.code) break
                line.append(ch.toChar())
            }
            writeSuRootHandshake(stdoutOut, uid)
            if (uid == 0) {
                serveSuRootLoop(stdinIn, stdoutOut, system)
            }
        } catch (_: IOException) {
            // Closed by test teardown.
        } finally {
            alive = false
            runCatching { stdoutOut.close() }
        }
    }

    override fun getOutputStream(): OutputStream = stdinOut
    override fun getInputStream(): InputStream = stdoutIn
    override fun getErrorStream(): InputStream = errIn
    override fun waitFor(): Int {
        worker.join()
        return if (uid == 0) 0 else 1
    }
    override fun exitValue(): Int {
        if (alive) throw IllegalThreadStateException("still running")
        return if (uid == 0) 0 else 1
    }
    override fun destroy() {
        alive = false
        runCatching { stdinOut.close() }
        runCatching { stdinIn.close() }
        runCatching { stdoutOut.close() }
        runCatching { stdoutIn.close() }
    }
    override fun isAlive(): Boolean = alive
}
