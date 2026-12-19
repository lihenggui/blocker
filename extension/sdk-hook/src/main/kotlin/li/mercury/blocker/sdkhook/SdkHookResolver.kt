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

package li.mercury.blocker.sdkhook

import android.content.ContentProvider
import android.content.Context
import com.merxury.blocker.core.sdkhook.contract.BlockedSdkPolicy
import com.merxury.blocker.core.sdkhook.contract.HookResolutionMode
import com.merxury.blocker.core.sdkhook.contract.HookReturnStrategy
import com.merxury.blocker.core.sdkhook.contract.HookTargetGroup
import com.merxury.blocker.core.sdkhook.contract.PackageHookPolicy
import com.merxury.blocker.core.sdkhook.contract.ParsedEntryPoint
import com.merxury.blocker.core.sdkhook.contract.methodReturnStrategy
import com.merxury.blocker.core.sdkhook.contract.parseHookableEntryPoint
import java.lang.reflect.Method
import java.lang.reflect.Modifier

private const val ANDROIDX_STARTUP_INITIALIZER = "androidx.startup.Initializer"
private const val MAX_HIERARCHY_STEPS = 256

internal data class ResolvedHookTarget(
    val entryPoint: String,
    val method: Method,
    val strategy: HookReturnStrategy,
    val replacementValue: Any?,
)

internal data class ResolvedGroupTargets(
    val sdkId: String,
    val groupIndex: Int,
    val mode: HookResolutionMode,
    val targets: List<ResolvedHookTarget>,
    val unresolvedEntries: List<String>,
) {
    val isFullyResolved: Boolean get() = unresolvedEntries.isEmpty() && targets.isNotEmpty()
}

internal data class ResolvedPolicyTargets(
    val targets: List<ResolvedHookTarget>,
    val skippedSdkIds: List<String>,
)

/**
 * Pass-local cache so each owner class is loaded (`initialize = false`) and reflected for
 * `declaredMethods` at most once per resolution pass across all groups and overloads.
 */
internal class PassClassLookupCache(
    private val ownership: SdkLoaderOwnership,
) {
    private val classesByName = HashMap<String, Class<*>?>()
    private val methodsByClass = HashMap<Class<*>, Array<Method>>()

    fun loadOwnedNonInterfaceClass(className: String): Class<*>? {
        if (className in classesByName) return classesByName[className]
        val resolved = resolveOwnedClass(className)
        classesByName[className] = resolved
        return resolved
    }

    fun declaredMethods(clazz: Class<*>): Array<Method> = methodsByClass.getOrPut(clazz) {
        try {
            clazz.declaredMethods
        } catch (_: Throwable) {
            emptyArray()
        }
    }

    private fun resolveOwnedClass(className: String): Class<*>? {
        for (loader in ownership.loadersNewestFirst()) {
            val clazz = try {
                Class.forName(className, false, loader)
            } catch (_: Throwable) {
                continue
            }
            if (!clazz.isInterface && ownership.isAcceptedDefiningLoader(clazz.classLoader)) {
                return clazz
            }
        }
        return null
    }
}

/**
 * Resolves a single [HookTargetGroup] using [lookup] and [alreadyResolvedEntries].
 *
 * - [HookResolutionMode.EXACT_ALL]: every entry in the group must resolve; otherwise returns an
 *   empty target list with all entries marked unresolved so nothing is partially resolved.
 * - [HookResolutionMode.ANY_PRESENT]: resolves each independently validated pending entry (never
 *   generic `initializer:` entries) and reports any remaining entries as unresolved for bounded
 *   deferred retries.
 */
internal fun resolveTargetGroup(
    sdkId: String,
    groupIndex: Int,
    group: HookTargetGroup,
    lookup: PassClassLookupCache,
    alreadyResolvedEntries: Set<String> = emptySet(),
): ResolvedGroupTargets {
    val entries = group.entryPoints.distinct()
    if (entries.isEmpty()) {
        return ResolvedGroupTargets(sdkId, groupIndex, group.mode, emptyList(), emptyList())
    }
    return when (group.mode) {
        HookResolutionMode.EXACT_ALL -> resolveExactAllGroup(sdkId, groupIndex, entries, lookup)
        HookResolutionMode.ANY_PRESENT -> resolveAnyPresentGroup(sdkId, groupIndex, entries, lookup, alreadyResolvedEntries)
    }
}

private fun resolveExactAllGroup(
    sdkId: String,
    groupIndex: Int,
    entries: List<String>,
    lookup: PassClassLookupCache,
): ResolvedGroupTargets {
    val resolved = mutableListOf<ResolvedHookTarget>()
    for (raw in entries) {
        val parsed = parseHookableEntryPoint(raw)
            ?: return ResolvedGroupTargets(sdkId, groupIndex, HookResolutionMode.EXACT_ALL, emptyList(), entries)
        val target = resolveParsedEntry(raw, parsed, lookup)
            ?: return ResolvedGroupTargets(sdkId, groupIndex, HookResolutionMode.EXACT_ALL, emptyList(), entries)
        resolved += target
    }
    return ResolvedGroupTargets(
        sdkId = sdkId,
        groupIndex = groupIndex,
        mode = HookResolutionMode.EXACT_ALL,
        targets = resolved,
        unresolvedEntries = emptyList(),
    )
}

