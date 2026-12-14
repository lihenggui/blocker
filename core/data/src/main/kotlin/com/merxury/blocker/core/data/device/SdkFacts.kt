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

import com.merxury.blocker.core.model.sdk.SdkCaller
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.jf.dexlib2.AccessFlags
import org.jf.dexlib2.Opcode
import org.jf.dexlib2.dexbacked.DexBackedDexFile
import org.jf.dexlib2.iface.ClassDef
import org.jf.dexlib2.iface.instruction.ReferenceInstruction
import org.jf.dexlib2.iface.reference.MethodReference
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

private val dexEntry = Regex("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")
private const val MAX_DEX_BYTES = 24 * 1024 * 1024
private const val MAX_TOTAL_BYTES = 256L * 1024 * 1024
private const val MAX_ENTRIES = 100_000
private const val MAX_CALLERS = 4096
private const val MAX_CALLER_LENGTH = 2048
private const val MAX_CALLERS_PER_METHOD = 128

/** Presence and references stay separate across the entire split set. */
internal class SdkFacts {
    val present = mutableSetOf<String>()
    val callers = mutableSetOf<SdkCaller>()
    val truncatedTargets = mutableSetOf<String>()
}

internal suspend fun scanSdkFacts(
    apks: List<File>,
    index: SdkRuleIndex,
): SdkFacts {
    if (apks.size !in 1..256) throw IOException("Unexpected APK count")
    val facts = SdkFacts()
    if (index.rules.isEmpty()) return facts
    val scanner = DexScanner(index, facts)
    var remaining = MAX_TOTAL_BYTES
    var entries = MAX_ENTRIES
    for (apk in apks) {
        currentCoroutineContext().ensureActive()
        ZipFile(apk).use { zip ->
            entries -= zip.size()
            if (entries < 0) throw IOException("Too many APK entries")
            val seen = mutableSetOf<String>()
            for (entry in zip.entries()) {
                currentCoroutineContext().ensureActive()
                if (!dexEntry.matches(entry.name)) continue
                if (!seen.add(entry.name)) throw IOException("Duplicate DEX entry")
                val size = entry.size
                if (size !in 1L..MAX_DEX_BYTES.toLong() || size > remaining) throw IOException("Invalid or oversized DEX")
                remaining -= size
                val bytes = ByteArray(size.toInt())
                DataInputStream(zip.getInputStream(entry)).use { input ->
                    input.readFully(bytes)
                    if (input.read() != -1) throw IOException("Unexpected DEX size")
                }
                scanner.inspect(DexBackedDexFile(null, bytes), apk.name, entry.name)
            }
        }
    }
    return facts
}

private class DexScanner(private val index: SdkRuleIndex, private val facts: SdkFacts) {
    private val classes = index.classFacts
    private val owners = index.methods.mapTo(mutableSetOf()) { it.substringBefore("->") }
    private val seen = mutableSetOf<String>()
    private val counts = mutableMapOf<String, Int>()

    suspend fun inspect(dex: DexBackedDexFile, apk: String, name: String) {
        val context = currentCoroutineContext()
        if (dex.typeSection.none { it in owners || it in classes }) return
        val referencesSdk = dex.methodSection.any { it.definingClass in owners && it.descriptor() in index.methods }
        for (cls in dex.classes) {
            context.ensureActive()
            if (cls.type in owners || cls.type in classes) {
                if (!seen.add(cls.type)) throw IOException("Ambiguous SDK class")
                classes[cls.type]?.let(facts.present::add)
                if (cls.type in owners && AccessFlags.PUBLIC.isSet(cls.accessFlags)) collectMethods(cls)
            }
            if (referencesSdk) findCalls(cls, apk, name)
        }
    }

    private fun collectMethods(cls: ClassDef) {
        for (method in cls.directMethods) {
            if (method.definingClass != cls.type) continue
            if (!AccessFlags.PUBLIC.isSet(method.accessFlags) || !AccessFlags.STATIC.isSet(method.accessFlags)) continue
            val descriptor = method.descriptor()
            if (descriptor in index.methods) facts.present.add("method:$descriptor")
        }
    }

    private suspend fun findCalls(cls: ClassDef, apk: String, dex: String) {
        val context = currentCoroutineContext()
        for (method in cls.methods) {
            context.ensureActive()
            val body = method.implementation ?: continue
            var instructions = 0
            for (instruction in body.instructions) {
                if (++instructions % 256 == 0) context.ensureActive()
                if (instruction.opcode != Opcode.INVOKE_STATIC && instruction.opcode != Opcode.INVOKE_STATIC_RANGE) continue
                val target = (instruction as ReferenceInstruction).reference as MethodReference
                if (target.definingClass !in owners) continue
                val descriptor = target.descriptor()
                if (descriptor !in index.methods) continue
                val prefix = target.definingClass.substringBeforeLast('/', "") + "/"
                if (cls.type.startsWith(prefix)) continue
                val caller = method.descriptor()
                val site = SdkCaller(apk, dex, caller, descriptor)
                if (site in facts.callers) continue
                val count = counts[descriptor] ?: 0
                if (caller.length > MAX_CALLER_LENGTH || count >= MAX_CALLERS_PER_METHOD || facts.callers.size >= MAX_CALLERS) {
                    facts.truncatedTargets.add(descriptor)
                } else {
                    facts.callers.add(site)
                    counts[descriptor] = count + 1
                }
            }
        }
    }
}

private fun MethodReference.descriptor(): String = buildString {
    append(definingClass)
    append("->")
    append(name)
    parameterTypes.joinTo(this, separator = "", prefix = "(", postfix = ")")
    append(returnType)
}
