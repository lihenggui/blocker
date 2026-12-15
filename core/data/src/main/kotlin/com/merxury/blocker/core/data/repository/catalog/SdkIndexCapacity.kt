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

package com.merxury.blocker.core.data.repository.catalog

import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.io.InputStreamReader
import kotlin.coroutines.CoroutineContext

internal class InsufficientIndexMemory : Exception("Insufficient heap to index SDK catalog")

internal fun availableHeapBytes(): Long = Runtime.getRuntime().run { maxMemory() - (totalMemory() - freeMemory()) }

// An API 35 trial with 220,001 short class declarations fit a 40 MiB heap.
// After accounting for decoded text, that leaves about 155 bytes per entry.
private const val ENTRY_OVERHEAD_BYTES = 160L

/** Check UTF-8 and estimate the working set before allocating the index. */
internal fun checkSdkIndexCapacity(
    input: InputStream,
    context: CoroutineContext,
    available: Long,
) {
    val reader = InputStreamReader(input, Charsets.UTF_8.newDecoder())
    val buffer = CharArray(DEFAULT_BUFFER_SIZE)
    var quoted = false
    var escaped = false
    var stringLength = 0L
    var longest = 0L
    var estimate = 0L
    while (true) {
        context.ensureActive()
        val count = reader.read(buffer)
        if (count < 0) return
        estimate += count * Char.SIZE_BYTES
        for (i in 0 until count) {
            val ch = buffer[i]
            when {
                escaped -> {
                    escaped = false
                    longest = maxOf(longest, ++stringLength)
                }

                quoted && ch == '\\' -> escaped = true

                ch == '"' -> {
                    quoted = !quoted
                    stringLength = 0
                }

                quoted -> longest = maxOf(longest, ++stringLength)

                ch == ',' -> estimate += ENTRY_OVERHEAD_BYTES
            }
        }
        // Allow space for the largest token while the decoder grows its text buffers.
        if (estimate + longest * 8 > available) throw InsufficientIndexMemory()
    }
}
