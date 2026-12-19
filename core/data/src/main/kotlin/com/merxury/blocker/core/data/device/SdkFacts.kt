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
import kotlin.coroutines.CoroutineContext

private val dexEntry = Regex("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")
private const val MAX_APKS = 256
private const val MAX_DEX_BYTES = 32 * 1024 * 1024
private const val MAX_TOTAL_BYTES = 512L * 1024 * 1024
private const val MAX_VERIFICATION_BYTES = MAX_TOTAL_BYTES
private const val MAX_ENTRIES = 250_000
private const val MAX_TRUNCATED_SOURCE_BYTES = 1024L * 1024L
private const val MAX_TRUNCATED_SOURCE_BYTES_PER_TARGET = 32L * 1024L
private const val MAX_PROVIDER_ANCESTRY_DEPTH = 32
private const val DEFAULT_BLOOM_FILTER_BITS = 1 shl 24 // 2 MiB bitset
private const val OBJECT_DESCRIPTOR = "Ljava/lang/Object;"
private const val CONTENT_PROVIDER_DESCRIPTOR = "Landroid/content/ContentProvider;"

/** A method can be called in one APK and declared in another. */
internal class SdkFacts {
    val present = mutableSetOf<String>()
    val methods = mutableMapOf<String, SdkMethod>()
    val hookableSignals = mutableSetOf<String>()
    val ambiguousSdkTypes = mutableSetOf<String>()
    val unverifiedSignals = mutableSetOf<String>()
    val callers = mutableMapOf<SdkMethod, MutableSet<SdkCaller>>()
    val truncatedTargets = mutableSetOf<SdkMethod>()
}

internal data class SdkMethod(val descriptor: String, val dispatch: SdkDispatch)

internal enum class SdkDispatch {
    STATIC,
    VIRTUAL,
    INTERFACE,
}

internal data class SdkScanOptions(
    val bloomFilterBits: Int = DEFAULT_BLOOM_FILTER_BITS,
    val maxVerificationBytes: Long = MAX_VERIFICATION_BYTES,
    val maxTruncatedSourceBytes: Long = MAX_TRUNCATED_SOURCE_BYTES,
    val maxTruncatedSourceBytesPerTarget: Long = MAX_TRUNCATED_SOURCE_BYTES_PER_TARGET,
    val onDexOpen: (pass: Int, apk: File, dexEntry: String) -> Unit = { _, _, _ -> },
)

internal suspend fun scanSdkFacts(
    apks: List<File>,
    index: SdkRuleIndex,
    includeCallers: Boolean = true,
): SdkFacts = scanSdkFactsWithOptions(apks, index, includeCallers, SdkScanOptions())

internal suspend fun scanSdkFactsWithOptions(
    apks: List<File>,
    index: SdkRuleIndex,
    includeCallers: Boolean = true,
    options: SdkScanOptions = SdkScanOptions(),
): SdkFacts {
    if (apks.size !in 1..MAX_APKS) throw IOException("Unexpected APK count")
    val facts = SdkFacts()
    if (index.rules.isEmpty()) return facts
    val context = currentCoroutineContext()
    val scanner = DexScanner(index, facts, includeCallers, options)
    val pass1Bytes = forEachDex(
        apks = apks,
        pass = 0,
        maxTotalBytes = MAX_TOTAL_BYTES,
        context = context,
        onDexOpen = options.onDexOpen,
    ) { dex, apk, entryName ->
        scanner.inspect(dex, apk.name, entryName, context)
    }
    if (includeCallers) {
        scanner.verifyPending(apks, pass1Bytes, context)
    }
    scanner.finalizeFacts()
    return facts
}

