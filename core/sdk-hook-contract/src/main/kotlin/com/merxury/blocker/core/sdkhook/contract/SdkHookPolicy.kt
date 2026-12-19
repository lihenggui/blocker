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

package com.merxury.blocker.core.sdkhook.contract

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

private const val NAME_PATTERN = "[A-Za-z_\$][A-Za-z0-9_\$]*"
private val packageNamePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
private val sdkIdPattern = Regex("[a-z0-9][a-z0-9._-]{0,127}")
private val classNamePattern = Regex("$NAME_PATTERN(?:\\.$NAME_PATTERN)++")
private val jvmClassDescriptorPattern = Regex("L($NAME_PATTERN(?:/$NAME_PATTERN)++);")
private val methodNamePattern = Regex(NAME_PATTERN)
private val singleTypePattern = Regex("\\[{0,255}(?:[BCDFIJSZ]|L$NAME_PATTERN(?:/$NAME_PATTERN)*+;)")
private val sha256Pattern = Regex("[0-9a-f]{64}")

private val forbiddenOwnerPrefixes = listOf(
    "android.",
    "androidx.",
    "com.android.",
    "dalvik.",
    "java.",
    "javax.",
    "kotlin.",
    "kotlinx.",
    "libcore.",
    "org.json.",
    "org.w3c.",
    "org.xml.",
    "sun.",
)

private const val STARTUP_PROVIDER_CLASS = "androidx.startup.InitializationProvider"

private val strictPolicyJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = false
    explicitNulls = false
}

/** Return-value strategy used when suppressing an SDK initialization entry point. */
enum class HookReturnStrategy {
    VOID,
    BOOLEAN_FALSE,
    RETURN_THIS,
    PROVIDER_FALSE,
    INITIALIZER_NULL,
}

/** Resolution semantics for one [HookTargetGroup] inside a [BlockedSdkPolicy]. */
@Serializable
enum class HookResolutionMode {
    /** Every entry point in the group must resolve and hook atomically before activating. */
    EXACT_ALL,

    /** Each independently validated entry point present at runtime is hooked without requiring all siblings. */
    ANY_PRESENT,
}

/** One logical group of canonical initialization entry points and its resolution mode. */
@Serializable
data class HookTargetGroup(
    val mode: HookResolutionMode,
    val entryPoints: List<String>,
)

/** Parsed representation of a catalog JVM method descriptor (`Lcom/foo/Bar;->init(I)V`). */
data class ParsedMethodDescriptor(
    val ownerClassName: String,
    val methodName: String,
    val parameterDescriptors: List<String>,
    val returnDescriptor: String,
)

/** Parsed representation of a hookable catalog entry-point string. */
sealed interface ParsedEntryPoint {
    val ownerClassName: String

    data class Method(val descriptor: ParsedMethodDescriptor, val isStatic: Boolean) : ParsedEntryPoint {
        override val ownerClassName: String get() = descriptor.ownerClassName
    }

    data class Provider(val className: String) : ParsedEntryPoint {
        override val ownerClassName: String get() = className
    }

    data class Initializer(val className: String) : ParsedEntryPoint {
        override val ownerClassName: String get() = className
    }
}

/** One blocked SDK product and its validated initialization target groups inside a target package. */
data class BlockedSdkPolicy(
    val sdkId: String,
    val groups: List<HookTargetGroup>,
) {
    val entryPoints: List<String>
        get() = groups.flatMap { it.entryPoints }

    fun requiresSchemaV2(): Boolean = groups.any { it.mode != HookResolutionMode.EXACT_ALL }

    companion object {
        fun exactAll(sdkId: String, entryPoints: List<String>): BlockedSdkPolicy = BlockedSdkPolicy(
            sdkId = sdkId,
            groups = listOf(HookTargetGroup(HookResolutionMode.EXACT_ALL, entryPoints)),
        )

        fun anyPresent(sdkId: String, entryPoints: List<String>): BlockedSdkPolicy = BlockedSdkPolicy(
            sdkId = sdkId,
            groups = listOf(HookTargetGroup(HookResolutionMode.ANY_PRESENT, entryPoints)),
        )
    }
}