private fun resolveAnyPresentGroup(
    sdkId: String,
    groupIndex: Int,
    entries: List<String>,
    lookup: PassClassLookupCache,
    alreadyResolvedEntries: Set<String>,
): ResolvedGroupTargets {
    val pending = entries.filterNot { it in alreadyResolvedEntries }
    if (pending.isEmpty()) {
        return ResolvedGroupTargets(sdkId, groupIndex, HookResolutionMode.ANY_PRESENT, emptyList(), emptyList())
    }
    // Group pending candidates by owner class name so each class is touched once in a deterministic order.
    val parsedPending = pending.mapNotNull { raw ->
        val parsed = parseHookableEntryPoint(raw) ?: return@mapNotNull null
        if (parsed is ParsedEntryPoint.Initializer) return@mapNotNull null
        raw to parsed
    }
    val byOwner = parsedPending.groupBy { it.second.ownerClassName }
    val resolved = mutableListOf<ResolvedHookTarget>()
    val unresolved = mutableListOf<String>()
    for ((_, ownerEntries) in byOwner) {
        for ((raw, parsed) in ownerEntries) {
            val target = resolveParsedEntry(raw, parsed, lookup)
            if (target != null) {
                resolved += target
            } else {
                unresolved += raw
            }
        }
    }
    return ResolvedGroupTargets(
        sdkId = sdkId,
        groupIndex = groupIndex,
        mode = HookResolutionMode.ANY_PRESENT,
        targets = resolved,
        unresolvedEntries = unresolved,
    )
}

internal fun resolvePolicyTargets(
    policy: PackageHookPolicy,
    ownership: SdkLoaderOwnership,
): ResolvedPolicyTargets {
    val lookup = PassClassLookupCache(ownership)
    val resolvedTargets = mutableListOf<ResolvedHookTarget>()
    val skippedSdks = mutableListOf<String>()
    val seenMethods = linkedSetOf<Method>()

    for (sdk in policy.blockedSdks) {
        val sdkTargets = resolveSingleSdk(sdk, lookup)
        if (sdkTargets == null) {
            skippedSdks += sdk.sdkId
            continue
        }
        for (target in sdkTargets) {
            if (seenMethods.add(target.method)) {
                resolvedTargets += target
            }
        }
    }
    return ResolvedPolicyTargets(targets = resolvedTargets, skippedSdkIds = skippedSdks)
}

internal fun resolveSingleSdk(
    sdk: BlockedSdkPolicy,
    ownership: SdkLoaderOwnership,
): List<ResolvedHookTarget>? = resolveSingleSdk(sdk, PassClassLookupCache(ownership))

private fun resolveSingleSdk(
    sdk: BlockedSdkPolicy,
    lookup: PassClassLookupCache,
): List<ResolvedHookTarget>? {
    if (sdk.groups.isEmpty()) return null
    val resolved = mutableListOf<ResolvedHookTarget>()
    val seenMethods = linkedSetOf<Method>()
    for ((index, group) in sdk.groups.withIndex()) {
        val groupResult = resolveTargetGroup(sdk.sdkId, index, group, lookup)
        if (group.mode == HookResolutionMode.EXACT_ALL && !groupResult.isFullyResolved) {
            return null
        }
        for (target in groupResult.targets) {
            if (seenMethods.add(target.method)) {
                resolved += target
            }
        }
    }
    return resolved.takeIf { it.isNotEmpty() }
}

private fun resolveParsedEntry(
    raw: String,
    parsed: ParsedEntryPoint,
    lookup: PassClassLookupCache,
): ResolvedHookTarget? = when (parsed) {
    is ParsedEntryPoint.Method -> resolveMethod(raw, parsed, lookup)
    is ParsedEntryPoint.Provider -> resolveProvider(raw, parsed.className, lookup)
    is ParsedEntryPoint.Initializer -> resolveInitializer(raw, parsed.className, lookup)
}

private fun resolveMethod(
    raw: String,
    parsed: ParsedEntryPoint.Method,
    lookup: PassClassLookupCache,
): ResolvedHookTarget? {
    val strategy = methodReturnStrategy(parsed.descriptor, parsed.isStatic) ?: return null
    val clazz = lookup.loadOwnedNonInterfaceClass(parsed.descriptor.ownerClassName) ?: return null
    val method = lookup.declaredMethods(clazz).firstOrNull { candidate ->
        Modifier.isPublic(candidate.modifiers) &&
            !candidate.isSynthetic &&
            !candidate.isBridge &&
            !Modifier.isAbstract(candidate.modifiers) &&
            !Modifier.isNative(candidate.modifiers) &&
            Modifier.isStatic(candidate.modifiers) == parsed.isStatic &&
            candidate.name == parsed.descriptor.methodName &&
            candidate.returnType.toJvmDescriptor() == parsed.descriptor.returnDescriptor &&
            candidate.parameterTypes.matchesDescriptors(parsed.descriptor.parameterDescriptors)
    } ?: return null
    val replacement = when (strategy) {
        HookReturnStrategy.VOID, HookReturnStrategy.RETURN_THIS -> null
        HookReturnStrategy.BOOLEAN_FALSE -> java.lang.Boolean.FALSE
        HookReturnStrategy.PROVIDER_FALSE, HookReturnStrategy.INITIALIZER_NULL -> return null
    }
    return ResolvedHookTarget(
        entryPoint = raw,
        method = method,
        strategy = strategy,
        replacementValue = replacement,
    )
}

