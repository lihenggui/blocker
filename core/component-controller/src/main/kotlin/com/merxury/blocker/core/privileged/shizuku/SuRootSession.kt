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

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import com.merxury.blocker.core.privileged.CallBytes
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "SuRootSession"
private const val HANDSHAKE_TIMEOUT_MILLIS = 10_000L
private const val STDERR_TAIL_LIMIT = 2048

/**
 * Prefix carried in Binder [IllegalStateException] messages when the `su` root helper process
 * cannot start or dies mid-call, so the app side distinguishes helper loss from call errors.
 */
internal const val SU_ROOT_UNAVAILABLE_PREFIX = "SU_ROOT_UNAVAILABLE: "

internal val SU_CANDIDATES: List<String> = listOf(
    "/system/xbin/su",
    "/system/bin/su",
    "/sbin/su",
    "/debug_ramdisk/su",
    "/data/adb/ksu/bin/su",
    "/data/adb/ap/bin/su",
    "su",
)

internal class SuRootUnavailableException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Manages a uid 0 root helper process spawned via `su` from inside [ShizukuPrivilegedService].
 */
internal interface SuRootSession : Closeable {
    /** Probes whether `su` can start a uid 0 helper process, keeping it warm for subsequent calls. */
    fun checkAvailable(): Boolean

    /**
     * Runs a marshalled [com.merxury.blocker.core.privileged.PrivilegedCall] in the uid 0 helper
     * and returns the raw bytes from `encodeOutcome`.
     *
     * @throws SuRootUnavailableException when `su` is unavailable or the helper process dies
     */
    fun execute(requestBytes: ByteArray): ByteArray
}

