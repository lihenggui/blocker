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

package com.merxury.blocker.core.data.device

import android.content.pm.PackageManager
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.Availability
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.availability
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.model.system.ReadResult
import com.merxury.blocker.core.system.PlatformPackages
import com.merxury.blocker.core.system.SystemPackageReader
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.io.IOException

private const val STARTUP_PROVIDER = "androidx.startup.InitializationProvider"

internal data class SdkManifest(
    val components: Set<String> = emptySet(),
    val automatic: Set<String> = emptySet(),
    val unreadable: Set<String> = emptySet(),
    val allDeclared: Set<String> = emptySet(),
    val declarationsReadable: Boolean = true,
    val declaredRead: Boolean = false,
)

/** Query only matched modules, or all declared components when [fallbackLookup] is enabled. */
internal class SdkManifestRequest(
    private val components: Set<String>,
    private val automatic: Set<String>,
    private val fallbackLookup: Boolean = false,
    private val fallbackAutomaticProviders: Set<String> = emptySet(),
) {
    suspend fun read(
        app: AppKey,
        enabled: Boolean,
        reader: SystemPackageReader,
        packages: PlatformPackages,
    ): SdkManifest {
        if (components.isEmpty() && automatic.isEmpty() && !fallbackLookup && fallbackAutomaticProviders.isEmpty()) {
            return SdkManifest()
        }
        val declarations = reader.declarations(app).optional()
            ?: return SdkManifest(unreadable = components + automatic, declarationsReadable = false)
        val declared = mutableSetOf<String>()
        val allDeclared = HashSet<String>(declarations.size)
        val providers = mutableMapOf<ComponentDeclaration, Set<String>>()
        val initializers = automatic.filterTo(mutableSetOf()) { it.startsWith("initializer:") }
        for (item in declarations) {
            if (item.id.packageName != app.packageName) throw IOException("Mismatched component package")
            val fact = "component:${item.type.name.lowercase()}:${item.id.className}"
            allDeclared.add(fact)
            if (fact in components) declared.add(fact)
            if (!enabled || item.type != ComponentType.PROVIDER) continue
            if (fact in automatic || fact in fallbackAutomaticProviders) providers[item] = setOf(fact)
            if (initializers.isNotEmpty() && item.id.className == STARTUP_PROVIDER) providers[item] = initializers
        }
        if (providers.isEmpty()) return SdkManifest(declared, allDeclared = allDeclared, declaredRead = true)

        val settings = reader.pmSettings(app, providers.keys.map { it.id }).optional()
            ?: return SdkManifest(declared, unreadable = providers.values.flatten().toSet(), allDeclared = allDeclared, declaredRead = true)
        val observed = mutableSetOf<String>()
        val unreadable = mutableSetOf<String>()
        for ((provider, targets) in providers) {
            val state = ControlState(settings[provider.id] ?: PmSetting.UNKNOWN, IfwBlock.NOT_BLOCKED)
            when (provider.availability(state)) {
                Availability.Runnable -> {
                    if (provider.id.className == STARTUP_PROVIDER) {
                        val wired = packages.initializers(app, targets)
                        if (wired == null) unreadable.addAll(targets) else observed.addAll(wired)
                    } else {
                        observed.addAll(targets)
                    }
                }

                Availability.Unknown -> unreadable.addAll(targets)

                Availability.Conditional, is Availability.Blocked -> Unit
            }
        }
        return SdkManifest(declared, observed, unreadable, allDeclared, declaredRead = true)
    }
}

/** Package and profile loss invalidate the scan. Optional metadata failures leave code evidence intact. */
private fun <T> ReadResult<T>.optional(): T? = when (this) {
    is ReadResult.Success -> value

    is ReadResult.Failure -> when (reason) {
        is ReadFailure.PackageNotFound, is ReadFailure.UserNotReachable -> throw IOException("SDK target unavailable: $reason")
        else -> null
    }
}

private suspend fun PlatformPackages.initializers(app: AppKey, targets: Set<String>): Set<String>? {
    val flags = PackageManager.GET_PROVIDERS or PackageManager.GET_META_DATA or PackageManager.MATCH_DISABLED_COMPONENTS or
        PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE
    return try {
        val info = packageInfo(app.packageName, flags, app.userId)
        if (info.packageName != app.packageName) throw IOException("Mismatched provider package")
        val startup = info.providers.orEmpty().singleOrNull { it.name == STARTUP_PROVIDER } ?: return null
        if (startup.packageName != app.packageName) throw IOException("Mismatched startup provider")
        val metadata = startup.metaData ?: return emptySet()
        targets.filterTo(mutableSetOf()) { metadata.getString(it.substringAfter(':')) == "androidx.startup" }
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        // The platform may reject the larger GET_META_DATA request while ordinary package reads work.
        Timber.w(e, "Cannot read SDK startup metadata for %s", app)
        null
    }
}