/**
 * Complete derived execution policy published by Blocker to the Extension Pack for one target
 * package. An empty [blockedSdks] list explicitly clears execution hooks for [targetPackage].
 */
data class PackageHookPolicy(
    val schemaVersion: Int,
    val targetPackage: String,
    val targetApkIdentity: String,
    val policyRevision: String,
    val blockedSdks: List<BlockedSdkPolicy> = emptyList(),
) {
    fun requiresSchemaV2(): Boolean = blockedSdks.any { it.requiresSchemaV2() }
}

@Serializable
private data class WireBlockedSdkV1(
    val sdkId: String,
    val entryPoints: List<String>,
)

@Serializable
private data class WirePolicyV1(
    val schemaVersion: Int,
    val targetPackage: String,
    val targetApkIdentity: String,
    val policyRevision: String,
    val blockedSdks: List<WireBlockedSdkV1> = emptyList(),
)

@Serializable
private data class WireBlockedSdkV2(
    val sdkId: String,
    val groups: List<HookTargetGroup>,
)

@Serializable
private data class WirePolicyV2(
    val schemaVersion: Int,
    val targetPackage: String,
    val targetApkIdentity: String,
    val policyRevision: String,
    val blockedSdks: List<WireBlockedSdkV2> = emptyList(),
)

fun isValidPackageName(packageName: String): Boolean = packageName.length <= 255 && packageNamePattern.matches(packageName)

fun isValidSdkId(sdkId: String): Boolean = sdkIdPattern.matches(sdkId)

fun isValidSha256(value: String): Boolean = sha256Pattern.matches(value)

fun isAllowedSdkOwnerClass(className: String): Boolean {
    if (className.length > 384 || !classNamePattern.matches(className)) return false
    if (className == STARTUP_PROVIDER_CLASS) return false
    return forbiddenOwnerPrefixes.none { className.startsWith(it) }
}

/**
 * Parses a JVM method descriptor such as `Lcom/example/Sdk;->init(Landroid/content/Context;)V`.
 * Rejects constructors, `<clinit>`, malformed descriptors, and platform/framework owners.
 */
fun parseMethodDescriptor(descriptor: String): ParsedMethodDescriptor? {
    if (descriptor.length > SdkHookContract.MAX_ENTRY_POINT_LENGTH) return null
    val arrow = descriptor.indexOf("->")
    if (arrow <= 0) return null
    val ownerPart = descriptor.substring(0, arrow)
    val ownerMatch = jvmClassDescriptorPattern.matchEntire(ownerPart) ?: return null
    val ownerClassName = ownerMatch.groupValues[1].replace('/', '.')
    if (!isAllowedSdkOwnerClass(ownerClassName)) return null

    val memberPart = descriptor.substring(arrow + 2)
    val openParen = memberPart.indexOf('(')
    val closeParen = memberPart.indexOf(')')
    if (openParen <= 0 || closeParen <= openParen) return null
    val methodName = memberPart.substring(0, openParen)
    if (!methodNamePattern.matches(methodName)) return null

    val paramsRaw = memberPart.substring(openParen + 1, closeParen)
    val params = parseParameterList(paramsRaw) ?: return null

    val returnPart = memberPart.substring(closeParen + 1)
    if (returnPart != "V" && !singleTypePattern.matches(returnPart)) return null

    return ParsedMethodDescriptor(
        ownerClassName = ownerClassName,
        methodName = methodName,
        parameterDescriptors = params,
        returnDescriptor = returnPart,
    )
}

private fun parseParameterList(raw: String): List<String>? {
    if (raw.isEmpty()) return emptyList()
    val result = mutableListOf<String>()
    var cursor = 0
    while (cursor < raw.length) {
        val match = singleTypePattern.matchAt(raw, cursor) ?: return null
        result.add(match.value)
        cursor = match.range.last + 1
    }
    return result
}

