// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.model.sdk

import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentKey
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Reviewed inventory data. No rule field can authorize a change to an installed app. */
@Serializable
data class SdkRule(
    val id: String,
    val name: String,
    val category: String,
    val v2RuleId: Int? = null,
    val variants: Map<String, SdkVariant>,
    val components: List<String> = emptyList(),
)

@Serializable
data class SdkVariant(
    val allOf: List<String>,
    val entryPoints: List<String> = emptyList(),
    val startup: List<SdkStartup> = emptyList(),
)

@Serializable
enum class SdkStartup {
    @SerialName("automatic")
    AUTOMATIC,

    @SerialName("explicit")
    EXPLICIT,

    @SerialName("deferred")
    DEFERRED,
}

/** Evidence for one module. Compatible variants are not a claim about a precise SDK release. */
data class SdkMatch(
    val app: AppKey,
    val rule: SdkRule,
    val variants: Set<String>,
    val callers: List<SdkCaller>,
    val callersTruncated: Boolean,
    /** Missing revisions allow display only. Both must match a fresh support check. */
    val apkSetRevision: String?,
    val recognitionRevision: String?,
    val components: List<SdkComponent> = emptyList(),
) {
    val sdkId: String get() = rule.id

    /** Keep each observed variant's own routes. Overlapping variants are never collapsed to a single action. */
    val initialization: Map<String, SdkInitialization>
        get() = variants.associateWith { key ->
            val variant = rule.variants.getValue(key)
            SdkInitialization(
                variant.startup.toSet(),
                variant.entryPoints.map { fact ->
                    when {
                        fact.startsWith("method:") -> SdkEntryPoint.StaticMethod(fact.substringAfter(':'))
                        fact.startsWith("initializer:") -> SdkEntryPoint.Initializer(fact.substringAfter(':'))
                        fact.startsWith("component:provider:") -> SdkEntryPoint.Provider(fact.substringAfterLast(':'))
                        else -> error("Unsupported verified declaration")
                    }
                },
            )
        }
}

data class SdkInitialization(val routes: Set<SdkStartup>, val entries: List<SdkEntryPoint>)

sealed interface SdkEntryPoint {
    data class StaticMethod(val descriptor: String) : SdkEntryPoint
    data class Initializer(val className: String) : SdkEntryPoint
    data class Provider(val className: String) : SdkEntryPoint
}

/** Only entries also present in this installation, keyed for the normal component repositories. */
data class SdkComponent(val key: ComponentKey, val type: ComponentType)

data class SdkCaller(
    val apk: String,
    val dex: String,
    val caller: String,
    val target: String,
)
