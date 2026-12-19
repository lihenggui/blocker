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

private const val MAX_CALLERS = 4096
private const val MAX_CALLER_LENGTH = 2048
private const val MAX_CALLERS_PER_METHOD = 128
private const val MAX_TRUNCATED_SOURCES_PER_TARGET = 128
private const val WITNESS_ENTRY_OVERHEAD_BYTES = 64L

private class TruncatedSources {
    val witnesses: MutableSet<String> = mutableSetOf()
    var witnessBytes: Long = 0L
    var overflowed: Boolean = false
}

/**
 * Buffers bounded caller sites and truncated-source witnesses for [DexScanner],
 * compacting known duplicates, allowing uncontested callers to displace provisional
 * candidates, and failing closed into [SdkFacts.unverifiedSignals] on unverified overflow.
 */
internal class SdkCallerLedger(
    private val facts: SdkFacts,
    private val options: SdkScanOptions,
    private val isKnownDuplicate: (String) -> Boolean,
    private val isUnverified: (String) -> Boolean,
    private val isExcluded: (String) -> Boolean,
    private val isCurrentClassProvisional: (String) -> Boolean,
    private val registerCurrentClass: (String) -> TrackedClass,
    private val lookupTracked: (String) -> TrackedClass?,
    private val releaseIfUnreferenced: (TrackedClass) -> Unit,
) {
    private val truncatedSources = mutableMapOf<SdkMethod, TruncatedSources>()
    private var callerCount = 0
    private var truncatedSourceBytes = 0L
    private var hasKnownDuplicateCallers = false

    fun markKnownDuplicateCaller() {
        hasKnownDuplicateCallers = true
    }

    fun recordCall(key: SdkMethod, site: SdkCaller, callerType: String) {
        val sites = facts.callers[key]
        if (sites?.contains(site) == true) return
        if (site.caller.length > MAX_CALLER_LENGTH || !tryRecordDisplayedCaller(key, site, callerType)) {
            facts.truncatedTargets.add(key)
            recordTruncatedSource(key, callerType, isCurrentClass = true)
        }
    }

    fun pruneAmbiguousTargets() {
        if (facts.ambiguousSdkTypes.isEmpty()) return
        val callerIterator = facts.callers.entries.iterator()
        while (callerIterator.hasNext()) {
            val (target, sites) = callerIterator.next()
            if (target.descriptor.substringBefore("->") in facts.ambiguousSdkTypes) {
                for (site in sites) {
                    val owner = site.caller.substringBefore("->")
                    releaseCallerRef(owner)
                }
                callerCount -= sites.size
                callerIterator.remove()
            }
        }
        val truncatedIterator = facts.truncatedTargets.iterator()
        while (truncatedIterator.hasNext()) {
            val target = truncatedIterator.next()
            if (target.descriptor.substringBefore("->") in facts.ambiguousSdkTypes) {
                truncatedIterator.remove()
                truncatedSources.remove(target)?.let { sources ->
                    for (witness in sources.witnesses) {
                        releaseWitnessRef(witness, sources)
                    }
                }
            }
        }
    }

    fun finalizeCallersAndTruncated() {
        val potentiallyUnverified = hashSetOf<SdkMethod>()
        if (facts.callers.isNotEmpty()) {
            val iterator = facts.callers.entries.iterator()
            while (iterator.hasNext()) {
                val (target, sites) = iterator.next()
                if (target.descriptor.substringBefore("->") in facts.ambiguousSdkTypes) {
                    iterator.remove()
                } else {
                    sites.removeAll { site ->
                        val owner = site.caller.substringBefore("->")
                        if (isUnverified(owner)) potentiallyUnverified.add(target)
                        isExcluded(owner)
                    }
                    if (sites.isEmpty()) iterator.remove()
                }
            }
        }
        if (facts.truncatedTargets.isNotEmpty()) {
            facts.truncatedTargets.removeAll { target ->
                if (target.descriptor.substringBefore("->") in facts.ambiguousSdkTypes) return@removeAll true
                val sources = truncatedSources[target] ?: return@removeAll facts.callers[target].isNullOrEmpty()
                sources.witnesses.removeAll { witness ->
                    if (isUnverified(witness)) potentiallyUnverified.add(target)
                    isExcluded(witness)
                }
                if (sources.overflowed) {
                    potentiallyUnverified.add(target)
                    sources.witnesses.isEmpty() && facts.callers[target].isNullOrEmpty()
                } else {
                    sources.witnesses.isEmpty()
                }
            }
        }
        for (target in potentiallyUnverified) {
            if (target.descriptor.substringBefore("->") in facts.ambiguousSdkTypes) continue
            if (facts.callers[target].isNullOrEmpty() && target !in facts.truncatedTargets) {
                facts.unverifiedSignals.add(target.toSignal())
            }
        }
    }

    private fun tryRecordDisplayedCaller(key: SdkMethod, site: SdkCaller, callerType: String): Boolean {
        val sites = facts.callers[key]
        val methodFull = (sites?.size ?: 0) >= MAX_CALLERS_PER_METHOD
        val globalFull = callerCount >= MAX_CALLERS
        if (methodFull || globalFull) {
            if (hasKnownDuplicateCallers) {
                compactKnownDuplicateCallers(if (methodFull) key else null)
            }
            val currentSites = facts.callers[key]
            val stillMethodFull = (currentSites?.size ?: 0) >= MAX_CALLERS_PER_METHOD
            val stillGlobalFull = callerCount >= MAX_CALLERS
            if (stillMethodFull || stillGlobalFull) {
                if (isCurrentClassProvisional(callerType)) return false
                val evicted = if (stillMethodFull && currentSites != null) {
                    evictProvisionalCaller(key, currentSites)
                } else {
                    evictAnyProvisionalCaller()
                }
                if (!evicted) return false
            }
        }
        val tracked = registerCurrentClass(callerType)
        facts.callers.getOrPut(key) { mutableSetOf() }.add(site)
        tracked.callerRefs++
        callerCount++
        return true
    }

    private fun compactKnownDuplicateCallers(targetKey: SdkMethod?) {
        if (targetKey != null) {
            val sites = facts.callers[targetKey]
            if (sites != null) {
                callerCount -= pruneKnownDuplicateSites(sites)
                if (sites.isEmpty()) facts.callers.remove(targetKey)
            }
            if (callerCount < MAX_CALLERS) return
        }
        val iterator = facts.callers.entries.iterator()
        while (iterator.hasNext()) {
            val (_, sites) = iterator.next()
            callerCount -= pruneKnownDuplicateSites(sites)
            if (sites.isEmpty()) iterator.remove()
        }
        hasKnownDuplicateCallers = false
    }

    private fun pruneKnownDuplicateSites(sites: MutableSet<SdkCaller>): Int {
        var removed = 0
        val iterator = sites.iterator()
        while (iterator.hasNext()) {
            val owner = iterator.next().caller.substringBefore("->")
            if (isKnownDuplicate(owner)) {
                iterator.remove()
                releaseCallerRef(owner)
                removed++
            }
        }
        return removed
    }

    private fun evictProvisionalCaller(key: SdkMethod, sites: MutableSet<SdkCaller>): Boolean {
        val iterator = sites.iterator()
        while (iterator.hasNext()) {
            val owner = iterator.next().caller.substringBefore("->")
            if (isUnverified(owner)) {
                iterator.remove()
                callerCount--
                if (sites.isEmpty()) facts.callers.remove(key)
                val tracked = lookupTracked(owner)
                if (tracked != null && tracked.callerRefs > 0) tracked.callerRefs--
                facts.truncatedTargets.add(key)
                recordTruncatedSource(key, owner, isCurrentClass = false)
                if (tracked != null) releaseIfUnreferenced(tracked)
                return true
            }
        }
        return false
    }

    private fun evictAnyProvisionalCaller(): Boolean {
        for ((key, sites) in facts.callers) {
            if (evictProvisionalCaller(key, sites)) return true
        }
        return false
    }

    private fun recordTruncatedSource(target: SdkMethod, callerType: String, isCurrentClass: Boolean) {
        val sources = truncatedSources.getOrPut(target) { TruncatedSources() }
        if (callerType in sources.witnesses) return
        val stringBytes = callerType.length.toLong() * Char.SIZE_BYTES
        val perTargetCost = WITNESS_ENTRY_OVERHEAD_BYTES + stringBytes
        if (perTargetCost > options.maxTruncatedSourceBytesPerTarget || perTargetCost > options.maxTruncatedSourceBytes) {
            sources.overflowed = true
            return
        }
        val existingTracked = lookupTracked(callerType)
        val canDisplaceProvisional = isCurrentClass && !isCurrentClassProvisional(callerType)
        if (!ensureWitnessCapacity(sources, perTargetCost, existingTracked, stringBytes, canDisplaceProvisional)) {
            sources.overflowed = true
            return
        }
        val tracked = if (isCurrentClass) registerCurrentClass(callerType) else existingTracked ?: return
        val globalCost = WITNESS_ENTRY_OVERHEAD_BYTES + if (tracked.witnessStringCharged) 0L else stringBytes
        if (truncatedSourceBytes + globalCost > options.maxTruncatedSourceBytes) {
            releaseIfUnreferenced(tracked)
            sources.overflowed = true
            return
        }
        sources.witnesses.add(tracked.type)
        tracked.witnessRefs++
        if (!tracked.witnessStringCharged) {
            tracked.witnessStringCharged = true
        }
        sources.witnessBytes += perTargetCost
        truncatedSourceBytes += globalCost
    }

    private fun ensureWitnessCapacity(
        sources: TruncatedSources,
        perTargetCost: Long,
        existingTracked: TrackedClass?,
        stringBytes: Long,
        canDisplaceProvisional: Boolean,
    ): Boolean {
        fun fits(): Boolean {
            val globalCost = WITNESS_ENTRY_OVERHEAD_BYTES +
                if (existingTracked?.witnessStringCharged == true) 0L else stringBytes
            return sources.witnesses.size < MAX_TRUNCATED_SOURCES_PER_TARGET &&
                sources.witnessBytes + perTargetCost <= options.maxTruncatedSourceBytesPerTarget &&
                truncatedSourceBytes + globalCost <= options.maxTruncatedSourceBytes
        }
        if (fits()) return true
        pruneKnownDuplicateWitnesses(sources)
        if (fits()) return true
        if (truncatedSourceBytes + WITNESS_ENTRY_OVERHEAD_BYTES + stringBytes > options.maxTruncatedSourceBytes) {
            pruneAllKnownDuplicateWitnesses()
            if (fits()) return true
        }
        if (!canDisplaceProvisional) return false
        while (!fits()) {
            val evicted = evictProvisionalWitness(sources) ||
                (
                    sources.witnesses.size < MAX_TRUNCATED_SOURCES_PER_TARGET &&
                        sources.witnessBytes + perTargetCost <= options.maxTruncatedSourceBytesPerTarget &&
                        evictAnyProvisionalWitness()
                    )
            if (!evicted) return false
        }
        return true
    }

    private fun evictAnyProvisionalWitness(): Boolean {
        for (other in truncatedSources.values) {
            if (evictProvisionalWitness(other)) return true
        }
        return false
    }

    private fun pruneAllKnownDuplicateWitnesses() {
        for (sources in truncatedSources.values) {
            pruneKnownDuplicateWitnesses(sources)
        }
    }

    private fun pruneKnownDuplicateWitnesses(sources: TruncatedSources) {
        val iterator = sources.witnesses.iterator()
        while (iterator.hasNext()) {
            val witness = iterator.next()
            if (isKnownDuplicate(witness)) {
                iterator.remove()
                releaseWitnessRef(witness, sources)
            }
        }
    }

    private fun evictProvisionalWitness(sources: TruncatedSources): Boolean {
        val iterator = sources.witnesses.iterator()
        while (iterator.hasNext()) {
            val witness = iterator.next()
            if (isUnverified(witness)) {
                iterator.remove()
                releaseWitnessRef(witness, sources)
                sources.overflowed = true
                return true
            }
        }
        return false
    }

    private fun releaseCallerRef(owner: String) {
        val tracked = lookupTracked(owner) ?: return
        if (tracked.callerRefs > 0) tracked.callerRefs--
        releaseIfUnreferenced(tracked)
    }

    private fun releaseWitnessRef(witness: String, sources: TruncatedSources) {
        val stringBytes = witness.length.toLong() * Char.SIZE_BYTES
        sources.witnessBytes = (sources.witnessBytes - (WITNESS_ENTRY_OVERHEAD_BYTES + stringBytes)).coerceAtLeast(0L)
        truncatedSourceBytes = (truncatedSourceBytes - WITNESS_ENTRY_OVERHEAD_BYTES).coerceAtLeast(0L)
        val tracked = lookupTracked(witness) ?: return
        if (tracked.witnessRefs > 0) tracked.witnessRefs--
        if (tracked.witnessRefs == 0 && tracked.witnessStringCharged) {
            tracked.witnessStringCharged = false
            truncatedSourceBytes = (truncatedSourceBytes - stringBytes).coerceAtLeast(0L)
        }
        releaseIfUnreferenced(tracked)
    }
}

private fun SdkMethod.toSignal(): String = if (dispatch == SdkDispatch.STATIC) {
    "method:$descriptor"
} else {
    "instance:$descriptor"
}