private fun resolveInitializer(
    raw: String,
    className: String,
    lookup: PassClassLookupCache,
): ResolvedHookTarget? {
    val clazz = lookup.loadOwnedNonInterfaceClass(className) ?: return null
    if (Modifier.isAbstract(clazz.modifiers)) return null
    if (!implementsInterfaceByName(clazz, ANDROIDX_STARTUP_INITIALIZER)) return null
    val method = lookup.declaredMethods(clazz).firstOrNull { candidate ->
        Modifier.isPublic(candidate.modifiers) &&
            !candidate.isSynthetic &&
            !candidate.isBridge &&
            !Modifier.isAbstract(candidate.modifiers) &&
            !Modifier.isNative(candidate.modifiers) &&
            !Modifier.isStatic(candidate.modifiers) &&
            candidate.name == "create" &&
            candidate.parameterTypes.size == 1 &&
            candidate.parameterTypes[0] == Context::class.java &&
            !candidate.returnType.isPrimitive
    } ?: return null
    return ResolvedHookTarget(
        entryPoint = raw,
        method = method,
        strategy = HookReturnStrategy.INITIALIZER_NULL,
        replacementValue = null,
    )
}

private fun resolveProvider(
    raw: String,
    className: String,
    lookup: PassClassLookupCache,
): ResolvedHookTarget? {
    val clazz = lookup.loadOwnedNonInterfaceClass(className) ?: return null
    if (Modifier.isAbstract(clazz.modifiers)) return null
    if (!ContentProvider::class.java.isAssignableFrom(clazz)) return null
    val method = lookup.declaredMethods(clazz).firstOrNull { candidate ->
        Modifier.isPublic(candidate.modifiers) &&
            !candidate.isSynthetic &&
            !candidate.isBridge &&
            !Modifier.isAbstract(candidate.modifiers) &&
            !Modifier.isNative(candidate.modifiers) &&
            !Modifier.isStatic(candidate.modifiers) &&
            candidate.name == "onCreate" &&
            candidate.parameterTypes.isEmpty() &&
            candidate.returnType == Boolean::class.javaPrimitiveType
    } ?: return null
    return ResolvedHookTarget(
        entryPoint = raw,
        method = method,
        strategy = HookReturnStrategy.PROVIDER_FALSE,
        replacementValue = java.lang.Boolean.FALSE,
    )
}

/**
 * Safely walks interfaces and superclasses without initializing any class to verify that [clazz]
 * implements [targetInterfaceName].
 */
internal fun implementsInterfaceByName(clazz: Class<*>, targetInterfaceName: String): Boolean {
    val visited = HashSet<Class<*>>()
    val queue = ArrayDeque<Class<*>>()
    queue.add(clazz)
    var steps = 0
    while (queue.isNotEmpty() && steps < MAX_HIERARCHY_STEPS) {
        val current = queue.removeFirst()
        if (!visited.add(current)) continue
        steps++
        if (current.isInterface && current.name == targetInterfaceName) return true
        val interfaces = try {
            current.interfaces
        } catch (_: Throwable) {
            emptyArray()
        }
        for (iface in interfaces) {
            if (iface.name == targetInterfaceName) return true
            if (iface !in visited) queue.add(iface)
        }
        val superClass = try {
            current.superclass
        } catch (_: Throwable) {
            null
        }
        if (superClass != null && superClass != Any::class.java && superClass !in visited) {
            queue.add(superClass)
        }
    }
    return false
}

private fun Array<Class<*>>.matchesDescriptors(expected: List<String>): Boolean {
    if (size != expected.size) return false
    for (index in indices) {
        if (this[index].toJvmDescriptor() != expected[index]) return false
    }
    return true
}

internal fun Class<*>.toJvmDescriptor(): String = when {
    this == Void.TYPE -> "V"
    this == Boolean::class.javaPrimitiveType -> "Z"
    this == Byte::class.javaPrimitiveType -> "B"
    this == Short::class.javaPrimitiveType -> "S"
    this == Char::class.javaPrimitiveType -> "C"
    this == Int::class.javaPrimitiveType -> "I"
    this == Long::class.javaPrimitiveType -> "J"
    this == Float::class.javaPrimitiveType -> "F"
    this == Double::class.javaPrimitiveType -> "D"
    isArray -> name.replace('.', '/')
    else -> "L${name.replace('.', '/')};"
}
