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

/** Only SDKs that match the app's code need a manifest lookup. */
internal class SdkCodeMatches(
    index: SdkRuleIndex,
    private val evidence: SdkFacts,
    private val includeStartup: Boolean = true,
) {
    private class Identity(val rule: SdkRule, val variants: Map<String, SdkVariant>, evidence: SdkFacts) {
        val entries = variants.values.flatMap { it.initialization }
        val automatic = entries.filter { it.hasAutomaticClass(evidence) }.map { it.entryPoint }
    }

    private val identities = index.candidates(evidence.present).mapNotNull { rule ->
        val variants = rule.variants.filterValues { evidence.present.containsAll(it.allOf) }
        if (variants.isEmpty()) null else Identity(rule, variants, evidence)
    }
    val manifestTargets = SdkManifestRequest(
        components = identities.flatMapTo(mutableSetOf()) { it.rule.components + it.rule.sharedComponents },
        automatic = if (includeStartup) identities.flatMapTo(mutableSetOf()) { it.automatic } else emptySet(),
    )

    fun resolve(
        app: AppKey,
        manifest: SdkManifest,
        apkSetRevision: String? = null,
        recognitionRevision: String? = null,
    ): List<SdkMatch> = identities.map { identity ->
        val methods = if (includeStartup) {
            buildSet {
                identity.variants.values.forEach { addAll(it.allOf) }
                identity.entries.forEach { add(it.entryPoint) }
            }.mapNotNull(evidence.methods::get)
        } else {
            emptyList()
        }
        SdkMatch(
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
            components = identity.rule.components.declaredIn(app, manifest),
            sharedComponents = identity.rule.sharedComponents.declaredIn(app, manifest),
        )
    }

    private fun List<String>.declaredIn(app: AppKey, manifest: SdkManifest) = filter { it in manifest.components }.map { fact ->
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
