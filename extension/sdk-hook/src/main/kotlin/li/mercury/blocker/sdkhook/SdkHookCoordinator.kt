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

import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.merxury.blocker.core.sdkhook.contract.HookResolutionMode
import com.merxury.blocker.core.sdkhook.contract.PackageHookPolicy
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

private const val COORDINATOR_TAG = "BlockerSdkHook"
internal const val MAX_EVALUATION_PASSES = 3
private const val OBSERVER_CLEANUP_TIMEOUT_MS = 30_000L

internal data class CoordinatorKey(
    val packageName: String,
    val policyRevision: String,
)

private data class GroupKey(
    val sdkId: String,
    val groupIndex: Int,
)

/**
 * Process-local coordinator for one `(packageName, policyRevision)` execution policy.
 *
 * Evaluates all target groups immediately at `onPackageReady`. When every group resolves on the
 * initial pass (normal unpacked apps), zero framework lifecycle hooks are installed. Only when
 * unresolved groups remain for the process's primary package does it attach two bounded,
 * protective, self-unhooking lifecycle observers (`Application.attach` and
 * `Instrumentation.callApplicationOnCreate`) to capture unpacked classloaders before
 * `ContentProvider.onCreate()` and `Application.onCreate()`, then unhooks each observer as soon
 * as its callback completes.
 */