private fun forEachDex(
    apks: List<File>,
    pass: Int,
    maxTotalBytes: Long,
    context: CoroutineContext,
    onDexOpen: (pass: Int, apk: File, dexEntry: String) -> Unit,
    onDex: (dex: DexBackedDexFile, apk: File, entryName: String) -> Unit,
): Long {
    var totalBytes = 0L
    var remaining = maxTotalBytes
    var entries = MAX_ENTRIES
    for (apk in apks) {
        context.ensureActive()
        ZipFile(apk).use { zip ->
            entries -= zip.size()
            if (entries < 0) throw IOException("Too many APK entries")
            val seen = mutableSetOf<String>()
            for (entry in zip.entries()) {
                context.ensureActive()
                if (!dexEntry.matches(entry.name)) continue
                if (!seen.add(entry.name)) throw IOException("Duplicate DEX entry")
                val size = entry.size
                if (size !in 1L..MAX_DEX_BYTES.toLong() || size > remaining) {
                    throw IOException("Invalid or oversized DEX")
                }
                remaining -= size
                totalBytes += size
                val bytes = ByteArray(size.toInt())
                DataInputStream(zip.getInputStream(entry)).use { input ->
                    input.readFully(bytes)
                    if (input.read() != -1) throw IOException("Unexpected DEX size")
                }
                onDexOpen(pass, apk, entry.name)
                onDex(DexBackedDexFile(null, bytes), apk, entry.name)
            }
        }
    }
    return totalBytes
}

private class SdkClassHeader(
    val superclass: String?,
    val isInterface: Boolean,
)

private enum class AncestryResult {
    VALID,
    INVALID,
    UNVERIFIED,
}

internal class TrackedClass(
    val type: String,
    var count: Int = 0,
    var countVerified: Boolean = true,
    var callerRefs: Int = 0,
    var witnessRefs: Int = 0,
    var witnessStringCharged: Boolean = false,
    var needAncestry: Boolean = false,
    var resolved: Boolean = false,
    var superclass: String? = null,
    var isInterface: Boolean = false,
    var minAncestorDepth: Int = Int.MAX_VALUE,
) {
    val isDuplicate: Boolean get() = count >= 2
    val hasCallerRefs: Boolean get() = callerRefs > 0 || witnessRefs > 0

    fun recordDefinition() {
        if (count < 2) count++
        if (count >= 2) countVerified = true
    }
}

