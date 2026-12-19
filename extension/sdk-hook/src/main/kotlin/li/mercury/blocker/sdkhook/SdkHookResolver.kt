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
import com.merxury.blocker.core.sdkhook.contract.HookReturnStrategy
import com.merxury.blocker.core.sdkhook.contract.PackageHookPolicy
import com.merxury.blocker.core.sdkhook.contract.ParsedEntryPoint
import com.merxury.blocker.core.sdkhook.contract.methodReturnStrategy
import com.merxury.blocker.core.sdkhook.contract.parseHookableEntryPoint
import java.lang.reflect.Method
import java.lang.reflect.Modifier

internal data class ResolvedHookTarget(
    val entryPoint: String,
    val method: Method,
    val strategy: HookReturnStrategy,
    val replacementValue: Any?,
)

internal data class ResolvedPolicyTargets(
    val targets: List<ResolvedHookTarget>,
    val skippedSdkIds: List<String>,
)

/**
 * Resolves a validated [PackageHookPolicy] per SDK product so an SDK is either fully resolved or
 * skipped atomically rather than silently half-hooked.
 *
 * Shared Phase 4 eligibility contract (mirrored by Blocker's scanner):
 * - `method:` static methods: non-interface owner class in target [classLoader]; concrete public
 *   static non-abstract, non-native, non-synthetic, non-bridge method returning `V`.
 * - `instance:` instance methods: non-interface owner class in target [classLoader]; concrete
 *   public non-static, non-abstract, non-native, non-synthetic, non-bridge method returning `V`
 *   where either the owner class or the method itself is `final`.
 * - `component:provider:` providers: concrete non-interface, non-abstract subclass of
 *   [ContentProvider] in target [classLoader] declaring concrete public non-static `boolean onCreate()`.
 */
internal fun resolvePolicyTargets(
    policy: PackageHookPolicy,
    classLoader: ClassLoader,
): ResolvedPolicyTargets {
    val resolvedTargets = mutableListOf<ResolvedHookTarget>()
    val skippedSdks = mutableListOf<String>()
    val seenMethods = linkedSetOf<Method>()

    for (sdk in policy.blockedSdks) {
        val sdkTargets = resolveSingleSdk(sdk, classLoader)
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
    classLoader: ClassLoader,
): List<ResolvedHookTarget>? {
    if (sdk.entryPoints.isEmpty()) return null
    val resolved = mutableListOf<ResolvedHookTarget>()
    for (raw in sdk.entryPoints.distinct()) {
        val parsed = parseHookableEntryPoint(raw) ?: return null
        val target = when (parsed) {
            is ParsedEntryPoint.Method -> resolveMethod(raw, parsed, classLoader)
            is ParsedEntryPoint.Provider -> resolveProvider(raw, parsed.className, classLoader)
            is ParsedEntryPoint.Initializer -> resolveInitializer(raw, parsed.className, classLoader)
        } ?: return null
        resolved += target
    }
    return resolved
}

private fun resolveMethod(
    raw: String,
    parsed: ParsedEntryPoint.Method,
    classLoader: ClassLoader,
): ResolvedHookTarget? {
    val strategy = methodReturnStrategy(parsed.descriptor, parsed.isStatic) ?: return null
    val clazz = loadOwnedNonInterfaceClass(parsed.descriptor.ownerClassName, classLoader) ?: return null
    val method = safeDeclaredMethods(clazz).firstOrNull { candidate ->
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
    classLoader: ClassLoader,
): ResolvedHookTarget? {
    val clazz = loadOwnedNonInterfaceClass(className, classLoader) ?: return null
    if (Modifier.isAbstract(clazz.modifiers)) return null
    val method = safeDeclaredMethods(clazz).firstOrNull { candidate ->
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
    classLoader: ClassLoader,
): ResolvedHookTarget? {
    val clazz = loadOwnedNonInterfaceClass(className, classLoader) ?: return null
    if (Modifier.isAbstract(clazz.modifiers)) return null
    if (!ContentProvider::class.java.isAssignableFrom(clazz)) return null
    val method = safeDeclaredMethods(clazz).firstOrNull { candidate ->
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

private fun loadOwnedNonInterfaceClass(className: String, classLoader: ClassLoader): Class<*>? {
    val clazz = try {
        Class.forName(className, false, classLoader)
    } catch (_: Throwable) {
        return null
    }
    val ownerLoader = clazz.classLoader ?: return null
    if (ownerLoader != classLoader) return null
    return clazz.takeUnless { it.isInterface }
}

private fun safeDeclaredMethods(clazz: Class<*>): Array<Method> = try {
    clazz.declaredMethods
} catch (_: Throwable) {
    emptyArray()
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
