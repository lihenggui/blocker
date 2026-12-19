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
import com.merxury.blocker.core.model.sdk.SdkDexCoverage
import com.merxury.blocker.core.model.sdk.SdkDexIssue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.jf.dexlib2.AccessFlags
import org.jf.dexlib2.Opcode
import org.jf.dexlib2.dexbacked.DexBackedDexFile
import org.jf.dexlib2.iface.ClassDef
import org.jf.dexlib2.iface.instruction.ReferenceInstruction
import org.jf.dexlib2.iface.reference.MethodReference
import timber.log.Timber
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.util.zip.ZipException
import java.util.zip.ZipFile
import kotlin.coroutines.CoroutineContext

private val dexEntry = Regex("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")
private const val MAX_APKS = 256
internal const val MAX_DEX_BYTES = 32 * 1024 * 1024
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
    var dexCoverage: SdkDexCoverage = SdkDexCoverage.COMPLETE
    val dexIssues = mutableSetOf<SdkDexIssue>()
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
    val maxDexBytes: Int = MAX_DEX_BYTES,
    val maxTotalBytes: Long = MAX_TOTAL_BYTES,
    val onDexOpen: (pass: Int, apk: File, dexEntry: String) -> Unit = { _, _, _ -> },
)

private data class DexEntryKey(val apkIndex: Int, val entryName: String)

private data class DexPassStats(
    val totalBytes: Long,
    val parsedDexCount: Int,
    val skippedDexCount: Int,
)

private class MalformedDexEntryException(message: String) : Exception(message)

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
    val skippedEntries = hashSetOf<DexEntryKey>()
    val pass1 = forEachDex(
        apks = apks,
        pass = 0,
        maxDexBytes = options.maxDexBytes,
        maxTotalBytes = options.maxTotalBytes,
        skippedEntries = skippedEntries,
        recordSkip = { key, issue ->
            skippedEntries.add(key)
            facts.dexIssues.add(issue)
        },
        context = context,
        onDexOpen = options.onDexOpen,
    ) { dex, apk, entryName ->
        scanner.inspectIsolated(dex, apk.name, entryName, context)
    }
    facts.dexCoverage = when {
        pass1.skippedDexCount == 0 -> SdkDexCoverage.COMPLETE
        pass1.parsedDexCount > 0 -> SdkDexCoverage.PARTIAL
        else -> SdkDexCoverage.UNREADABLE
    }
    if (includeCallers && pass1.parsedDexCount > 0) {
        scanner.verifyPending(apks, pass1.totalBytes, skippedEntries, context)
    }
    scanner.finalizeFacts()
    return facts
}

