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
import android.os.Looper
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.merxury.blocker.core.privileged.CallBytes
import com.merxury.blocker.core.privileged.DirectSystemServices
import com.merxury.blocker.core.privileged.SystemServices
import com.merxury.blocker.core.privileged.encodeOutcome
import com.merxury.blocker.core.privileged.unmarshallCall
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.system.exitProcess

private const val TAG = "ShizukuSuRootMain"

// Unique 8-byte handshake header with no repeated leading byte, so scanning past any preamble
// printed by su or ART before main() starts is exact.
internal val SU_ROOT_MAGIC: ByteArray = "BLKRROOT".toByteArray(Charsets.US_ASCII)

// Wake reports cap at 12 MiB; allow plenty of headroom for large package lists or dumps.
internal const val MAX_SU_ROOT_REPLY_BYTES = 32 * 1024 * 1024

// Maximum non-protocol bytes allowed before the handshake magic appears.
internal const val MAX_HANDSHAKE_PREAMBLE_BYTES = 64 * 1024

/**
 * Entry point for the uid 0 `app_process` spawned via `su` from [ShizukuPrivilegedService] when
 * Shizuku/Sui runs as the shell (uid 2000) on a device where `su` is available to the shell
 * (such as Android `userdebug` builds).
 *
 * Communicates with its parent [ShizukuPrivilegedService] over length-prefixed binary frames on
 * its isolated stdin/stdout descriptors. Exits cleanly when stdin reaches EOF so no orphan root
 * process survives parent termination.
 */
@SuppressLint("LogNotTimber")
internal object ShizukuSuRootMain {

    @JvmStatic
    fun main(args: Array<String>) {
        val (rawInFd, rawOutFd) = isolateProtocolDescriptors()
        try {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        } catch (e: RuntimeException) {
            Log.d(TAG, "Main looper already prepared: ${e.message}")
        }
        val callerPackage = args.firstOrNull()?.takeIf { it.isNotBlank() } ?: "android"
        val uid = Process.myUid()
        val input = FileInputStream(rawInFd)
        val output = BufferedOutputStream(FileOutputStream(rawOutFd))
        try {
            writeSuRootHandshake(output, uid)
            if (uid != 0) {
                Log.w(TAG, "su root helper started as uid $uid instead of 0; exiting")
                exitProcess(1)
            }
            serveSuRootLoop(input, output, DirectSystemServices { callerPackage })
            exitProcess(0)
        } catch (e: Throwable) {
            Log.e(TAG, "su root helper failed", e)
            exitProcess(2)
        } finally {
            runCatching { input.close() }
            runCatching { output.close() }
        }
    }

    /**
     * Duplicates stdin and stdout for our binary protocol, then redirects fd 1 to stderr and fd 0
     * to `/dev/null` so incidental framework output or child tools never corrupt the protocol pipe.
     */
    private fun isolateProtocolDescriptors(): Pair<FileDescriptor, FileDescriptor> {
        val rawInFd = Os.dup(FileDescriptor.`in`)
        val rawOutFd = Os.dup(FileDescriptor.out)
        Os.dup2(FileDescriptor.err, OsConstants.STDOUT_FILENO)
        System.setOut(System.err)
        try {
            val devNull = Os.open("/dev/null", OsConstants.O_RDONLY, 0)
            try {
                Os.dup2(devNull, OsConstants.STDIN_FILENO)
            } finally {
                Os.close(devNull)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cannot redirect stdin to /dev/null", e)
        }
        return rawInFd to rawOutFd
    }
}

internal fun writeSuRootHandshake(output: OutputStream, uid: Int) {
    val dataOut = DataOutputStream(output)
    dataOut.write(SU_ROOT_MAGIC)
    dataOut.writeInt(uid)
    dataOut.flush()
}

/**
 * Scans [input] past any startup noise until [SU_ROOT_MAGIC] appears, then returns the reported
 * process uid.
 */
internal fun readSuRootHandshake(input: InputStream): Int {
    var matched = 0
    var scanned = 0
    while (matched < SU_ROOT_MAGIC.size) {
        val next = input.read()
        if (next < 0) throw IOException("su root helper exited before completing handshake")
        scanned++
        if (scanned > MAX_HANDSHAKE_PREAMBLE_BYTES) {
            throw IOException("su root helper produced too much output before handshake")
        }
        matched = when (val b = next.toByte()) {
            SU_ROOT_MAGIC[matched] -> matched + 1
            SU_ROOT_MAGIC[0] -> 1
            else -> 0
        }
    }
    return DataInputStream(input).readInt()
}

internal fun writeSuRootFrame(output: DataOutputStream, payload: ByteArray) {
    output.writeInt(payload.size)
    output.write(payload)
    output.flush()
}

internal fun readSuRootFrame(input: DataInputStream, maxBytes: Int = MAX_SU_ROOT_REPLY_BYTES): ByteArray {
    val length = input.readInt()
    if (length !in 0..maxBytes) {
        throw IOException("Invalid su root frame length: $length (max $maxBytes)")
    }
    val bytes = ByteArray(length)
    input.readFully(bytes)
    return bytes
}

/**
 * Reads marshalled [com.merxury.blocker.core.privileged.PrivilegedCall] frames from [input], runs
 * each against [system], and writes the encoded outcomes to [output] until EOF.
 */
internal fun serveSuRootLoop(
    input: InputStream,
    output: OutputStream,
    system: SystemServices,
) {
    val dataIn = DataInputStream(BufferedInputStream(input))
    val dataOut = DataOutputStream(BufferedOutputStream(output))
    while (true) {
        val length = try {
            dataIn.readInt()
        } catch (_: EOFException) {
            return
        }
        if (length <= 0 || length > CallBytes.MAX_REQUEST_BYTES) {
            throw IOException("Invalid su root request length: $length")
        }
        val requestBytes = ByteArray(length)
        dataIn.readFully(requestBytes)
        val call = unmarshallCall(requestBytes)
        val outcomeBytes = encodeOutcome(call, system)
        writeSuRootFrame(dataOut, outcomeBytes)
    }
}