/**
 * Return strategy for explicit/deferred method entry points.
 * Accepts JVM `void` (`V`, including Kotlin `Unit`), `boolean` (`Z`, returning `false`), and
 * fluent instance methods returning their own receiver class (`this`).
 */
fun methodReturnStrategy(
    descriptor: ParsedMethodDescriptor,
    isStatic: Boolean,
): HookReturnStrategy? = when {
    descriptor.returnDescriptor == "V" -> HookReturnStrategy.VOID

    descriptor.returnDescriptor == "Z" -> HookReturnStrategy.BOOLEAN_FALSE

    !isStatic && descriptor.returnDescriptor == "L${descriptor.ownerClassName.replace('.', '/')};" ->
        HookReturnStrategy.RETURN_THIS

    else -> null
}

/**
 * Parses a canonical hookable entry-point string.
 *
 * Accepts concrete `method:` / `instance:` entries returning `V` or `Z`, fluent `instance:` entries
 * returning their own receiver type, concrete `component:provider:` entries owned by non-platform
 * SDK `ContentProvider` subclasses, and concrete `initializer:` entries owned by non-platform
 * AndroidX Startup `Initializer` classes.
 */
fun parseHookableEntryPoint(raw: String): ParsedEntryPoint? {
    if (raw.length > SdkHookContract.MAX_ENTRY_POINT_LENGTH) return null
    return when {
        raw.startsWith("method:") -> parseMethodDescriptor(raw.removePrefix("method:"))
            ?.takeIf { methodReturnStrategy(it, isStatic = true) != null }
            ?.let { ParsedEntryPoint.Method(it, isStatic = true) }

        raw.startsWith("instance:") -> parseMethodDescriptor(raw.removePrefix("instance:"))
            ?.takeIf { methodReturnStrategy(it, isStatic = false) != null }
            ?.let { ParsedEntryPoint.Method(it, isStatic = false) }

        raw.startsWith("component:provider:") -> raw.removePrefix("component:provider:")
            .takeIf(::isAllowedSdkOwnerClass)
            ?.let(ParsedEntryPoint::Provider)

        raw.startsWith("initializer:") -> raw.removePrefix("initializer:")
            .takeIf(::isAllowedSdkOwnerClass)
            ?.let(ParsedEntryPoint::Initializer)

        else -> null
    }
}

/**
 * Computes the runtime-verifiable target identity shared by Blocker and the Extension Pack from
 * the target's Android [targetUid] (binding the policy to a specific Android profile and UID) and
 * its validated base + split [apkFiles].
 *
 * Returns `null` when [targetUid] is non-positive, [apkFiles] is empty or exceeds bounds, or any
 * APK record has a blank name, duplicate name, non-positive length, or non-positive modification
 * timestamp.
 */
fun computeRuntimeTargetIdentity(
    targetUid: Int,
    apkFiles: List<RuntimeApkFile>,
): String? {
    if (targetUid <= 0 || apkFiles.isEmpty() || apkFiles.size > 256) return null
    val seenNames = hashSetOf<String>()
    for (file in apkFiles) {
        if (file.name.isBlank() || file.length <= 0L || file.lastModified <= 0L) return null
        if (!seenNames.add(file.name)) return null
    }
    val normalized = apkFiles.sortedWith(
        compareBy<RuntimeApkFile>({ it.name }, { it.length }, { it.lastModified }),
    )
    val payload = normalized.joinToString("\n") { file ->
        "${file.name}:${file.length}:${file.lastModified}"
    }
    return SdkHookContract.sha256Hex("runtime-target/1\nuid=$targetUid\n$payload")
}

