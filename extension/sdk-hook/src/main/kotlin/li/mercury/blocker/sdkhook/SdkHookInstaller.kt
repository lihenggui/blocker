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

import android.util.Log
import com.merxury.blocker.core.sdkhook.contract.HookResolutionMode
import com.merxury.blocker.core.sdkhook.contract.HookReturnStrategy
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

private const val INSTALLER_TAG = "BlockerSdkHook"

internal data class GroupInstallResult(
    val installedCount: Int,
    val installedEntries: Set<String>,
    val succeeded: Boolean,
)

/**
 * Installs validated SDK initialization hooks with [Method] deduplication across repeated
 * lifecycle passes and atomic activation/rollback for [HookResolutionMode.EXACT_ALL] groups.
 */
internal class SdkHookInstaller(
    private val xposed: XposedInterface,
    private val packageName: String,
) {
    private val installedMethods = hashSetOf<Method>()

    fun installGroup(group: ResolvedGroupTargets): GroupInstallResult {
        if (group.targets.isEmpty()) {
            return GroupInstallResult(installedCount = 0, installedEntries = emptySet(), succeeded = false)
        }
        return when (group.mode) {
            HookResolutionMode.EXACT_ALL -> installExactAll(group)
            HookResolutionMode.ANY_PRESENT -> installAnyPresent(group)
        }
    }

    private fun installExactAll(group: ResolvedGroupTargets): GroupInstallResult {
        if (!group.isFullyResolved) {
            return GroupInstallResult(installedCount = 0, installedEntries = emptySet(), succeeded = false)
        }
        val active = AtomicBoolean(false)
        val pendingHandles = mutableListOf<Pair<Method, XposedInterface.HookHandle?>>()
        val pendingMethods = hashSetOf<Method>()
        val coveredEntries = linkedSetOf<String>()

        try {
            for (target in group.targets) {
                if (target.method in installedMethods || !pendingMethods.add(target.method)) {
                    coveredEntries += target.entryPoint
                    continue
                }
                val strategy = target.strategy
                val replacement = target.replacementValue
                val handle = xposed.hook(target.method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        if (!active.get()) {
                            return@intercept chain.proceed()
                        }
                        if (strategy == HookReturnStrategy.RETURN_THIS) {
                            chain.thisObject
                        } else {
                            replacement
                        }
                    }
                pendingHandles += target.method to handle
                coveredEntries += target.entryPoint
            }
        } catch (t: Throwable) {
            for ((_, handle) in pendingHandles) {
                try {
                    handle?.unhook()
                } catch (_: Throwable) {
                    // Best-effort rollback of handles installed before failure.
                }
            }
            xposed.log(
                Log.WARN,
                INSTALLER_TAG,
                "Rolled back incomplete EXACT_ALL group for ${group.sdkId} in $packageName",
                t,
            )
            return GroupInstallResult(installedCount = 0, installedEntries = emptySet(), succeeded = false)
        }

        active.set(true)
        for ((method, _) in pendingHandles) {
            installedMethods.add(method)
        }
        return GroupInstallResult(
            installedCount = pendingHandles.size,
            installedEntries = coveredEntries,
            succeeded = true,
        )
    }

    private fun installAnyPresent(group: ResolvedGroupTargets): GroupInstallResult {
        var installed = 0
        val coveredEntries = linkedSetOf<String>()
        for (target in group.targets) {
            if (target.method in installedMethods) {
                coveredEntries += target.entryPoint
                continue
            }
            try {
                val strategy = target.strategy
                val replacement = target.replacementValue
                xposed.hook(target.method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        if (strategy == HookReturnStrategy.RETURN_THIS) {
                            chain.thisObject
                        } else {
                            replacement
                        }
                    }
                installedMethods.add(target.method)
                coveredEntries += target.entryPoint
                installed++
            } catch (t: Throwable) {
                xposed.log(
                    Log.WARN,
                    INSTALLER_TAG,
                    "Failed to hook ${target.entryPoint} in $packageName",
                    t,
                )
            }
        }
        return GroupInstallResult(
            installedCount = installed,
            installedEntries = coveredEntries,
            succeeded = coveredEntries.isNotEmpty(),
        )
    }
}
