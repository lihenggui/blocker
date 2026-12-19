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

/** Localized display metadata for an unlinked SDK rule. */
@Serializable
data class SdkLocalizedText(
    val name: String? = null,
    val company: String? = null,
    val description: String? = null,
)

/** Catalog declarations used to identify an SDK product in an installed app. */
@Serializable
data class SdkRule(
    val id: String,
    val ruleId: Int? = null,
    val name: String? = null,
    val category: String? = null,
    val capabilities: List<String> = emptyList(),
    val icon: String? = null,
    val website: String? = null,
    val i18n: Map<String, SdkLocalizedText> = emptyMap(),
    val match: List<SdkMatchClause>,
    val components: List<String> = emptyList(),
    val sharedComponents: List<String> = emptyList(),
)

@Serializable
data class SdkMatchClause(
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

/** How the scanner established that an SDK is present in an installed app. */
enum class SdkEvidence {
    /** Matched one or more code-level recognition clauses in DEX. */
    CODE,

    /** Matched only via an exclusively owned AndroidManifest component (for example when DEX is obfuscated). */
    EXCLUSIVE_MANIFEST,
}

/** An SDK product identified in an app. */
data class SdkMatch(
    val app: AppKey,
    val rule: SdkRule,
    val evidence: SdkEvidence = SdkEvidence.CODE,
    /** Observed startup paths across matched recognition clauses. */
    val initialization: List<SdkInitialization>,
    /** Startup entry points present in the app's DEX or manifest, even without an external static caller. */
    val definedInitialization: List<SdkInitialization> = emptyList(),
    /** False when some component declarations could not be read. */
    val metadataReadable: Boolean,
    /** False when automatic startup metadata was not read or could not be read. */
    val startupMetadataReadable: Boolean = metadataReadable,
    val callers: List<SdkCaller>,
    val callersTruncated: Boolean,
    /** Identifies the installed APK set. Null if the signing information was unavailable. */
    val apkSetRevision: String?,
    /** Identifies the scanner and catalog used for this match. Null for a stale catalog. */
    val recognitionRevision: String?,
    val components: List<SdkComponent> = emptyList(),
    /** Manifest components that multiple SDKs can supply. Their presence cannot establish ownership. */
    val sharedComponents: List<SdkComponent> = emptyList(),
) {
    val sdkId: String get() = rule.id
}

/** An enabled manifest path or an observed call site. Neither proves execution. */
data class SdkInitialization(
    val route: SdkStartup,
    val entryPoint: SdkEntryPoint,
    /** True when the observed bytecode target satisfies the concrete Phase 4 hookability contract. */
    val concrete: Boolean = true,
)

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
