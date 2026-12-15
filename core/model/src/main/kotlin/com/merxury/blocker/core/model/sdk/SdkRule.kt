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

/** Catalog declarations used to identify an SDK in an installed app. */
@Serializable
data class SdkRule(
    val id: String,
    val name: String,
    val category: String,
    val v2RuleId: Int? = null,
    val variants: Map<String, SdkVariant>,
    val components: List<String> = emptyList(),
    val sharedComponents: List<String> = emptyList(),
    val capabilities: List<SdkCapabilityCondition> = emptyList(),
)

/** Static class evidence for an SDK-level capability. Presence does not prove execution or authorize control. */
@Serializable
data class SdkCapabilityCondition(
    val kind: SdkCapabilityKind,
    val allOf: List<String>,
)

@Serializable
enum class SdkCapabilityKind {
    @SerialName("ads")
    ADS,

    @SerialName("tracking")
    TRACKING,
}

@Serializable
data class SdkVariant(
    val allOf: List<String>,
    val initialization: List<SdkInitSpec> = emptyList(),
)

/** A startup path declared by the library. The host app may omit it. */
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

/** An SDK identified in an app. Several versions can match the same declarations. */
data class SdkMatch(
    val app: AppKey,
    val rule: SdkRule,
    /** Startup paths by matching variant. An empty list means the scan found no path for that variant. */
    val initialization: Map<String, List<SdkInitialization>>,
    /** False when some component or startup information could not be read. */
    val metadataReadable: Boolean,
    val callers: List<SdkCaller>,
    val callersTruncated: Boolean,
    /** Identifies the installed APK set. Null if the signing information was unavailable. */
    val apkSetRevision: String?,
    /** Identifies the scanner and catalog used for this match. Null for a stale catalog. */
    val recognitionRevision: String?,
    val components: List<SdkComponent> = emptyList(),
    /** Manifest components that multiple SDKs can supply. Their presence cannot establish ownership. */
    val sharedComponents: List<SdkComponent> = emptyList(),
    /** SDK-level static capabilities whose class markers are present in the installed APKs. Does not prove execution or authorize control. */
    val capabilities: Set<SdkCapabilityKind> = emptySet(),
) {
    val sdkId: String get() = rule.id

    val variants: Set<String> get() = initialization.keys
}

/** An enabled manifest path or an observed call site. Neither proves execution. */
data class SdkInitialization(val route: SdkStartup, val entryPoint: SdkEntryPoint)

sealed interface SdkEntryPoint {
    data class StaticMethod(val descriptor: String) : SdkEntryPoint
    data class InstanceMethod(val descriptor: String) : SdkEntryPoint
    data class Initializer(val className: String) : SdkEntryPoint
    data class Provider(val className: String) : SdkEntryPoint
}

/** An SDK component declared by the installed app for the selected user. */
data class SdkComponent(val key: ComponentKey, val type: ComponentType)

data class SdkCaller(
    val apk: String,
    val dex: String,
    val caller: String,
    val target: String,
)
