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
import com.merxury.blocker.core.model.sdk.SdkEntryPoint
import com.merxury.blocker.core.model.sdk.SdkInitSpec
import com.merxury.blocker.core.model.sdk.SdkInitialization
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkStartup
import com.merxury.blocker.core.model.sdk.SdkVariant

/** Matches SDKs from DEX evidence and falls back to globally exclusive manifest components. */
internal class SdkCodeMatches(
    private val index: SdkRuleIndex,
    private val evidence: SdkFacts,
    private val includeStartup: Boolean = true,
) {
    private class Identity(
        val position: Int,
        val rule: SdkRule,
        val variants: Map<String, SdkVariant>,
        evidence: SdkFacts,
    ) {
        val entries = variants.values.flatMap { it.initialization }
        val automatic = entries.filter { it.hasAutomaticClass(evidence) }.map { it.entryPoint }
    }

    private val identities = index.candidatesIndexed(evidence.present).mapNotNull { (position, rule) ->
        val variants = rule.variants.filterValues { evidence.present.containsAll(it.allOf) }
        if (variants.isEmpty()) null else Identity(position, rule, variants, evidence)
    }
    val manifestTargets = SdkManifestRequest(
        components = identities.flatMapTo(mutableSetOf()) { it.rule.components + it.rule.sharedComponents },
        automatic = if (includeStartup) identities.flatMapTo(mutableSetOf()) { it.automatic } else emptySet(),
        fallbackLookup = index.hasExclusiveComponents,
    )

    fun resolve(
        app: AppKey,
        manifest: SdkManifest,
        apkSetRevision: String? = null,
        recognitionRevision: String? = null,
    ): List<SdkMatch> {
        val matchedIds = hashSetOf<String>()
        val results = mutableListOf<IndexedValue<SdkMatch>>()
        for (identity in identities) {
            matchedIds.add(identity.rule.id)
            val methods = if (includeStartup) {
                buildSet {
                    identity.variants.values.forEach { addAll(it.allOf) }
                    identity.entries.forEach { add(it.entryPoint) }
                }.mapNotNull(evidence.methods::get)
            } else {
                emptyList()
            }
            val match = SdkMatch(
                app = app,
                rule = identity.rule,
                initialization = identity.variants.mapValues { (_, variant) ->
                    if (includeStartup) variant.initialization.mapNotNull { observed(it, manifest) } else emptyList()
                },
                metadataReadable = identity.rule.components.none { it in manifest.unreadable } &&
                    identity.rule.sharedComponents.none { it in manifest.unreadable } &&
                    (!includeStartup || identity.automatic.none { it in manifest.unreadable }),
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
        if (manifest.allDeclared.isNotEmpty()) {
            for ((position, rule) in index.manifestCandidatesIndexed(manifest.allDeclared)) {
                if (!matchedIds.add(rule.id)) continue
                val match = SdkMatch(
                    app = app,
                    rule = rule,
                    initialization = emptyMap(),
                    metadataReadable = true,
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
        return SdkInitialization(spec.route, entry)
    }
}

private fun SdkInitSpec.hasAutomaticClass(evidence: SdkFacts) = route == SdkStartup.AUTOMATIC && "class:" + entryPoint.substringAfterLast(':') in evidence.present