/**
 * Builds a canonically sorted, deterministic [PackageHookPolicy] with a derived
 * [PackageHookPolicy.policyRevision].
 *
 * When [schemaVersion] is `1` ([SdkHookContract.POLICY_SCHEMA_VERSION_V1]), only `EXACT_ALL`
 * groups are accepted and each SDK's entries are normalized into a single `EXACT_ALL` group with
 * the v1 revision format. Passing any `ANY_PRESENT` group with `schemaVersion = 1` throws
 * [IllegalArgumentException].
 */
fun buildPackageHookPolicy(
    targetPackage: String,
    targetApkIdentity: String,
    blockedSdks: List<BlockedSdkPolicy>,
    schemaVersion: Int = SdkHookContract.POLICY_SCHEMA_VERSION,
): PackageHookPolicy {
    require(schemaVersion == SdkHookContract.POLICY_SCHEMA_VERSION_V1 || schemaVersion == SdkHookContract.POLICY_SCHEMA_VERSION) {
        "Unsupported policy schemaVersion: $schemaVersion"
    }
    require(isValidPackageName(targetPackage)) { "Invalid target package: $targetPackage" }
    require(blockedSdks.isEmpty() || isValidSha256(targetApkIdentity)) {
        "Invalid targetApkIdentity for non-empty policy"
    }
    require(targetApkIdentity.isEmpty() || isValidSha256(targetApkIdentity)) {
        "Invalid targetApkIdentity"
    }
    require(blockedSdks.size <= SdkHookContract.MAX_SDKS_PER_PACKAGE) {
        "Too many SDKs in policy: ${blockedSdks.size}"
    }
    val rawTotalEntries = blockedSdks.sumOf { sdk -> sdk.groups.sumOf { it.entryPoints.size } }
    require(rawTotalEntries <= SdkHookContract.MAX_ENTRY_POINTS_PER_PACKAGE) {
        "Too many entry points in policy: $rawTotalEntries"
    }

    val candidateOwners = hashSetOf<String>()
    val normalizedSdks = blockedSdks
        .map { sdk ->
            normalizeSdkPolicy(sdk, schemaVersion, candidateOwners)
        }
        .sortedBy { it.sdkId }

    require(normalizedSdks.map { it.sdkId }.distinct().size == normalizedSdks.size) {
        "Duplicate SDK IDs in policy"
    }
    val totalEntries = normalizedSdks.sumOf { sdk -> sdk.groups.sumOf { it.entryPoints.size } }
    require(totalEntries <= SdkHookContract.MAX_ENTRY_POINTS_PER_PACKAGE) {
        "Too many entry points in policy: $totalEntries"
    }
    require(candidateOwners.size <= SdkHookContract.MAX_CANDIDATE_OWNERS_PER_PACKAGE) {
        "Too many candidate owner classes in policy: ${candidateOwners.size}"
    }

    val revisionInput = buildRevisionInput(
        schemaVersion = schemaVersion,
        targetPackage = targetPackage,
        targetApkIdentity = targetApkIdentity,
        normalizedSdks = normalizedSdks,
    )
    val revision = SdkHookContract.sha256Hex(revisionInput)
    return PackageHookPolicy(
        schemaVersion = schemaVersion,
        targetPackage = targetPackage,
        targetApkIdentity = targetApkIdentity,
        policyRevision = revision,
        blockedSdks = normalizedSdks,
    )
}

