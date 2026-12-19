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
import com.merxury.blocker.core.sdkhook.contract.HookReturnStrategy
import com.merxury.blocker.core.sdkhook.contract.SdkHookContract
import com.merxury.blocker.core.sdkhook.contract.decodePackageHookPolicy
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

private const val TAG = "BlockerSdkHook"

/**
 * Modern libxposed (API 101/102) entry point that suppresses configured SDK initialization methods
 * inside scoped target application processes.
 */
@Suppress("unused")
class SdkInitHookModule : XposedModule() {
    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        applySdkInitHooks(
            xposed = this,
            packageName = param.packageName,
            classLoader = param.classLoader,
            currentTargetIdentity = computeRuntimeTargetIdentity(param.applicationInfo),
        )
    }
}

internal fun applySdkInitHooks(
    xposed: XposedInterface,
    packageName: String,
    classLoader: ClassLoader,
    currentTargetIdentity: String?,
): Int {
    if ((xposed.frameworkProperties and XposedInterface.PROP_CAP_REMOTE) == 0L) {
        return 0
    }
    val rawPolicy = try {
        xposed.getRemotePreferences(SdkHookContract.sdkHookPrefsGroup(packageName))
            .getString(SdkHookContract.PREFS_KEY_POLICY, null)
    } catch (t: Throwable) {
        xposed.log(Log.WARN, TAG, "Cannot read SDK hook policy for $packageName", t)
        return 0
    }
    if (rawPolicy.isNullOrBlank()) return 0

    val policy = decodePackageHookPolicy(rawPolicy) ?: run {
        xposed.log(Log.WARN, TAG, "Ignoring invalid SDK hook policy for $packageName")
        return 0
    }
    if (policy.targetPackage != packageName) {
        xposed.log(Log.WARN, TAG, "Ignoring mismatched SDK hook policy for $packageName")
        return 0
    }
    if (policy.blockedSdks.isEmpty()) return 0

    if (currentTargetIdentity.isNullOrBlank() || policy.targetApkIdentity != currentTargetIdentity) {
        xposed.log(Log.WARN, TAG, "Skipping stale SDK hook policy for $packageName")
        return 0
    }

    val resolved = resolvePolicyTargets(policy, classLoader)
    if (resolved.skippedSdkIds.isNotEmpty()) {
        xposed.log(
            Log.WARN,
            TAG,
            "Skipped unresolved SDK policy(ies) for $packageName: ${resolved.skippedSdkIds.joinToString()}",
        )
    }

    var installed = 0
    for (target in resolved.targets) {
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
            installed++
        } catch (t: Throwable) {
            xposed.log(Log.WARN, TAG, "Failed to hook ${target.entryPoint} in $packageName", t)
        }
    }
    if (installed > 0) {
        xposed.log(Log.INFO, TAG, "Installed $installed SDK init hook(s) for $packageName")
    }
    return installed
}
