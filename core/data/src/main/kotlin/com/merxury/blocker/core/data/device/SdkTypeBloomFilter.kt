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
private const val MIN_BIT_COUNT = 64
private const val MAX_BIT_COUNT = 1 shl 28
private const val WORD_SHIFT = 6 // 64 bits per Long word
private const val WORD_BIT_MASK = 63 // (1 shl WORD_SHIFT) - 1
private const val SATURATION_RATIO_SHIFT = 2 // Saturate at 25% load (bitCount / 4)

/** 64-bit FNV-1a offset basis (unsigned 0xcbf29ce484222325). */
private const val FNV64_OFFSET_BASIS = -0x340d631b7bdddcdbL

/** 64-bit FNV-1a prime (0x00000100000001b3). */
private const val FNV64_PRIME = 0x100000001b3L

/** FxHash 64-bit seed constant (0x517cc1b727220a95). */
private const val FXHASH_SEED_64 = 0x517cc1b727220a95L

/** 64-bit golden-ratio multiplier floor(2^64 / phi) (unsigned 0x9e3779b97f4a7c15). */
private const val GOLDEN_RATIO_64 = -0x61c8864680b583ebL
private const val HASH2_ROTATE_BITS = 13

/** SplitMix64 (Stafford Mix13) finalizer multipliers (unsigned 0xbf58476d1ce4e5b9, 0x94d049bb133111eb). */
private const val SPLITMIX64_MUL_1 = -0x40a7b892e31b1a47L
private const val SPLITMIX64_MUL_2 = -0x6b2fb644ecceee15L
private const val SPLITMIX64_SHIFT_1 = 30
private const val SPLITMIX64_SHIFT_2 = 27
private const val SPLITMIX64_SHIFT_3 = 31

/**
 * Fixed-size negative-membership Bloom filter used strictly as a Pass-1 optimization.
 * False negatives are impossible; false positives or saturation only schedule exact
 * header-only Pass-2 verification and never mark a class ambiguous on their own.
 */
internal class SdkTypeBloomFilter(bitCount: Int) {
    init {
        require(bitCount in MIN_BIT_COUNT..MAX_BIT_COUNT && (bitCount and (bitCount - 1)) == 0) {
            "Bloom filter bitCount must be a power of two in $MIN_BIT_COUNT..$MAX_BIT_COUNT: $bitCount"
        }
    }

    private val words = LongArray(bitCount ushr WORD_SHIFT)
    private val mask = (bitCount - 1).toLong()
    private val saturationLimit = (bitCount ushr SATURATION_RATIO_SHIFT).coerceAtLeast(1)
    private var insertedCount = 0
    private var saturated = false

    fun mightContain(value: String): Boolean {
        if (saturated) return true
        val h1 = hash1(value)
        val h2 = hash2(value)
        for (probe in 0 until BLOOM_PROBE_COUNT) {
            val bitIndex = ((h1 + probe * h2) and mask).toInt()
            if ((words[bitIndex ushr WORD_SHIFT] and (1L shl (bitIndex and WORD_BIT_MASK))) == 0L) {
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
            val wordIndex = bitIndex ushr WORD_SHIFT
            words[wordIndex] = words[wordIndex] or (1L shl (bitIndex and WORD_BIT_MASK))
        }
        if (++insertedCount >= saturationLimit) {
            saturated = true
        }
    }

    private fun hash1(value: String): Long {
        var h = FNV64_OFFSET_BASIS xor value.length.toLong()
        for (i in 0 until value.length) {
            h = (h xor value[i].code.toLong()) * FNV64_PRIME
        }
        return mix64(h)
    }

    private fun hash2(value: String): Long {
        var h = FXHASH_SEED_64 xor (value.length.toLong() * GOLDEN_RATIO_64)
        for (i in 0 until value.length) {
            h = java.lang.Long.rotateLeft(h xor value[i].code.toLong(), HASH2_ROTATE_BITS) * GOLDEN_RATIO_64
        }
        return mix64(h) or 1L
    }

    private fun mix64(z: Long): Long {
        var x = z
        x = (x xor (x ushr SPLITMIX64_SHIFT_1)) * SPLITMIX64_MUL_1
        x = (x xor (x ushr SPLITMIX64_SHIFT_2)) * SPLITMIX64_MUL_2
        return x xor (x ushr SPLITMIX64_SHIFT_3)
    }
}
