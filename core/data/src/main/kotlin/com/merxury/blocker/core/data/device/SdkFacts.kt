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
private const val MAX_TRACKED_CLASSES = 200_000
private const val MAX_TRUNCATED_SOURCES_PER_TARGET = 128
private const val OVERFLOW_SOURCE = "*"
private const val CONTENT_PROVIDER_DESCRIPTOR = "Landroid/content/ContentProvider;"

/** A method can be called in one APK and declared in another. */
internal class SdkFacts {
    val present = mutableSetOf<String>()
    val methods = mutableMapOf<String, SdkMethod>()
    val hookableSignals = mutableSetOf<String>()
    val ambiguousSdkTypes = mutableSetOf<String>()
    val callers = mutableMapOf<SdkMethod, MutableSet<SdkCaller>>()
    val truncatedTargets = mutableSetOf<SdkMethod>()
}

internal data class SdkMethod(val descriptor: String, val dispatch: SdkDispatch)

internal enum class SdkDispatch {
    STATIC,
    VIRTUAL,
    INTERFACE,
}

internal suspend fun scanSdkFacts(
    apks: List<File>,
    index: SdkRuleIndex,
    includeCallers: Boolean = true,
): SdkFacts {
    if (apks.size !in 1..256) throw IOException("Unexpected APK count")
    val facts = SdkFacts()
    if (index.rules.isEmpty()) return facts
    val scanner = DexScanner(index, facts, includeCallers)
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
    scanner.finalizeAmbiguous()
    return facts
}