private fun normalizeSdkPolicy(
    sdk: BlockedSdkPolicy,
    schemaVersion: Int,
    candidateOwners: MutableSet<String>,
): BlockedSdkPolicy {
    require(isValidSdkId(sdk.sdkId)) { "Invalid SDK ID: ${sdk.sdkId}" }
    require(sdk.groups.isNotEmpty()) { "SDK ${sdk.sdkId} must have at least one target group" }
    require(sdk.groups.size <= SdkHookContract.MAX_GROUPS_PER_SDK) {
        "Too many target groups for SDK ${sdk.sdkId}: ${sdk.groups.size}"
    }
    if (schemaVersion == SdkHookContract.POLICY_SCHEMA_VERSION_V1) {
        require(sdk.groups.all { it.mode == HookResolutionMode.EXACT_ALL }) {
            "Schema v1 policy cannot contain non-EXACT_ALL groups for SDK ${sdk.sdkId}"
        }
        val entries = sdk.groups.flatMap { it.entryPoints }.distinct().sorted()
        require(entries.isNotEmpty()) { "SDK ${sdk.sdkId} must have at least one entry point" }
        entries.forEach { entry ->
            require(parseHookableEntryPoint(entry) != null) { "Unsupported entry point: $entry" }
        }
        return BlockedSdkPolicy(
            sdkId = sdk.sdkId,
            groups = listOf(HookTargetGroup(HookResolutionMode.EXACT_ALL, entries)),
        )
    }

    val normalizedGroups = sdk.groups
        .map { group ->
            val entries = group.entryPoints.distinct().sorted()
            require(entries.isNotEmpty()) { "Target group for SDK ${sdk.sdkId} must have at least one entry point" }
            for (entry in entries) {
                val parsed = parseHookableEntryPoint(entry)
                    ?: throw IllegalArgumentException("Unsupported entry point: $entry")
                if (group.mode == HookResolutionMode.ANY_PRESENT) {
                    require(parsed !is ParsedEntryPoint.Initializer) {
                        "Generic initializer entry point is forbidden in ANY_PRESENT group: $entry"
                    }
                    candidateOwners.add(parsed.ownerClassName)
                }
            }
            HookTargetGroup(mode = group.mode, entryPoints = entries)
        }
        .distinct()
        .sortedWith(compareBy({ it.mode.ordinal }, { it.entryPoints.joinToString(",") }))

    return BlockedSdkPolicy(sdkId = sdk.sdkId, groups = normalizedGroups)
}

private fun buildRevisionInput(
    schemaVersion: Int,
    targetPackage: String,
    targetApkIdentity: String,
    normalizedSdks: List<BlockedSdkPolicy>,
): String = buildString {
    append(schemaVersion).append('\n')
    append(targetPackage).append('\n')
    append(targetApkIdentity).append('\n')
    if (schemaVersion == SdkHookContract.POLICY_SCHEMA_VERSION_V1) {
        for (sdk in normalizedSdks) {
            append(sdk.sdkId).append('=')
            append(sdk.entryPoints.joinToString(",")).append('\n')
        }
    } else {
        for (sdk in normalizedSdks) {
            append(sdk.sdkId).append('=')
            append(
                sdk.groups.joinToString(";") { group ->
                    "${group.mode.name}:${group.entryPoints.joinToString(",")}"
                },
            ).append('\n')
        }
    }
}

fun encodePackageHookPolicy(policy: PackageHookPolicy): String {
    require(
        policy.schemaVersion == SdkHookContract.POLICY_SCHEMA_VERSION_V1 ||
            policy.schemaVersion == SdkHookContract.POLICY_SCHEMA_VERSION,
    ) {
        "Unsupported policy schemaVersion: ${policy.schemaVersion}"
    }
    val canonical = buildPackageHookPolicy(
        targetPackage = policy.targetPackage,
        targetApkIdentity = policy.targetApkIdentity,
        blockedSdks = policy.blockedSdks,
        schemaVersion = policy.schemaVersion,
    )
    require(canonical.policyRevision == policy.policyRevision) { "Policy revision mismatch" }
    val encoded = encodeCanonicalWire(canonical)
    require(encoded.length <= SdkHookContract.MAX_POLICY_JSON_CHARS) {
        "Encoded policy exceeds ${SdkHookContract.MAX_POLICY_JSON_CHARS} characters"
    }
    return encoded
}