@SuppressLint("LogNotTimber")
internal class ProcessSuRootSession(
    private val classpath: String,
    private val callerPackage: String,
    private val appProcessPath: String,
    private val niceName: String,
    private val suCandidates: List<String> = SU_CANDIDATES,
    private val fileExists: (String) -> Boolean = { File(it).exists() },
    private val startProcess: (String) -> java.lang.Process = { candidate -> ProcessBuilder(candidate).start() },
    private val handshakeTimeoutMillis: Long = HANDSHAKE_TIMEOUT_MILLIS,
) : SuRootSession {

    constructor(context: Context) : this(
        classpath = buildApkClasspath(context),
        callerPackage = context.packageName,
        appProcessPath = resolveAppProcessPath(),
        niceName = "${context.packageName}:shizuku_su_root",
    )

    private class RunningHelper(
        val process: java.lang.Process,
        val input: DataInputStream,
        val output: DataOutputStream,
    ) : Closeable {
        fun isAlive(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            process.isAlive
        } else {
            try {
                process.exitValue()
                false
            } catch (_: IllegalThreadStateException) {
                true
            }
        }

        override fun close() {
            runCatching { output.close() }
            runCatching { input.close() }
            runCatching { killProcess(process) }
        }
    }

    private val lock = Any()
    private var active: RunningHelper? = null

    override fun checkAvailable(): Boolean = synchronized(lock) {
        if (active?.isAlive() == true) return true
        active?.close()
        active = startHelper()
        active != null
    }

    override fun execute(requestBytes: ByteArray): ByteArray {
        require(requestBytes.size in 1..CallBytes.MAX_REQUEST_BYTES) {
            "Invalid request size: ${requestBytes.size}"
        }
        return synchronized(lock) {
            val helper = active?.takeIf { it.isAlive() } ?: startHelper()?.also { active = it }
                ?: throw SuRootUnavailableException("No working su binary available in Shizuku shell")
            try {
                writeSuRootFrame(helper.output, requestBytes)
                readSuRootFrame(helper.input)
            } catch (e: IOException) {
                helper.close()
                if (active === helper) active = null
                throw SuRootUnavailableException("su root helper stopped during call: ${e.message}", e)
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            active?.close()
            active = null
        }
    }

    private fun startHelper(): RunningHelper? {
        if (classpath.isBlank()) {
            Log.w(TAG, "Cannot start su root helper: empty APK classpath")
            return null
        }
        val launchCommand = buildSuRootLaunchCommand(classpath, appProcessPath, niceName, callerPackage)
        for (candidate in suCandidates) {
            if (candidate.startsWith("/") && !fileExists(candidate)) continue
            val helper = tryStartCandidate(candidate, launchCommand)
            if (helper != null) return helper
        }
        return null
    }

    private fun tryStartCandidate(candidate: String, launchCommand: String): RunningHelper? {
        val process = try {
            startProcess(candidate)
        } catch (e: IOException) {
            Log.d(TAG, "Cannot exec $candidate: ${e.message}")
            return null
        }
        val stderrTail = StringBuilder()
        drainStderrAsync(process, stderrTail)
        val timedOut = AtomicBoolean(false)
        val timeoutTask = handshakeTimer.schedule({
            timedOut.set(true)
            killProcess(process)
        }, handshakeTimeoutMillis, TimeUnit.MILLISECONDS)
        try {
            val output = DataOutputStream(BufferedOutputStream(process.outputStream))
            output.write(launchCommand.toByteArray(Charsets.UTF_8))
            output.flush()
            val bufferedIn = BufferedInputStream(process.inputStream)
            val uid = readSuRootHandshake(bufferedIn)
            if (uid != 0) {
                Log.w(TAG, "$candidate helper ran as uid $uid, not 0")
                killProcess(process)
                return null
            }
            Log.i(TAG, "Started uid 0 root helper through Shizuku shell using $candidate")
            return RunningHelper(process, DataInputStream(bufferedIn), output)
        } catch (e: Exception) {
            val detail = synchronized(stderrTail) { stderrTail.toString().trim() }
            if (timedOut.get()) {
                Log.w(TAG, "$candidate timed out waiting for uid 0 helper handshake ($detail)")
            } else {
                Log.d(TAG, "$candidate did not yield uid 0 helper: ${e.message} ($detail)")
            }
            killProcess(process)
            return null
        } finally {
            timeoutTask.cancel(false)
        }
    }

    private fun drainStderrAsync(process: java.lang.Process, tail: StringBuilder) {
        val thread = Thread({
            try {
                process.errorStream.bufferedReader().use { reader ->
                    val buffer = CharArray(1024)
                    while (true) {
                        val read = reader.read(buffer)
                        if (read < 0) break
                        synchronized(tail) {
                            tail.appendRange(buffer, 0, read)
                            if (tail.length > STDERR_TAIL_LIMIT) {
                                tail.delete(0, tail.length - STDERR_TAIL_LIMIT)
                            }
                        }
                    }
                }
            } catch (_: IOException) {
                // Stream closed when the helper stops.
            }
        }, "SuRootStderr").apply { isDaemon = true }
        thread.start()
    }

    private companion object {
        val handshakeTimer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "SuRootHandshakeTimeout").apply { isDaemon = true }
        }
    }
}

internal fun buildSuRootLaunchCommand(
    classpath: String,
    appProcessPath: String,
    niceName: String,
    callerPackage: String,
): String = buildString {
    append("export CLASSPATH=").append(shellSingleQuote(classpath))
    append("; exec ").append(shellSingleQuote(appProcessPath))
    append(" /system/bin --nice-name=").append(shellSingleQuote(niceName))
    append(' ').append(ShizukuSuRootMain::class.java.name)
    append(' ').append(shellSingleQuote(callerPackage))
    append(" || exit 127\n")
}

internal fun shellSingleQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

private fun buildApkClasspath(context: Context): String {
    val info = context.applicationInfo ?: return ""
    return (listOfNotNull(info.sourceDir) + info.splitSourceDirs.orEmpty())
        .filter { it.isNotBlank() }
        .joinToString(":")
}

private fun resolveAppProcessPath(): String {
    val selfExe = try {
        File("/proc/self/exe").canonicalPath
    } catch (_: IOException) {
        null
    }
    if (selfExe != null && !selfExe.startsWith("/proc/") && File(selfExe).canExecute()) {
        return selfExe
    }
    val candidates = if (Process.is64Bit()) {
        listOf("/system/bin/app_process64", "/system/bin/app_process")
    } else {
        listOf("/system/bin/app_process32", "/system/bin/app_process")
    }
    return candidates.firstOrNull { File(it).canExecute() } ?: "/system/bin/app_process"
}

private fun killProcess(process: java.lang.Process) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        process.destroyForcibly()
    } else {
        process.destroy()
    }
}
