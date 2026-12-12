// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.data.device

import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.sdk.SdkComponent
import com.merxury.blocker.core.model.sdk.SdkMatch

/** Group by stable module id. Only positive declarations in the complete APK set establish presence. */
internal fun SdkRuleIndex.match(
    app: AppKey,
    evidence: SdkFacts,
    apkSetRevision: String? = null,
    recognitionRevision: String? = null,
): List<SdkMatch> {
    val calls = evidence.callers.groupBy { it.target }
    return rules.mapNotNull { rule ->
        val matches = rule.variants.filterValues { evidence.present.containsAll(it.allOf) }
        if (matches.isEmpty()) return@mapNotNull null
        val methods = matches.values.asSequence().flatMap { it.allOf }.filter { it.startsWith("method:") }
            .map { it.substringAfter(':') }.toSet()
        val callers = methods.flatMap { calls[it].orEmpty() }
            .sortedWith(compareBy({ it.caller }, { it.target }, { it.apk }, { it.dex }))
        SdkMatch(
            app = app,
            rule = rule,
            variants = matches.keys,
            callers = callers,
            callersTruncated = methods.any { it in evidence.truncatedTargets },
            apkSetRevision = apkSetRevision,
            recognitionRevision = recognitionRevision,
            components = rule.components.filter { it in evidence.present }.map { fact ->
                val type = ComponentType.valueOf(fact.substringAfter(':').substringBefore(':').uppercase())
                val id = ComponentId(app.packageName, fact.substringAfterLast(':'))
                SdkComponent(ComponentKey(id, app.userId), type)
            },
        )
    }
}
