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

package com.merxury.blocker.core.data.sdkhook

import com.merxury.blocker.core.model.sdk.SdkDexCoverage
import com.merxury.blocker.core.model.sdk.SdkEntryPoint
import com.merxury.blocker.core.model.sdk.SdkEvidence
import com.merxury.blocker.core.model.sdk.SdkHookEligibility
import com.merxury.blocker.core.model.sdk.SdkHookTargetGroup
import com.merxury.blocker.core.model.sdk.SdkHookTargetMode
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.sdkhook.contract.ParsedEntryPoint
import com.merxury.blocker.core.sdkhook.contract.parseHookableEntryPoint

/**
 * Evaluates whether [match] satisfies the SDK initialization hook contract.
 *
 * 1. Verified path (`EXACT_ALL`): a [SdkEvidence.CODE] match from a [SdkDexCoverage.COMPLETE] scan
 *    with readable startup metadata, where every observed startup entry point is concrete and
 *    accepted by [parseHookableEntryPoint], and at least one concrete hookable entry point is
 *    present across observed and defined startup paths.
 * 2. Runtime-candidate path (`ANY_PRESENT`): an [SdkEvidence.EXCLUSIVE_MANIFEST] match, a
 *    [SdkEvidence.CODE] match from a partial/unreadable DEX scan, or a [SdkEvidence.CODE] match
 *    whose implementation methods are absent from visible DEX — derived solely from safe
 *    `method:`/`instance:` catalog declarations and exclusive manifest-runnable `component:provider:`
 *    entries (never generic `initializer:` entries, never shared components).
 */
fun evaluateSdkHookEligibility(match: SdkMatch): SdkHookEligibility {
    if (match.evidence == SdkEvidence.CODE &&
        match.dexCoverage == SdkDexCoverage.COMPLETE &&
        !match.startupMetadataReadable
    ) {
        return SdkHookEligibility.MetadataIncomplete
    }

    val observedEntries = mutableListOf<String>()
    for (init in match.initialization) {
        if (!init.concrete) return SdkHookEligibility.Unsupported
        val canonical = init.entryPoint.toCanonicalEntryPoint()
        if (parseHookableEntryPoint(canonical) == null) {
            return SdkHookEligibility.Unsupported
        }
        observedEntries += canonical
    }

    if (match.evidence == SdkEvidence.CODE &&
        match.dexCoverage == SdkDexCoverage.COMPLETE &&
        match.startupMetadataReadable
    ) {
        val verifiedEntries = observedEntries.toMutableList()
        for (init in match.definedInitialization) {
            if (!init.concrete) continue
            val canonical = init.entryPoint.toCanonicalEntryPoint()
            if (parseHookableEntryPoint(canonical) != null) {
                verifiedEntries += canonical
            }
        }
        if (verifiedEntries.isNotEmpty()) {
            return SdkHookEligibility.Supported(
                groups = listOf(
                    SdkHookTargetGroup(
                        mode = SdkHookTargetMode.EXACT_ALL,
                        entryPoints = verifiedEntries.distinct().sorted(),
                    ),
                ),
                verified = true,
            )
        }
        if (match.definedInitialization.isNotEmpty()) {
            return SdkHookEligibility.Unsupported
        }
    }

    val candidates = deriveCandidateEntries(match)
    if (candidates.isNotEmpty()) {
        return SdkHookEligibility.Supported(
            groups = listOf(
                SdkHookTargetGroup(
                    mode = SdkHookTargetMode.ANY_PRESENT,
                    entryPoints = candidates,
                ),
            ),
            verified = false,
        )
    }

    return if (!match.metadataReadable) {
        SdkHookEligibility.MetadataIncomplete
    } else {
        SdkHookEligibility.Unsupported
    }
}

private fun deriveCandidateEntries(match: SdkMatch): List<String> {
    val exclusiveComponents = match.rule.components.toHashSet()
    val candidates = linkedSetOf<String>()
    for (clause in match.rule.match) {
        for (spec in clause.initialization) {
            val raw = spec.entryPoint
            when (parseHookableEntryPoint(raw)) {
                is ParsedEntryPoint.Method -> candidates += raw

                is ParsedEntryPoint.Provider -> {
                    if (raw in exclusiveComponents && raw in match.runnableAutomaticProviders) {
                        candidates += raw
                    }
                }

                is ParsedEntryPoint.Initializer,
                null,
                -> Unit
            }
        }
    }
    return candidates.sorted()
}

internal fun SdkEntryPoint.toCanonicalEntryPoint(): String = when (this) {
    is SdkEntryPoint.StaticMethod -> "method:$descriptor"
    is SdkEntryPoint.InstanceMethod -> "instance:$descriptor"
    is SdkEntryPoint.Provider -> "component:provider:$className"
    is SdkEntryPoint.Initializer -> "initializer:$className"
}
