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

package com.merxury.blocker.core.data.device

private const val BLOOM_PROBE_COUNT = 4

/**
 * Fixed-size negative-membership Bloom filter used strictly as a Pass-1 optimization.
 * False negatives are impossible; false positives or saturation only schedule exact
 * header-only Pass-2 verification and never mark a class ambiguous on their own.
 */
internal class SdkTypeBloomFilter(bitCount: Int) {
    init {
        require(bitCount in 64..(1 shl 28) && (bitCount and (bitCount - 1)) == 0) {
            "Bloom filter bitCount must be a power of two in 64..${1 shl 28}: $bitCount"
        }
    }

    private val words = LongArray(bitCount ushr 6)
    private val mask = (bitCount - 1).toLong()
    private val saturationLimit = (bitCount ushr 2).coerceAtLeast(1)
    private var insertedCount = 0
    private var saturated = false

    fun mightContain(value: String): Boolean {
        if (saturated) return true
        val h1 = hash1(value)
        val h2 = hash2(value)
        for (probe in 0 until BLOOM_PROBE_COUNT) {
            val bitIndex = ((h1 + probe * h2) and mask).toInt()
            if ((words[bitIndex ushr 6] and (1L shl (bitIndex and 63))) == 0L) {
                return false
            }
        }
        return true
    }

    fun add(value: String) {
        if (saturated) return
        val h1 = hash1(value)
        val h2 = hash2(value)
        for (probe in 0 until BLOOM_PROBE_COUNT) {
            val bitIndex = ((h1 + probe * h2) and mask).toInt()
            words[bitIndex ushr 6] = words[bitIndex ushr 6] or (1L shl (bitIndex and 63))
        }
        if (++insertedCount >= saturationLimit) {
            saturated = true
        }
    }

    private fun hash1(value: String): Long {
        var h = -0x340d631b7bdddcdbL xor value.length.toLong()
        for (i in 0 until value.length) {
            h = (h xor value[i].code.toLong()) * 0x100000001b3L
        }
        return mix64(h)
    }

    private fun hash2(value: String): Long {
        var h = 0x517cc1b727220a95L xor (value.length.toLong() * -0x61c8864680b583ebL)
        for (i in 0 until value.length) {
            h = java.lang.Long.rotateLeft(h xor value[i].code.toLong(), 13) * -0x61c8864680b583ebL
        }
        return mix64(h) or 1L
    }

    private fun mix64(z: Long): Long {
        var x = z
        x = (x xor (x ushr 30)) * -0x40a7b892e31b1a47L
        x = (x xor (x ushr 27)) * -0x6b2fb644ecceee15L
        return x xor (x ushr 31)
    }
}