private class DexScanner(
    private val index: SdkRuleIndex,
    private val facts: SdkFacts,
    private val includeCallers: Boolean,
    private val options: SdkScanOptions,
) {
    private val owners = index.methodOwners
    private val providers = index.providerOwners
    private val seenSdkTypes = hashSetOf<String>()
    private val knownSdkAncestry = HashMap<String, SdkClassHeader>()
    private val previousDefinitions = if (includeCallers) SdkTypeBloomFilter(options.bloomFilterBits) else null
    private val trackedDefinitions = HashMap<String, TrackedClass>()
    private val needsVerification = hashSetOf<String>()
    private val candidateProviders = mutableMapOf<String, String>()
    private val callerLedger = if (includeCallers) {
        SdkCallerLedger(
            facts = facts,
            options = options,
            isKnownDuplicate = ::isKnownDuplicate,
            isUnverified = ::isUnverifiedClass,
            isExcluded = ::isExcludedClass,
            isCurrentClassProvisional = ::isCurrentClassProvisional,
            registerCurrentClass = ::registerCurrentClass,
            lookupTracked = trackedDefinitions::get,
            releaseIfUnreferenced = ::releaseIfUnreferenced,
        )
    } else {
        null
    }

    fun inspect(dex: DexBackedDexFile, apk: String, name: String, context: CoroutineContext) {
        val hasSdkType = dex.typeSection.any { it in owners || it in index }
        if (!hasSdkType && !includeCallers) return
        val referencesSdk = includeCallers && hasSdkType &&
            dex.methodSection.any { it.definingClass in owners && it.descriptor() in index }
        for (cls in dex.classes) {
            context.ensureActive()
            inspectClass(cls, apk, name, referencesSdk, context)
        }
    }

    private fun inspectClass(
        cls: ClassDef,
        apk: String,
        name: String,
        referencesSdk: Boolean,
        context: CoroutineContext,
    ) {
        val type = cls.type
        val isSdkClass = type in index || type in owners
        if (isSdkClass && !seenSdkTypes.add(type)) {
            facts.ambiguousSdkTypes.add(type)
            knownSdkAncestry.remove(type)
            trackedDefinitions[type]?.let { tracked ->
                tracked.count = 2
                tracked.countVerified = true
                if (tracked.hasCallerRefs) callerLedger?.markKnownDuplicateCaller()
                needsVerification.remove(type)
            }
            return
        }
        if (includeCallers) {
            val tracked = trackedDefinitions[type]
            if (tracked != null) {
                tracked.recordDefinition()
                if (tracked.isDuplicate) {
                    if (tracked.hasCallerRefs) callerLedger?.markKnownDuplicateCaller()
                    needsVerification.remove(type)
                    return
                }
                if (tracked.needAncestry && !tracked.resolved && type !in needsVerification) {
                    resolveAncestorInPass1(tracked, cls)
                }
            }
        }
        if (isSdkClass) {
            if (includeCallers) {
                knownSdkAncestry[type] = SdkClassHeader(cls.superclass, AccessFlags.INTERFACE.isSet(cls.accessFlags))
            }
            if (type in index) {
                facts.present.add("class:${type.toClassName()}")
            }
            if (type in owners && AccessFlags.PUBLIC.isSet(cls.accessFlags)) {
                collectMethods(cls)
            }
            if (includeCallers && type in providers && AccessFlags.PUBLIC.isSet(cls.accessFlags)) {
                collectProviderOnCreate(cls)
            }
        }
        if (referencesSdk) {
            findCalls(cls, apk, name, context)
        }
        previousDefinitions?.add(type)
    }

    fun verifyPending(apks: List<File>, pass1Bytes: Long, context: CoroutineContext) {
        pruneOrphanedVerificationRequests()
        var verificationBytesUsed = 0L
        var round = 0
        while (needsVerification.isNotEmpty() && round < MAX_PROVIDER_ANCESTRY_DEPTH) {
            val remainingBudget = options.maxVerificationBytes - verificationBytesUsed
            if (pass1Bytes > remainingBudget) {
                break
            }
            round++
            val targets = needsVerification.toHashSet()
            needsVerification.clear()
            for (target in targets) {
                val tracked = trackedDefinitions[target] ?: continue
                tracked.count = 0
                if (tracked.needAncestry) {
                    tracked.resolved = false
                    tracked.superclass = null
                    tracked.isInterface = false
                }
            }
            val roundBytes = forEachDex(
                apks = apks,
                pass = round,
                maxTotalBytes = minOf(MAX_TOTAL_BYTES, remainingBudget),
                context = context,
                onDexOpen = options.onDexOpen,
            ) { dex, _, _ ->
                verifyDexHeaders(dex, targets, context)
            }
            verificationBytesUsed += roundBytes
            for (target in targets) {
                trackedDefinitions[target]?.countVerified = true
            }
            expandVerifiedAncestors(targets)
        }
    }

    private fun pruneOrphanedVerificationRequests() {
        if (facts.ambiguousSdkTypes.isNotEmpty()) {
            candidateProviders.keys.removeAll(facts.ambiguousSdkTypes)
            callerLedger?.pruneAmbiguousTargets()
        }
        if (needsVerification.isEmpty()) return
        val liveAncestors = collectLiveAncestors()
        val iterator = needsVerification.iterator()
        while (iterator.hasNext()) {
            val type = iterator.next()
            val tracked = trackedDefinitions[type]
            if (tracked == null || tracked.isDuplicate || type in facts.ambiguousSdkTypes) {
                iterator.remove()
                continue
            }
            val neededForAncestry = type in liveAncestors
            if (!neededForAncestry) {
                tracked.needAncestry = false
            }
            val neededForCallers = tracked.hasCallerRefs && !tracked.countVerified
            if (!neededForAncestry && !neededForCallers) {
                iterator.remove()
            }
        }
    }

    private fun collectLiveAncestors(): Set<String> {
        if (candidateProviders.isEmpty()) return emptySet()
        val live = hashSetOf<String>()
        for ((providerType, directSuperclass) in candidateProviders) {
            var current: String? = directSuperclass
            var depth = 0
            val visited = hashSetOf(providerType)
            while (current != null && depth < MAX_PROVIDER_ANCESTRY_DEPTH) {
                if (current == CONTENT_PROVIDER_DESCRIPTOR || current == OBJECT_DESCRIPTOR) break
                if (current in facts.ambiguousSdkTypes || !visited.add(current)) break
                val tracked = trackedDefinitions[current] ?: break
                if (tracked.isDuplicate) break
                if (current in needsVerification) {
                    live.add(current)
                }
                if (!tracked.resolved || tracked.isInterface) break
                current = tracked.superclass
                depth++
            }
        }
        return live
    }

    private fun verifyDexHeaders(dex: DexBackedDexFile, targets: Set<String>, context: CoroutineContext) {
        for (cls in dex.classes) {
            context.ensureActive()
            val type = cls.type
            if (type !in targets) continue
            val tracked = trackedDefinitions[type] ?: continue
            tracked.recordDefinition()
            if (tracked.isDuplicate) {
                tracked.resolved = false
                tracked.superclass = null
                tracked.isInterface = false
            } else if (tracked.needAncestry) {
                tracked.superclass = cls.superclass
                tracked.isInterface = AccessFlags.INTERFACE.isSet(cls.accessFlags)
                tracked.resolved = true
            }
        }
    }

    private fun expandVerifiedAncestors(targets: Set<String>) {
        for (target in targets) {
            val tracked = trackedDefinitions[target] ?: continue
            if (!tracked.needAncestry || !tracked.resolved || tracked.isDuplicate || tracked.isInterface) continue
            val parent = tracked.superclass ?: continue
            if (parent == CONTENT_PROVIDER_DESCRIPTOR || parent == OBJECT_DESCRIPTOR || parent == target) continue
            requestAncestor(parent, tracked.minAncestorDepth + 1, afterPass1 = true)
        }
    }

    fun finalizeFacts() {
        if (includeCallers) {
            finalizeProviders()
        }
        finalizeAmbiguousSdkTypes()
        callerLedger?.finalizeCallersAndTruncated()
    }

    private fun finalizeProviders() {
        for ((providerType, directSuperclass) in candidateProviders) {
            if (providerType in facts.ambiguousSdkTypes) continue
            val signal = "component:provider:${providerType.toClassName()}"
            when (evaluateProviderAncestry(providerType, directSuperclass)) {
                AncestryResult.VALID -> facts.hookableSignals.add(signal)
                AncestryResult.UNVERIFIED -> facts.unverifiedSignals.add(signal)
                AncestryResult.INVALID -> Unit
            }
        }
    }

    private fun finalizeAmbiguousSdkTypes() {
        if (facts.ambiguousSdkTypes.isEmpty()) return
        val ambiguousSdk = facts.ambiguousSdkTypes
        val ambiguousClassNames = ambiguousSdk.mapTo(HashSet(ambiguousSdk.size)) { it.toClassName() }
        facts.present.removeAll { signal ->
            when {
                signal.startsWith("class:") -> signal.substringAfter(':') in ambiguousClassNames
                signal.isMethodSignal() -> signal.substringAfter(':').substringBefore("->") in ambiguousSdk
                else -> false
            }
        }
        facts.methods.keys.removeAll { signal ->
            signal.substringAfter(':').substringBefore("->") in ambiguousSdk
        }
        facts.hookableSignals.removeAll { signal ->
            when {
                signal.startsWith("component:provider:") -> signal.substringAfterLast(':') in ambiguousClassNames
                signal.isMethodSignal() -> signal.substringAfter(':').substringBefore("->") in ambiguousSdk
                else -> false
            }
        }
    }

    private fun isKnownDuplicate(type: String): Boolean {
        if (type in facts.ambiguousSdkTypes) return true
        return trackedDefinitions[type]?.isDuplicate == true
    }

    private fun isUnverifiedClass(type: String): Boolean {
        if (type in facts.ambiguousSdkTypes) return false
        val tracked = trackedDefinitions[type] ?: return false
        return !tracked.isDuplicate && !tracked.countVerified
    }

    private fun isExcludedClass(type: String): Boolean {
        if (type in facts.ambiguousSdkTypes) return true
        val tracked = trackedDefinitions[type] ?: return false
        return tracked.isDuplicate || !tracked.countVerified
    }

    private fun isCurrentClassProvisional(type: String): Boolean {
        val existing = trackedDefinitions[type]
        if (existing != null) return !existing.countVerified
        if (type in seenSdkTypes) return false
        return previousDefinitions!!.mightContain(type)
    }

    private fun registerCurrentClass(type: String): TrackedClass {
        trackedDefinitions[type]?.let { return it }
        val mightHaveAppeared = type !in seenSdkTypes && previousDefinitions!!.mightContain(type)
        val tracked = TrackedClass(
            type = type,
            count = 1,
            countVerified = !mightHaveAppeared,
        )
        trackedDefinitions[type] = tracked
        if (mightHaveAppeared) {
            needsVerification.add(type)
        }
        return tracked
    }

    private fun releaseIfUnreferenced(tracked: TrackedClass) {
        if (!tracked.hasCallerRefs && !tracked.needAncestry) {
            trackedDefinitions.remove(tracked.type)
            needsVerification.remove(tracked.type)
        }
    }

    private fun collectMethods(cls: ClassDef) {
        val isInterface = AccessFlags.INTERFACE.isSet(cls.accessFlags)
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
            if (concreteMethod) {
                facts.hookableSignals.add(signal)
            }
        }
    }

    private fun collectProviderOnCreate(cls: ClassDef) {
        if (AccessFlags.INTERFACE.isSet(cls.accessFlags) || AccessFlags.ABSTRACT.isSet(cls.accessFlags)) return
        val superclass = cls.superclass
        if (superclass == null || superclass == OBJECT_DESCRIPTOR || superclass == cls.type) return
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
            candidateProviders[cls.type] = superclass
            if (superclass != CONTENT_PROVIDER_DESCRIPTOR) {
                requestAncestor(superclass, depth = 1, afterPass1 = false)
            }
        }
    }

    private fun resolveAncestorInPass1(tracked: TrackedClass, cls: ClassDef) {
        tracked.superclass = cls.superclass
        tracked.isInterface = AccessFlags.INTERFACE.isSet(cls.accessFlags)
        tracked.resolved = true
        if (tracked.isInterface) return
        val parent = tracked.superclass ?: return
        if (parent == CONTENT_PROVIDER_DESCRIPTOR || parent == OBJECT_DESCRIPTOR || parent == tracked.type) return
        requestAncestor(parent, tracked.minAncestorDepth + 1, afterPass1 = false)
    }

    private fun requestAncestor(type: String, depth: Int, afterPass1: Boolean) {
        if (depth >= MAX_PROVIDER_ANCESTRY_DEPTH) return
        if (type == CONTENT_PROVIDER_DESCRIPTOR || type == OBJECT_DESCRIPTOR) return
        val bloom = previousDefinitions ?: return
        var currentType = type
        var currentDepth = depth
        val visited = hashSetOf<String>()
        while (currentDepth < MAX_PROVIDER_ANCESTRY_DEPTH && visited.add(currentType)) {
            if (currentType in facts.ambiguousSdkTypes) return
            val knownSdk = knownSdkAncestry[currentType]
            if (knownSdk != null) {
                val next = resolveKnownSdkAncestor(currentType, currentDepth, knownSdk) ?: return
                currentType = next
                currentDepth++
                continue
            }
            val existing = trackedDefinitions[currentType]
            if (existing == null) {
                val mightHaveAppeared = bloom.mightContain(currentType)
                trackedDefinitions[currentType] = TrackedClass(
                    type = currentType,
                    count = 0,
                    countVerified = !mightHaveAppeared,
                    needAncestry = true,
                    minAncestorDepth = currentDepth,
                )
                if (mightHaveAppeared) needsVerification.add(currentType)
                return
            }
            if (existing.isDuplicate) return
            val improvedDepth = currentDepth < existing.minAncestorDepth
            if (improvedDepth) existing.minAncestorDepth = currentDepth
            if (!existing.needAncestry) {
                existing.needAncestry = true
                if (!existing.resolved) {
                    if (afterPass1) {
                        if (bloom.mightContain(currentType)) needsVerification.add(currentType)
                    } else if (existing.count > 0 || bloom.mightContain(currentType)) {
                        needsVerification.add(currentType)
                    }
                    return
                }
            }
            if (!existing.resolved || existing.isInterface || !improvedDepth) return
            val next = existing.superclass ?: return
            if (next == CONTENT_PROVIDER_DESCRIPTOR || next == OBJECT_DESCRIPTOR || next == currentType) return
            currentType = next
            currentDepth++
        }
    }

    private fun resolveKnownSdkAncestor(type: String, depth: Int, header: SdkClassHeader): String? {
        val existing = trackedDefinitions[type]
        val tracked = existing ?: TrackedClass(
            type = type,
            count = 1,
            countVerified = true,
            needAncestry = true,
            resolved = true,
            superclass = header.superclass,
            isInterface = header.isInterface,
            minAncestorDepth = depth,
        ).also { trackedDefinitions[type] = it }
        if (tracked.isDuplicate) return null
        val shouldExpand = existing == null || !tracked.resolved || depth < tracked.minAncestorDepth
        tracked.needAncestry = true
        tracked.countVerified = true
        tracked.resolved = true
        tracked.superclass = header.superclass
        tracked.isInterface = header.isInterface
        if (depth < tracked.minAncestorDepth) tracked.minAncestorDepth = depth
        needsVerification.remove(type)
        if (tracked.isInterface || !shouldExpand) return null
        val next = tracked.superclass ?: return null
        if (next == CONTENT_PROVIDER_DESCRIPTOR || next == OBJECT_DESCRIPTOR || next == type) return null
        return next
    }

    private fun evaluateProviderAncestry(providerType: String, directSuperclass: String): AncestryResult {
        var current: String? = directSuperclass
        var depth = 0
        val visited = hashSetOf(providerType)
        while (current != null && depth < MAX_PROVIDER_ANCESTRY_DEPTH) {
            if (current == CONTENT_PROVIDER_DESCRIPTOR) return AncestryResult.VALID
            if (current == OBJECT_DESCRIPTOR) return AncestryResult.INVALID
            if (current in facts.ambiguousSdkTypes || !visited.add(current)) return AncestryResult.INVALID
            val tracked = trackedDefinitions[current] ?: return AncestryResult.INVALID
            if (tracked.isDuplicate) return AncestryResult.INVALID
            if (!tracked.countVerified || (!tracked.resolved && current in needsVerification)) {
                return AncestryResult.UNVERIFIED
            }
            if (!tracked.resolved || tracked.isInterface) return AncestryResult.INVALID
            current = tracked.superclass
            depth++
        }
        return AncestryResult.INVALID
    }

    private fun findCalls(cls: ClassDef, apk: String, dex: String, context: CoroutineContext) {
        val ledger = callerLedger ?: return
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
                ledger.recordCall(
                    key = SdkMethod(descriptor, dispatch),
                    site = SdkCaller(apk, dex, caller, descriptor),
                    callerType = cls.type,
                )
            }
        }
    }
}

private fun String.toClassName(): String = removeSurrounding("L", ";").replace('/', '.')

private fun MethodReference.descriptor(): String = buildString {
    append(definingClass)
    append("->")
    append(name)
    parameterTypes.joinTo(this, separator = "", prefix = "(", postfix = ")")
    append(returnType)
}