internal class SdkHookCoordinator(
    private val xposed: XposedInterface,
    private val policy: PackageHookPolicy,
    private val ownership: SdkLoaderOwnership = SdkLoaderOwnership(),
    private val applicationAttachMethod: Method? = resolveApplicationAttachMethod(),
    private val callApplicationOnCreateMethod: Method? = resolveCallApplicationOnCreateMethod(),
    private val scheduleCleanup: (() -> Unit) -> (() -> Unit)? = ::scheduleMainLooperCleanup,
) {
    private val lock = Any()
    private val installer = SdkHookInstaller(xposed, policy.targetPackage)
    private val completedGroups = hashSetOf<GroupKey>()
    private val resolvedEntriesByGroup = hashMapOf<GroupKey, MutableSet<String>>()

    private var attachObserverHandle: XposedInterface.HookHandle? = null
    private var onCreateObserverHandle: XposedInterface.HookHandle? = null
    private var attachObserverInstalled = false
    private var onCreateObserverInstalled = false
    private var cancelScheduledCleanup: (() -> Unit)? = null
    private var passCount = 0
    private var observersInstalled = false

    @Volatile
    private var observersUnhooked = false

    var totalInstalledCount: Int = 0
        private set

    fun onPackageReady(
        classLoader: ClassLoader,
        defaultClassLoader: ClassLoader? = null,
        isFirstPackage: Boolean = true,
    ): Int = synchronized(lock) {
        val defaultAdded = ownership.register(defaultClassLoader)
        val loaderAdded = ownership.register(classLoader)
        val newLoaderAdded = defaultAdded || loaderAdded

        val installedNow = evaluatePendingLocked(
            reason = "onPackageReady",
            recheckResolvedEntries = newLoaderAdded,
        )
        if (isFirstPackage && hasPendingGroupsLocked() && passCount < MAX_EVALUATION_PASSES) {
            installLifecycleObserversLocked()
        } else if (!hasPendingGroupsLocked() || passCount >= MAX_EVALUATION_PASSES) {
            unhookAllObserversLocked()
        }
        installedNow
    }

    internal fun onApplicationAttach(app: Application?, baseContext: Context?): Int = synchronized(lock) {
        if (observersUnhooked) return 0
        if (!matchesTargetPackage(app, baseContext)) return 0

        // Application.attach runs once for this target package; unhook immediately so it can never linger.
        unhookAttachObserverLocked()

        val baseAdded = ownership.register(baseContext?.classLoader)
        val appAdded = ownership.register(app?.classLoader)
        val newLoaderAdded = baseAdded || appAdded

        val installedNow = evaluatePendingLocked(
            reason = "Application.attach",
            recheckResolvedEntries = newLoaderAdded,
        )
        if (!hasPendingGroupsLocked() || passCount >= MAX_EVALUATION_PASSES || !onCreateObserverInstalled) {
            unhookAllObserversLocked()
        }
        installedNow
    }

    internal fun onBeforeApplicationOnCreate(app: Application?): Int = synchronized(lock) {
        if (observersUnhooked) return 0
        val baseContext = runCatching { app?.baseContext }.getOrNull()
        if (!matchesTargetPackage(app, baseContext)) return 0

        val baseAdded = ownership.register(baseContext?.classLoader)
        val appAdded = ownership.register(app?.classLoader)
        val newLoaderAdded = baseAdded || appAdded

        val installedNow = evaluatePendingLocked(
            reason = "Instrumentation.callApplicationOnCreate",
            recheckResolvedEntries = newLoaderAdded,
        )
        unhookAllObserversLocked()
        installedNow
    }

    private fun evaluatePendingLocked(
        reason: String,
        recheckResolvedEntries: Boolean,
    ): Int {
        if (passCount >= MAX_EVALUATION_PASSES) return 0
        if (!hasPendingGroupsLocked() && !recheckResolvedEntries) return 0
        passCount++

        val lookup = PassClassLookupCache(ownership)
        var installedThisPass = 0
        for (sdk in policy.blockedSdks) {
            for ((groupIndex, group) in sdk.groups.withIndex()) {
                val key = GroupKey(sdk.sdkId, groupIndex)
                val recheckAnyPresent = recheckResolvedEntries && group.mode == HookResolutionMode.ANY_PRESENT
                if (key in completedGroups && !recheckAnyPresent) continue
                // When a new defining ClassLoader attaches, re-evaluate all entries in ANY_PRESENT
                // groups (including ones previously satisfied on a stub loader) so real unpacked
                // implementations are hooked; SdkHookInstaller deduplicates identical Methods.
                val alreadyResolved = if (recheckAnyPresent) {
                    emptySet()
                } else {
                    resolvedEntriesByGroup[key].orEmpty()
                }
                val resolvedGroup = resolveTargetGroup(
                    sdkId = sdk.sdkId,
                    groupIndex = groupIndex,
                    group = group,
                    lookup = lookup,
                    alreadyResolvedEntries = alreadyResolved,
                )
                if (resolvedGroup.targets.isNotEmpty()) {
                    val installResult = installer.installGroup(resolvedGroup)
                    installedThisPass += installResult.installedCount
                    totalInstalledCount += installResult.installedCount
                    if (installResult.installedEntries.isNotEmpty()) {
                        resolvedEntriesByGroup.getOrPut(key) { hashSetOf() }
                            .addAll(installResult.installedEntries)
                    }
                    when (group.mode) {
                        HookResolutionMode.EXACT_ALL -> {
                            if (installResult.succeeded) completedGroups.add(key)
                        }

                        HookResolutionMode.ANY_PRESENT -> {
                            if (resolvedGroup.unresolvedEntries.isEmpty() &&
                                resolvedEntriesByGroup[key]?.size == group.entryPoints.distinct().size
                            ) {
                                completedGroups.add(key)
                            }
                        }
                    }
                } else if (group.mode == HookResolutionMode.ANY_PRESENT && resolvedGroup.unresolvedEntries.isEmpty()) {
                    completedGroups.add(key)
                }
            }
        }
        if (installedThisPass > 0) {
            xposed.log(
                Log.INFO,
                COORDINATOR_TAG,
                "Installed $installedThisPass SDK init hook(s) for ${policy.targetPackage} ($reason)",
            )
        }
        return installedThisPass
    }

    private fun installLifecycleObserversLocked() {
        if (observersInstalled || observersUnhooked) return
        observersInstalled = true

        applicationAttachMethod?.let { attachMethod ->
            try {
                attachObserverHandle = xposed.hook(attachMethod)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val result = chain.proceed()
                        if (!observersUnhooked) {
                            try {
                                val app = chain.thisObject as? Application
                                val baseContext = chain.args.firstOrNull() as? Context
                                onApplicationAttach(app, baseContext)
                            } catch (t: Throwable) {
                                xposed.log(
                                    Log.WARN,
                                    COORDINATOR_TAG,
                                    "Deferred Application.attach pass failed for ${policy.targetPackage}",
                                    t,
                                )
                            }
                        }
                        result
                    }
                attachObserverInstalled = true
            } catch (t: Throwable) {
                xposed.log(
                    Log.WARN,
                    COORDINATOR_TAG,
                    "Failed to hook Application.attach for ${policy.targetPackage}",
                    t,
                )
            }
        }

        callApplicationOnCreateMethod?.let { onCreateMethod ->
            try {
                onCreateObserverHandle = xposed.hook(onCreateMethod)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        if (!observersUnhooked) {
                            try {
                                val app = chain.args.firstOrNull() as? Application
                                onBeforeApplicationOnCreate(app)
                            } catch (t: Throwable) {
                                xposed.log(
                                    Log.WARN,
                                    COORDINATOR_TAG,
                                    "Deferred callApplicationOnCreate pass failed for ${policy.targetPackage}",
                                    t,
                                )
                            }
                        }
                        chain.proceed()
                    }
                onCreateObserverInstalled = true
            } catch (t: Throwable) {
                xposed.log(
                    Log.WARN,
                    COORDINATOR_TAG,
                    "Failed to hook Instrumentation.callApplicationOnCreate for ${policy.targetPackage}",
                    t,
                )
            }
        }

        if (!attachObserverInstalled && !onCreateObserverInstalled) {
            observersUnhooked = true
        } else {
            cancelScheduledCleanup = runCatching {
                scheduleCleanup {
                    synchronized(lock) {
                        unhookAllObserversLocked()
                    }
                }
            }.getOrNull()
        }
    }

    private fun unhookAttachObserverLocked() {
        attachObserverInstalled = false
        val handle = attachObserverHandle
        attachObserverHandle = null
        if (handle != null) {
            try {
                handle.unhook()
            } catch (_: Throwable) {
                // Best-effort cleanup of self-unhooking observer.
            }
        }
    }

    private fun unhookAllObserversLocked() {
        if (observersUnhooked) return
        observersUnhooked = true
        val cancel = cancelScheduledCleanup
        cancelScheduledCleanup = null
        if (cancel != null) {
            runCatching { cancel() }
        }
        unhookAttachObserverLocked()
        onCreateObserverInstalled = false
        val onCreateHandle = onCreateObserverHandle
        onCreateObserverHandle = null
        if (onCreateHandle != null) {
            try {
                onCreateHandle.unhook()
            } catch (_: Throwable) {
                // Best-effort cleanup of self-unhooking observer.
            }
        }
    }

    private fun hasPendingGroupsLocked(): Boolean {
        for (sdk in policy.blockedSdks) {
            for (groupIndex in sdk.groups.indices) {
                if (GroupKey(sdk.sdkId, groupIndex) !in completedGroups) return true
            }
        }
        return false
    }

    private fun matchesTargetPackage(app: Application?, baseContext: Context?): Boolean {
        val basePkg = runCatching { baseContext?.packageName }.getOrNull()
        val appPkg = runCatching { app?.packageName }.getOrNull()
        val actualPkg = basePkg ?: appPkg
        return actualPkg == policy.targetPackage
    }
}

private fun resolveApplicationAttachMethod(): Method? = try {
    Application::class.java.getDeclaredMethod("attach", Context::class.java)
} catch (_: Throwable) {
    null
}

private fun resolveCallApplicationOnCreateMethod(): Method? = try {
    Instrumentation::class.java.getDeclaredMethod("callApplicationOnCreate", Application::class.java)
} catch (_: Throwable) {
    null
}

private fun scheduleMainLooperCleanup(onTimeout: () -> Unit): (() -> Unit)? {
    val looper = Looper.getMainLooper() ?: return null
    val handler = Handler(looper)
    val runnable = Runnable(onTimeout)
    handler.postDelayed(runnable, OBSERVER_CLEANUP_TIMEOUT_MS)
    return { handler.removeCallbacks(runnable) }
}