fun decodePackageHookPolicy(rawJson: String): PackageHookPolicy? {
    if (rawJson.isEmpty() || rawJson.length > SdkHookContract.MAX_POLICY_JSON_CHARS) return null
    val schemaVersion = peekSchemaVersion(rawJson) ?: return null
    val decoded = try {
        when (schemaVersion) {
            SdkHookContract.POLICY_SCHEMA_VERSION_V1 -> {
                val wire = strictPolicyJson.decodeFromString(WirePolicyV1.serializer(), rawJson)
                PackageHookPolicy(
                    schemaVersion = wire.schemaVersion,
                    targetPackage = wire.targetPackage,
                    targetApkIdentity = wire.targetApkIdentity,
                    policyRevision = wire.policyRevision,
                    blockedSdks = wire.blockedSdks.map { sdk ->
                        BlockedSdkPolicy.exactAll(sdkId = sdk.sdkId, entryPoints = sdk.entryPoints)
                    },
                )
            }

            SdkHookContract.POLICY_SCHEMA_VERSION -> {
                val wire = strictPolicyJson.decodeFromString(WirePolicyV2.serializer(), rawJson)
                PackageHookPolicy(
                    schemaVersion = wire.schemaVersion,
                    targetPackage = wire.targetPackage,
                    targetApkIdentity = wire.targetApkIdentity,
                    policyRevision = wire.policyRevision,
                    blockedSdks = wire.blockedSdks.map { sdk ->
                        BlockedSdkPolicy(sdkId = sdk.sdkId, groups = sdk.groups)
                    },
                )
            }

            else -> return null
        }
    } catch (_: SerializationException) {
        return null
    } catch (_: IllegalArgumentException) {
        return null
    }

    if (decoded.schemaVersion != schemaVersion) return null
    val canonical = try {
        buildPackageHookPolicy(
            targetPackage = decoded.targetPackage,
            targetApkIdentity = decoded.targetApkIdentity,
            blockedSdks = decoded.blockedSdks,
            schemaVersion = decoded.schemaVersion,
        )
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (decoded.policyRevision != canonical.policyRevision) return null
    val canonicalEncoded = try {
        encodeCanonicalWire(canonical)
    } catch (_: SerializationException) {
        return null
    }
    if (canonicalEncoded.length > SdkHookContract.MAX_POLICY_JSON_CHARS) return null
    return canonical
}

private fun peekSchemaVersion(rawJson: String): Int? {
    val root = try {
        strictPolicyJson.parseToJsonElement(rawJson) as? JsonObject
    } catch (_: SerializationException) {
        return null
    } catch (_: IllegalArgumentException) {
        return null
    } ?: return null
    val versionPrimitive = root["schemaVersion"] as? JsonPrimitive ?: return null
    if (versionPrimitive.isString) return null
    return versionPrimitive.intOrNull
}

private fun encodeCanonicalWire(canonical: PackageHookPolicy): String = when (canonical.schemaVersion) {
    SdkHookContract.POLICY_SCHEMA_VERSION_V1 -> strictPolicyJson.encodeToString(
        WirePolicyV1.serializer(),
        WirePolicyV1(
            schemaVersion = canonical.schemaVersion,
            targetPackage = canonical.targetPackage,
            targetApkIdentity = canonical.targetApkIdentity,
            policyRevision = canonical.policyRevision,
            blockedSdks = canonical.blockedSdks.map { sdk ->
                WireBlockedSdkV1(sdkId = sdk.sdkId, entryPoints = sdk.entryPoints)
            },
        ),
    )

    SdkHookContract.POLICY_SCHEMA_VERSION -> strictPolicyJson.encodeToString(
        WirePolicyV2.serializer(),
        WirePolicyV2(
            schemaVersion = canonical.schemaVersion,
            targetPackage = canonical.targetPackage,
            targetApkIdentity = canonical.targetApkIdentity,
            policyRevision = canonical.policyRevision,
            blockedSdks = canonical.blockedSdks.map { sdk ->
                WireBlockedSdkV2(sdkId = sdk.sdkId, groups = sdk.groups)
            },
        ),
    )

    else -> throw IllegalArgumentException("Unsupported policy schemaVersion: ${canonical.schemaVersion}")
}
