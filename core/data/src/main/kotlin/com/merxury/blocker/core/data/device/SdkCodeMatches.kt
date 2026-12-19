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

import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.sdk.SdkComponent
import com.merxury.blocker.core.model.sdk.SdkDexCoverage
import com.merxury.blocker.core.model.sdk.SdkEntryPoint
import com.merxury.blocker.core.model.sdk.SdkEvidence
import com.merxury.blocker.core.model.sdk.SdkInitSpec
import com.merxury.blocker.core.model.sdk.SdkInitialization
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.model.sdk.SdkMatchClause
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkStartup

/**
 * Matches DEX evidence against [index] and supplements with exclusive-component manifest fallback
 * for SDKs whose DEX classes were obfuscated or stripped.
 */
internal class SdkCodeMatches(
    private val index: SdkRuleIndex,
    private val evidence: SdkFacts,
    private val includeStartup: Boolean = true,
) {
    private class Identity(
        val position: Int,
        val rule: SdkRule,
        val clauses: List<SdkMatchClause>,
        evidence: SdkFacts,
    ) {
        val entries = clauses.flatMap { it.initialization }
        val automatic = entries.filter { it.hasAutomaticClass(evidence) }.map { it.entryPoint }
    }

    private val identities = index.candidatesIndexed(evidence.present).mapNotNull { (position, rule) ->
        val clauses = rule.match.filter { evidence.present.containsAll(it.allOf) }
        if (clauses.isEmpty()) null else Identity(position, rule, clauses, evidence)
    }
    val manifestTargets = SdkManifestRequest(
        components = identities.flatMapTo(mutableSetOf()) { it.rule.components + it.rule.sharedComponents },
        automatic = if (includeStartup) identities.flatMapTo(mutableSetOf()) { it.automatic } else emptySet(),
        fallbackLookup = index.hasExclusiveComponents,
        fallbackAutomaticProviders = if (includeStartup && index.hasExclusiveComponents) {
            index.exclusiveAutomaticProviders
        } else {
            emptySet()
        },
    )

    fun resolve(
        app: AppKey,
        manifest: SdkManifest,
        apkSetRevision: String? = null,
        recognitionRevision: String? = null,
    ): List<SdkMatch> {
        val matchedPositions = hashSetOf<Int>()
        val results = mutableListOf<IndexedValue<SdkMatch>>()
        for (identity in identities) {
            matchedPositions.add(identity.position)
            val methods = if (includeStartup) {
                buildSet {
                    identity.clauses.forEach { addAll(it.allOf) }
                    identity.entries.forEach { add(it.entryPoint) }
                }.mapNotNull(evidence.methods::get)
            } else {
                emptyList()
            }
            val observedInit = if (includeStartup) {
                identity.entries
                    .mapNotNull { observed(it, manifest) }
                    .distinct()
                    .sortedWith(compareBy({ it.route.ordinal }, { it.entryPoint.sortKey() }))
            } else {
                emptyList()
            }
            val definedInit = if (includeStartup) {
                identity.entries
                    .mapNotNull { defined(it, manifest) }
                    .distinct()
                    .sortedWith(compareBy({ it.route.ordinal }, { it.entryPoint.sortKey() }))
            } else {
                emptyList()
            }
            val componentsReadable = manifest.declarationsReadable &&
                identity.rule.components.none { it in manifest.unreadable } &&
                identity.rule.sharedComponents.none { it in manifest.unreadable }
            val hasUnverifiedOrAmbiguousStartup = identity.entries.any { spec ->
                spec.entryPoint.startupOwnerDescriptor() in evidence.ambiguousSdkTypes ||
                    spec.entryPoint in evidence.unverifiedSignals
            }
            val startupReadable = includeStartup &&
                evidence.dexCoverage == SdkDexCoverage.COMPLETE &&
                manifest.declarationsReadable &&
                !hasUnverifiedOrAmbiguousStartup &&
                identity.automatic.none { it in manifest.unreadable }
            val runnableProviders = if (includeStartup) {
                identity.rule.components.filterTo(LinkedHashSet()) { it in manifest.automatic }
            } else {
                emptySet()
            }
            val match = SdkMatch(
                app = app,
                rule = identity.rule,
                evidence = SdkEvidence.CODE,
                dexCoverage = evidence.dexCoverage,
                initialization = observedInit,
                definedInitialization = definedInit,
                runnableAutomaticProviders = runnableProviders,
                metadataReadable = componentsReadable,
                startupMetadataReadable = startupReadable,
                callers = methods.flatMap { evidence.callers[it].orEmpty() }
                    .sortedWith(compareBy({ it.caller }, { it.target }, { it.apk }, { it.dex })),
                callersTruncated = methods.any { it in evidence.truncatedTargets },
                apkSetRevision = apkSetRevision,
                recognitionRevision = recognitionRevision,
                components = identity.rule.components.declaredIn(app, manifest.components),
                sharedComponents = identity.rule.sharedComponents.declaredIn(app, manifest.components),
            )
            results.add(IndexedValue(identity.position, match))
        }
        if (index.hasExclusiveComponents && manifest.allDeclared.isNotEmpty()) {
            for (position in index.manifestCandidatePositions(manifest.allDeclared)) {
                if (!matchedPositions.add(position)) continue
                val rule = index.rules[position]
                val componentsReadable = manifest.declarationsReadable &&
                    rule.components.none { it in manifest.unreadable } &&
                    rule.sharedComponents.none { it in manifest.unreadable }
                val runnableProviders = if (includeStartup) {
                    rule.components.filterTo(LinkedHashSet()) { it in manifest.automatic }
                } else {
                    emptySet()
                }
                val match = SdkMatch(
                    app = app,
                    rule = rule,
                    evidence = SdkEvidence.EXCLUSIVE_MANIFEST,
                    dexCoverage = evidence.dexCoverage,
                    initialization = emptyList(),
                    runnableAutomaticProviders = runnableProviders,
                    metadataReadable = componentsReadable,
                    startupMetadataReadable = false,
                    callers = emptyList(),
                    callersTruncated = false,
                    apkSetRevision = apkSetRevision,
                    recognitionRevision = recognitionRevision,
                    components = rule.components.declaredIn(app, manifest.allDeclared),
                    sharedComponents = rule.sharedComponents.declaredIn(app, manifest.allDeclared),
                )
                results.add(IndexedValue(position, match))
            }
        }
        results.sortBy { it.index }
        return results.map { it.value }
    }

    private fun List<String>.declaredIn(app: AppKey, declared: Set<String>) = filter { it in declared }.map { fact ->
        val type = ComponentType.valueOf(fact.substringAfter(':').substringBefore(':').uppercase())
        val id = ComponentId(app.packageName, fact.substringAfterLast(':'))
        SdkComponent(ComponentKey(id, app.userId), type)
    }

    private fun observed(spec: SdkInitSpec, manifest: SdkManifest): SdkInitialization? {
        val target = spec.entryPoint
        val entry = if (spec.route == SdkStartup.AUTOMATIC) {
            val name = target.substringAfterLast(':')
            if (target !in manifest.automatic || !spec.hasAutomaticClass(evidence)) return null
            if (target.startsWith("initializer:")) SdkEntryPoint.Initializer(name) else SdkEntryPoint.Provider(name)
        } else {
            val method = evidence.methods[target] ?: return null
            // The scanner records the target even when it drops the caller details.
            if (method !in evidence.callers && method !in evidence.truncatedTargets) return null
            when (method.dispatch) {
                SdkDispatch.STATIC -> SdkEntryPoint.StaticMethod(method.descriptor)
                SdkDispatch.INTERFACE, SdkDispatch.VIRTUAL -> SdkEntryPoint.InstanceMethod(method.descriptor)
            }
        }
        return SdkInitialization(
            route = spec.route,
            entryPoint = entry,
            concrete = entry is SdkEntryPoint.Initializer || target in evidence.hookableSignals,
        )
    }

    private fun defined(spec: SdkInitSpec, manifest: SdkManifest): SdkInitialization? {
        val target = spec.entryPoint
        val entry = if (spec.route == SdkStartup.AUTOMATIC) {
            val name = target.substringAfterLast(':')
            if (!spec.hasAutomaticClass(evidence)) return null
            if (target.startsWith("initializer:")) {
                if (target !in manifest.automatic) return null
                SdkEntryPoint.Initializer(name)
            } else {
                if (target !in manifest.automatic && target !in manifest.allDeclared) return null
                SdkEntryPoint.Provider(name)
            }
        } else {
            val method = evidence.methods[target] ?: return null
            when (method.dispatch) {
                SdkDispatch.STATIC -> SdkEntryPoint.StaticMethod(method.descriptor)
                SdkDispatch.INTERFACE, SdkDispatch.VIRTUAL -> SdkEntryPoint.InstanceMethod(method.descriptor)
            }
        }
        return SdkInitialization(
            route = spec.route,
            entryPoint = entry,
            concrete = entry is SdkEntryPoint.Initializer || target in evidence.hookableSignals,
        )
    }
}

private fun SdkInitSpec.hasAutomaticClass(evidence: SdkFacts) = route == SdkStartup.AUTOMATIC && "class:" + entryPoint.substringAfterLast(':') in evidence.present

private fun String.startupOwnerDescriptor(): String = if (isMethodSignal()) {
    substringAfter(':').substringBefore("->")
} else {
    "L" + substringAfterLast(':').replace('.', '/') + ";"
}

private fun SdkEntryPoint.sortKey(): String = when (this) {
    is SdkEntryPoint.Initializer -> "0:$className"
    is SdkEntryPoint.Provider -> "1:$className"
    is SdkEntryPoint.StaticMethod -> "2:$descriptor"
    is SdkEntryPoint.InstanceMethod -> "3:$descriptor"
}
