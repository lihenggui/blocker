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
    val initialization: List<SdkInitSpec> = emptyList(),
)

/** A route reviewed in the source library. A host may omit it. */
@Serializable
data class SdkInitSpec(
    val route: SdkStartup,
    val entryPoint: String,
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
    /** One key per matching variant. Values contain only statically observed routes in this installation. */
    val initialization: Map<String, List<SdkInitialization>>,
    /** False when some component or startup information could not be read. */
    val metadataReadable: Boolean,
    val callers: List<SdkCaller>,
    val callersTruncated: Boolean,
    /** Missing revisions allow display only. Both must match a fresh support check. */
    val apkSetRevision: String?,
    val recognitionRevision: String?,
    val components: List<SdkComponent> = emptyList(),
) {
    val sdkId: String get() = rule.id

    val variants: Set<String> get() = initialization.keys
}

/** An enabled manifest path or an observed static call site. Neither proves execution. */
data class SdkInitialization(val route: SdkStartup, val entryPoint: SdkEntryPoint)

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