private fun forEachDex(
    apks: List<File>,
    pass: Int,
    maxDexBytes: Int,
    maxTotalBytes: Long,
    skippedEntries: Set<DexEntryKey>,
    recordSkip: (DexEntryKey, SdkDexIssue) -> Unit,
    context: CoroutineContext,
    onDexOpen: (pass: Int, apk: File, dexEntry: String) -> Unit,
    onDex: (dex: DexBackedDexFile, apk: File, entryName: String) -> Unit,
): DexPassStats {
    var totalBytes = 0L
    var remaining = maxTotalBytes
    var entries = MAX_ENTRIES
    var parsedDexCount = 0
    var skippedDexCount = 0
    for ((apkIndex, apk) in apks.withIndex()) {
        context.ensureActive()
        ZipFile(apk).use { zip ->
            entries -= zip.size()
            if (entries < 0) throw IOException("Too many APK entries")
            val seen = mutableSetOf<String>()
            for (entry in zip.entries()) {
                context.ensureActive()
                val entryName = entry.name
                if (!dexEntry.matches(entryName)) continue
                val key = DexEntryKey(apkIndex, entryName)
                if (!seen.add(entryName)) {
                    recordSkip(key, SdkDexIssue.DUPLICATE_ENTRY)
                    skippedDexCount++
                    continue
                }
                if (pass > 0 && key in skippedEntries) {
                    continue
                }
                val size = entry.size
                if (size <= 0L) {
                    recordSkip(key, SdkDexIssue.MALFORMED_ENTRY)
                    skippedDexCount++
                    continue
                }
                if (size > maxDexBytes.toLong()) {
                    recordSkip(key, SdkDexIssue.OVERSIZED_ENTRY)
                    skippedDexCount++
                    Timber.d("Skipping oversized DEX entry %s/%s (%d bytes > %d)", apk.name, entryName, size, maxDexBytes)
                    continue
                }
                if (size > remaining) {
                    recordSkip(key, SdkDexIssue.TOTAL_BYTE_BUDGET_EXCEEDED)
                    skippedDexCount++
                    Timber.d("Skipping DEX entry %s/%s exceeding total byte budget", apk.name, entryName)
                    continue
                }
                // Charge declared bytes before allocation/decompression so repeated malformed entries
                // cannot bypass the aggregate byte budget.
                remaining -= size
                val parsed = try {
                    val bytes = ByteArray(size.toInt())
                    DataInputStream(zip.getInputStream(entry)).use { input ->
                        input.readFully(bytes)
                        if (input.read() != -1) {
                            throw MalformedDexEntryException("Unexpected DEX size for $entryName")
                        }
                    }
                    onDexOpen(pass, apk, entryName)
                    onDex(DexBackedDexFile(null, bytes), apk, entryName)
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: MalformedDexEntryException) {
                    Timber.w(e, "Skipping malformed DEX entry %s/%s", apk.name, entryName)
                    recordSkip(key, SdkDexIssue.MALFORMED_ENTRY)
                    skippedDexCount++
                    false
                } catch (e: EOFException) {
                    Timber.w(e, "Skipping truncated DEX entry %s/%s", apk.name, entryName)
                    recordSkip(key, SdkDexIssue.MALFORMED_ENTRY)
                    skippedDexCount++
                    false
                } catch (e: ZipException) {
                    Timber.w(e, "Skipping corrupt ZIP DEX entry %s/%s", apk.name, entryName)
                    recordSkip(key, SdkDexIssue.MALFORMED_ENTRY)
                    skippedDexCount++
                    false
                } catch (e: IOException) {
                    Timber.w(e, "Skipping transiently unreadable DEX entry %s/%s", apk.name, entryName)
                    recordSkip(key, SdkDexIssue.TRANSIENT_IO_ERROR)
                    skippedDexCount++
                    false
                } catch (e: RuntimeException) {
                    Timber.w(e, "Skipping malformed DEX entry %s/%s", apk.name, entryName)
                    recordSkip(key, SdkDexIssue.MALFORMED_ENTRY)
                    skippedDexCount++
                    false
                }
                if (parsed) {
                    totalBytes += size
                    parsedDexCount++
                }
            }
        }
    }
    return DexPassStats(
        totalBytes = totalBytes,
        parsedDexCount = parsedDexCount,
        skippedDexCount = skippedDexCount,
    )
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

private data class StagedVerificationHeader(
    val type: String,
    val superclass: String?,
    val isInterface: Boolean,
)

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

    /**
     * Performs a zero-mutation structural pre-validation of all DEX structures that [inspect]
     * reads before mutating any scanner or [SdkFacts] state. Any malformed class/method/bytecode
     * entry aborts during pre-validation with zero residue and zero extra heap staging.
     */
    fun inspectIsolated(dex: DexBackedDexFile, apk: String, name: String, context: CoroutineContext) {
        val hasSdkType = dex.typeSection.any { it in owners || it in index }
        if (!hasSdkType && !includeCallers) return
        val referencesSdk = includeCallers && hasSdkType &&
            dex.methodSection.any { it.definingClass in owners && it.descriptor() in index }
        validateDexReadable(dex, referencesSdk, context)
        for (cls in dex.classes) {
            context.ensureActive()
            inspectClass(cls, apk, name, referencesSdk, context)
        }
    }

    private fun validateDexReadable(
        dex: DexBackedDexFile,
        referencesSdk: Boolean,
        context: CoroutineContext,
    ) {
        for (cls in dex.classes) {
            context.ensureActive()
            val type = cls.type
            val accessFlags = cls.accessFlags
            cls.superclass
            val isSdkClass = type in index || type in owners
            if (isSdkClass && (type in owners || (includeCallers && type in providers)) && AccessFlags.PUBLIC.isSet(accessFlags)) {
                for (method in cls.methods) {
                    method.definingClass
                    method.accessFlags
                    method.name
                    method.parameterTypes.forEach { it.length }
                    method.returnType.length
                }
            }
            if (referencesSdk) {
                cls.interfaces.forEach { it.length }
                for (method in cls.methods) {
                    context.ensureActive()
                    val body = method.implementation ?: continue
                    var instructions = 0
                    for (instruction in body.instructions) {
                        if (++instructions % 256 == 0) context.ensureActive()
                        when (instruction.opcode) {
                            Opcode.INVOKE_STATIC, Opcode.INVOKE_STATIC_RANGE,
                            Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_VIRTUAL_RANGE,
                            Opcode.INVOKE_INTERFACE, Opcode.INVOKE_INTERFACE_RANGE,
                            Opcode.INVOKE_SUPER, Opcode.INVOKE_SUPER_RANGE,
                            -> {
                                val target = (instruction as ReferenceInstruction).reference as MethodReference
                                target.definingClass
                                target.name
                                target.parameterTypes.forEach { it.length }
                                target.returnType.length
                                method.definingClass
                                method.name
                                method.parameterTypes.forEach { it.length }
                                method.returnType.length
                            }

                            else -> Unit
                        }
                    }
                }
            }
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

    fun verifyPending(
        apks: List<File>,
        pass1Bytes: Long,
        skippedEntries: MutableSet<DexEntryKey>,
        context: CoroutineContext,
    ) {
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
            val roundStats = forEachDex(
                apks = apks,
                pass = round,
                maxDexBytes = options.maxDexBytes,
                maxTotalBytes = minOf(options.maxTotalBytes, remainingBudget),
                skippedEntries = skippedEntries,
                recordSkip = { key, issue ->
                    skippedEntries.add(key)
                    facts.dexIssues.add(issue)
                    if (facts.dexCoverage == SdkDexCoverage.COMPLETE) {
                        facts.dexCoverage = SdkDexCoverage.PARTIAL
                    }
                },
                context = context,
                onDexOpen = options.onDexOpen,
            ) { dex, _, _ ->
                verifyDexHeadersIsolated(dex, targets, context)
            }
            verificationBytesUsed += roundStats.totalBytes
            if (roundStats.skippedDexCount > 0) {
                // Keep targets unverified when a verification pass skipped an entry so callers/providers fail closed.
                break
            }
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

    private fun verifyDexHeadersIsolated(
        dex: DexBackedDexFile,
        targets: Set<String>,
        context: CoroutineContext,
    ) {
        val staged = ArrayList<StagedVerificationHeader>()
        for (cls in dex.classes) {
            context.ensureActive()
            val type = cls.type
            if (type !in targets) continue
            staged.add(
                StagedVerificationHeader(
                    type = type,
                    superclass = cls.superclass,
                    isInterface = AccessFlags.INTERFACE.isSet(cls.accessFlags),
                ),
            )
        }
        for (header in staged) {
            val tracked = trackedDefinitions[header.type] ?: continue
            tracked.recordDefinition()
            if (tracked.isDuplicate) {
                tracked.resolved = false
                tracked.superclass = null
                tracked.isInterface = false
            } else if (tracked.needAncestry) {
                tracked.superclass = header.superclass
                tracked.isInterface = header.isInterface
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