private class DexScanner(
    private val index: SdkRuleIndex,
    private val facts: SdkFacts,
    private val includeCallers: Boolean,
) {
    private val owners = index.methodOwners
    private val providers = index.providerOwners
    private val seen = mutableSetOf<String>()
    private val ambiguous = mutableSetOf<String>()
    private val superclasses = HashMap<String, String>()
    private val candidateProviders = mutableSetOf<String>()
    private val truncatedSources = mutableMapOf<SdkMethod, MutableSet<String>>()
    private var callerCount = 0

    suspend fun inspect(dex: DexBackedDexFile, apk: String, name: String) {
        val context = currentCoroutineContext()
        val hasSdkType = dex.typeSection.any { it in owners || it in index }
        if (!hasSdkType && !includeCallers) return
        val referencesSdk = includeCallers && hasSdkType &&
            dex.methodSection.any { it.definingClass in owners && it.descriptor() in index }
        for (cls in dex.classes) {
            context.ensureActive()
            val isSdkClass = cls.type in owners || cls.type in index
            if (isSdkClass || includeCallers) {
                if (cls.type in seen) {
                    ambiguous.add(cls.type)
                    continue
                }
                if (seen.size >= MAX_TRACKED_CLASSES) throw IOException("Too many classes in APK")
                seen.add(cls.type)
                if (!AccessFlags.INTERFACE.isSet(cls.accessFlags)) {
                    cls.superclass?.takeIf { it != "Ljava/lang/Object;" }?.let { superclasses[cls.type] = it }
                }
            }
            if (isSdkClass) {
                if (cls.type in index) facts.present.add("class:" + cls.type.removeSurrounding("L", ";").replace('/', '.'))
                if (cls.type in owners && AccessFlags.PUBLIC.isSet(cls.accessFlags)) collectMethods(cls)
                if (cls.type in providers && AccessFlags.PUBLIC.isSet(cls.accessFlags)) collectProviderOnCreate(cls)
            }
            if (referencesSdk) findCalls(cls, apk, name)
        }
    }

    fun finalizeAmbiguous() {
        for (providerType in candidateProviders) {
            if (providerType !in ambiguous && extendsContentProvider(providerType)) {
                val className = providerType.removeSurrounding("L", ";").replace('/', '.')
                facts.hookableSignals.add("component:provider:$className")
            }
        }
        if (ambiguous.isEmpty()) return
        for (type in ambiguous) {
            if (type in index || type in owners || type in providers) {
                facts.ambiguousSdkTypes.add(type)
            }
        }
        val ambiguousClassNames = ambiguous.mapTo(HashSet(ambiguous.size)) {
            it.removeSurrounding("L", ";").replace('/', '.')
        }
        facts.present.removeAll { signal ->
            when {
                signal.startsWith("class:") -> signal.substringAfter(':') in ambiguousClassNames
                signal.isMethodSignal() -> signal.substringAfter(':').substringBefore("->") in ambiguous
                else -> false
            }
        }
        facts.methods.keys.removeAll { signal ->
            signal.substringAfter(':').substringBefore("->") in ambiguous
        }
        facts.hookableSignals.removeAll { signal ->
            when {
                signal.startsWith("component:provider:") -> signal.substringAfterLast(':') in ambiguousClassNames
                signal.isMethodSignal() -> signal.substringAfter(':').substringBefore("->") in ambiguous
                else -> false
            }
        }
        if (facts.callers.isNotEmpty()) {
            val iterator = facts.callers.entries.iterator()
            while (iterator.hasNext()) {
                val (target, sites) = iterator.next()
                if (target.descriptor.substringBefore("->") in ambiguous) {
                    iterator.remove()
                } else {
                    sites.removeAll { it.caller.substringBefore("->") in ambiguous }
                    if (sites.isEmpty()) iterator.remove()
                }
            }
        }
        if (facts.truncatedTargets.isNotEmpty()) {
            facts.truncatedTargets.removeAll { target ->
                if (target.descriptor.substringBefore("->") in ambiguous) return@removeAll true
                val sources = truncatedSources[target] ?: return@removeAll false
                if (OVERFLOW_SOURCE in sources) {
                    // When truncation-source tracking overflowed and ambiguous classes exist,
                    // require at least one independently verified unambiguous caller so duplicate
                    // classes alone can never fabricate startup evidence.
                    facts.callers[target].isNullOrEmpty()
                } else {
                    sources.all { it in ambiguous }
                }
            }
        }
    }

    private fun collectMethods(cls: ClassDef) {
        val isInterface = AccessFlags.INTERFACE.isSet(cls.accessFlags)
        val classIsFinal = AccessFlags.FINAL.isSet(cls.accessFlags)
        val instanceDispatch = if (isInterface) SdkDispatch.INTERFACE else SdkDispatch.VIRTUAL
        for (method in cls.methods) {
            if (method.definingClass != cls.type || !AccessFlags.PUBLIC.isSet(method.accessFlags)) continue
            val descriptor = method.descriptor()
            if (descriptor !in index) continue
            val static = AccessFlags.STATIC.isSet(method.accessFlags)
            val signal = if (static) "method:$descriptor" else "instance:$descriptor"
            facts.present.add(signal)
            facts.methods[signal] = SdkMethod(descriptor, if (static) SdkDispatch.STATIC else instanceDispatch)
            val concreteMethod = !isInterface &&
                !AccessFlags.ABSTRACT.isSet(method.accessFlags) &&
                !AccessFlags.NATIVE.isSet(method.accessFlags) &&
                !AccessFlags.SYNTHETIC.isSet(method.accessFlags) &&
                !AccessFlags.BRIDGE.isSet(method.accessFlags)
            if (concreteMethod && (static || classIsFinal || AccessFlags.FINAL.isSet(method.accessFlags))) {
                facts.hookableSignals.add(signal)
            }
        }
    }

    private fun collectProviderOnCreate(cls: ClassDef) {
        if (AccessFlags.INTERFACE.isSet(cls.accessFlags) || AccessFlags.ABSTRACT.isSet(cls.accessFlags)) return
        val superclass = cls.superclass
        if (superclass == null || superclass == "Ljava/lang/Object;") return
        val hasConcreteOnCreate = cls.methods.any { method ->
            method.definingClass == cls.type &&
                method.name == "onCreate" &&
                method.parameterTypes.isEmpty() &&
                method.returnType == "Z" &&
                AccessFlags.PUBLIC.isSet(method.accessFlags) &&
                !AccessFlags.STATIC.isSet(method.accessFlags) &&
                !AccessFlags.ABSTRACT.isSet(method.accessFlags) &&
                !AccessFlags.NATIVE.isSet(method.accessFlags) &&
                !AccessFlags.SYNTHETIC.isSet(method.accessFlags) &&
                !AccessFlags.BRIDGE.isSet(method.accessFlags)
        }
        if (hasConcreteOnCreate) {
            candidateProviders.add(cls.type)
        }
    }

    private fun extendsContentProvider(providerType: String): Boolean {
        var current: String? = superclasses[providerType]
        var depth = 0
        val visited = hashSetOf(providerType)
        while (current != null && depth < 32) {
            if (current == CONTENT_PROVIDER_DESCRIPTOR) return true
            if (current in ambiguous || !visited.add(current)) return false
            current = superclasses[current]
            depth++
        }
        return false
    }

    private suspend fun findCalls(cls: ClassDef, apk: String, dex: String) {
        val context = currentCoroutineContext()
        for (method in cls.methods) {
            context.ensureActive()
            val body = method.implementation ?: continue
            var instructions = 0
            for (instruction in body.instructions) {
                if (++instructions % 256 == 0) context.ensureActive()
                val dispatch = when (instruction.opcode) {
                    Opcode.INVOKE_STATIC, Opcode.INVOKE_STATIC_RANGE -> SdkDispatch.STATIC

                    Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_VIRTUAL_RANGE -> SdkDispatch.VIRTUAL

                    Opcode.INVOKE_INTERFACE, Opcode.INVOKE_INTERFACE_RANGE -> SdkDispatch.INTERFACE

                    Opcode.INVOKE_SUPER, Opcode.INVOKE_SUPER_RANGE -> {
                        val owner = ((instruction as ReferenceInstruction).reference as MethodReference).definingClass
                        when (owner) {
                            cls.superclass -> SdkDispatch.VIRTUAL
                            in cls.interfaces -> SdkDispatch.INTERFACE
                            else -> continue
                        }
                    }

                    else -> continue
                }
                val target = (instruction as ReferenceInstruction).reference as MethodReference
                if (target.definingClass !in owners) continue
                val descriptor = target.descriptor()
                if (descriptor !in index) continue
                val prefix = target.definingClass.substringBeforeLast('/', "") + "/"
                if (cls.type.startsWith(prefix)) continue
                val caller = method.descriptor()
                val site = SdkCaller(apk, dex, caller, descriptor)
                val key = SdkMethod(descriptor, dispatch)
                val sites = facts.callers[key]
                if (sites?.contains(site) == true) continue
                if (caller.length > MAX_CALLER_LENGTH || (sites?.size ?: 0) >= MAX_CALLERS_PER_METHOD || callerCount >= MAX_CALLERS) {
                    facts.truncatedTargets.add(key)
                    val sources = truncatedSources.getOrPut(key) { mutableSetOf() }
                    if (OVERFLOW_SOURCE !in sources) {
                        if (sources.size >= MAX_TRUNCATED_SOURCES_PER_TARGET) {
                            sources.clear()
                            sources.add(OVERFLOW_SOURCE)
                        } else {
                            sources.add(cls.type)
                        }
                    }
                } else {
                    facts.callers.getOrPut(key) { mutableSetOf() }.add(site)
                    callerCount++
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
