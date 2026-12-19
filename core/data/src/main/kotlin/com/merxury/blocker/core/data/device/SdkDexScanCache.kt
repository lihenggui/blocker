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

import com.merxury.blocker.core.database.cache.ComponentCacheDao
import com.merxury.blocker.core.database.cache.SdkDexScanCacheEntity
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.sdk.SdkCaller
import com.merxury.blocker.core.model.sdk.SdkDexCoverage
import com.merxury.blocker.core.model.sdk.SdkDexIssue
import com.merxury.blocker.core.model.system.InstalledApp
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

private val cachedDexEntryPattern = Regex("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")

/** Persistent L2 cache for DEX facts scanned from installed APKs. */
internal interface SdkDexScanCache {
    suspend fun cachedPackages(user: UserId, catalogRevision: String): Set<String> = emptySet()

    suspend fun read(
        app: AppKey,
        apkRevision: String,
        apkPaths: List<String>,
        catalogRevision: String,
        includeCallers: Boolean,
    ): SdkFacts?

    suspend fun write(
        app: InstalledApp,
        apkRevision: String,
        apkPaths: List<String>,
        catalogRevision: String,
        includeCallers: Boolean,
        facts: SdkFacts,
    )
}

private const val MAX_CACHED_FACTS_CHARS = 262_144

@Singleton
internal class RoomSdkDexScanCache @Inject constructor(
    private val dao: ComponentCacheDao,
) : SdkDexScanCache {
    override suspend fun cachedPackages(user: UserId, catalogRevision: String): Set<String> = try {
        dao.getCachedSdkPackages(user.value, catalogRevision).toHashSet()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "Cannot list cached SDK DEX packages for user %d", user.value)
        emptySet()
    }
    override suspend fun read(
        app: AppKey,
        apkRevision: String,
        apkPaths: List<String>,
        catalogRevision: String,
        includeCallers: Boolean,
    ): SdkFacts? {
        val pathsJson = Json.encodeToString(apkPaths)
        val apkNames = apkPaths.mapTo(HashSet(apkPaths.size)) { File(it).name }
        // Query the exact requested mode first so a valid lightweight entry never forces
        // SQLite to load a large full-scan row into the cursor window.
        val modes = if (includeCallers) listOf(true) else listOf(false, true)
        for (mode in modes) {
            val row = try {
                dao.getSdkDexScanCacheEntry(
                    packageName = app.packageName,
                    userId = app.userId.value,
                    apkRevision = apkRevision,
                    apkPathsJson = pathsJson,
                    catalogRevision = catalogRevision,
                    includeCallers = mode,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Cannot query cached SDK DEX facts for %s (includeCallers=%s)", app, mode)
                continue
            } ?: continue
            try {
                if (row.factsJson.length > MAX_CACHED_FACTS_CHARS) {
                    throw IllegalArgumentException("Cached SDK DEX facts exceed $MAX_CACHED_FACTS_CHARS chars")
                }
                return Json.decodeFromString<CachedSdkFacts>(row.factsJson).toFacts(apkNames)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Evicting unreadable cached SDK DEX facts for %s (includeCallers=%s)", app, row.includeCallers)
                try {
                    dao.deleteSdkDexScanCacheEntry(
                        packageName = row.packageName,
                        userId = row.userId,
                        includeCallers = row.includeCallers,
                        apkRevision = row.apkRevision,
                        apkPathsJson = row.apkPathsJson,
                        catalogRevision = row.catalogRevision,
                        factsJson = row.factsJson,
                    )
                } catch (cleanup: CancellationException) {
                    throw cleanup
                } catch (cleanup: Exception) {
                    Timber.w(cleanup, "Cannot evict unreadable cached SDK DEX facts for %s", app)
                }
            }
        }
        return null
    }

    override suspend fun write(
        app: InstalledApp,
        apkRevision: String,
        apkPaths: List<String>,
        catalogRevision: String,
        includeCallers: Boolean,
        facts: SdkFacts,
    ) {
        if (!facts.isCacheable()) {
            Timber.d("Skipping SDK DEX cache write for non-cacheable scan of %s (%s)", app.key, facts.dexCoverage)
            return
        }
        try {
            val factsJson = Json.encodeToString(facts.toCached())
            if (factsJson.length > MAX_CACHED_FACTS_CHARS) {
                Timber.d("Skipping oversized SDK DEX cache entry for %s (%d chars)", app.key, factsJson.length)
                return
            }
            dao.storeSdkDexScanCache(
                entry = SdkDexScanCacheEntity(
                    packageName = app.key.packageName,
                    userId = app.key.userId.value,
                    includeCallers = includeCallers,
                    apkRevision = apkRevision,
                    apkPathsJson = Json.encodeToString(apkPaths),
                    catalogRevision = catalogRevision,
                    factsJson = factsJson,
                ),
                versionCode = app.versionCode,
                lastUpdateTime = app.lastUpdateTime,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Cannot persist cached SDK DEX facts for %s", app.key)
        }
    }
}

@Serializable
private data class CachedSdkFacts(
    val present: List<String>,
    val methods: Map<String, CachedSdkMethod>,
    val hookableSignals: List<String> = emptyList(),
    val ambiguousSdkTypes: List<String> = emptyList(),
    val unverifiedSignals: List<String> = emptyList(),
    val callers: List<CachedSdkCallerGroup>,
    val truncatedTargets: List<CachedSdkMethod>,
    val dexCoverage: String = SdkDexCoverage.COMPLETE.name,
    val dexIssues: List<String> = emptyList(),
)

@Serializable
private data class CachedSdkMethod(
    val descriptor: String,
    val dispatch: String,
)

@Serializable
private data class CachedSdkCallerGroup(
    val method: CachedSdkMethod,
    val sites: List<CachedSdkCaller>,
)

@Serializable
private data class CachedSdkCaller(
    val apk: String,
    val dex: String,
    val caller: String,
    val target: String,
)

private fun SdkFacts.toCached(): CachedSdkFacts = CachedSdkFacts(
    present = present.sorted(),
    methods = methods.entries.sortedBy { it.key }.associate { (key, method) ->
        key to method.toCached()
    },
    hookableSignals = hookableSignals.sorted(),
    ambiguousSdkTypes = ambiguousSdkTypes.sorted(),
    unverifiedSignals = unverifiedSignals.sorted(),
    callers = callers.entries
        .sortedWith(compareBy({ it.key.descriptor }, { it.key.dispatch.name }))
        .map { (method, sites) ->
            CachedSdkCallerGroup(
                method = method.toCached(),
                sites = sites.sortedWith(compareBy({ it.caller }, { it.target }, { it.apk }, { it.dex }))
                    .map { CachedSdkCaller(it.apk, it.dex, it.caller, it.target) },
            )
        },
    truncatedTargets = truncatedTargets
        .sortedWith(compareBy({ it.descriptor }, { it.dispatch.name }))
        .map { it.toCached() },
    dexCoverage = dexCoverage.name,
    dexIssues = dexIssues.map { it.name }.sorted(),
)

private fun SdkMethod.toCached() = CachedSdkMethod(descriptor, dispatch.name)

private fun CachedSdkMethod.toMethod(): SdkMethod {
    require(descriptor.contains("->")) { "Invalid cached SDK method descriptor: $descriptor" }
    return SdkMethod(descriptor, SdkDispatch.valueOf(dispatch))
}

private fun CachedSdkFacts.toFacts(apkNames: Set<String>): SdkFacts = SdkFacts().apply {
    present.addAll(this@toFacts.present)
    for ((signal, cachedMethod) in this@toFacts.methods) {
        require(signal in present) { "Cached method missing from present set: $signal" }
        val method = cachedMethod.toMethod()
        val expectedSignal = if (method.dispatch == SdkDispatch.STATIC) {
            "method:${method.descriptor}"
        } else {
            "instance:${method.descriptor}"
        }
        require(signal == expectedSignal) { "Cached method signal mismatch: $signal" }
        methods[signal] = method
    }
    for (signal in present) {
        if (signal.isMethodSignal()) {
            require(signal in methods) { "Cached present method missing metadata: $signal" }
        } else {
            require(signal.startsWith("class:")) { "Invalid cached signal: $signal" }
        }
    }
    for (signal in this@toFacts.hookableSignals) {
        when {
            signal.isMethodSignal() -> require(signal in methods) { "Cached hookable method missing metadata: $signal" }

            signal.startsWith("component:provider:") -> {
                val classSignal = "class:${signal.substringAfterLast(':')}"
                require(classSignal in present) { "Cached hookable provider missing class: $signal" }
            }

            else -> throw IllegalArgumentException("Invalid cached hookable signal: $signal")
        }
        hookableSignals.add(signal)
    }
    for (type in this@toFacts.ambiguousSdkTypes) {
        require(type.startsWith("L") && type.endsWith(";")) { "Invalid cached ambiguous SDK type: $type" }
        ambiguousSdkTypes.add(type)
    }
    for (signal in this@toFacts.unverifiedSignals) {
        require(signal.isMethodSignal() || signal.startsWith("component:provider:")) {
            "Invalid cached unverified signal: $signal"
        }
        unverifiedSignals.add(signal)
    }
    for (group in this@toFacts.callers) {
        require(group.sites.isNotEmpty()) { "Cached caller group must not be empty" }
        val method = group.method.toMethod()
        val targetOwner = method.descriptor.substringBefore("->")
        val targetPrefix = targetOwner.substringBeforeLast('/', "") + "/"
        val sites = group.sites.mapTo(mutableSetOf()) { site ->
            require(site.target == method.descriptor) { "Cached caller target mismatch: ${site.target}" }
            require(site.apk in apkNames) { "Cached caller APK mismatch: ${site.apk}" }
            require(cachedDexEntryPattern.matches(site.dex)) { "Invalid cached caller DEX entry: ${site.dex}" }
            val callerOwner = site.caller.substringBefore("->", "")
            require(
                callerOwner.startsWith("L") &&
                    callerOwner.endsWith(";") &&
                    site.caller.substringAfter("->", "").isNotEmpty(),
            ) { "Invalid cached caller descriptor: ${site.caller}" }
            require(!callerOwner.startsWith(targetPrefix)) { "Cached caller must be external: ${site.caller}" }
            SdkCaller(site.apk, site.dex, site.caller, site.target)
        }
        callers[method] = sites
    }
    for (target in this@toFacts.truncatedTargets) {
        truncatedTargets.add(target.toMethod())
    }
    val parsedCoverage = SdkDexCoverage.valueOf(this@toFacts.dexCoverage)
    require(parsedCoverage != SdkDexCoverage.UNREADABLE) {
        "Unreadable DEX scan must not be reused from cache"
    }
    val parsedIssues = this@toFacts.dexIssues.mapTo(mutableSetOf()) { SdkDexIssue.valueOf(it) }
    require(SdkDexIssue.TRANSIENT_IO_ERROR !in parsedIssues) {
        "Transient DEX I/O failure must not be reused from cache"
    }
    if (parsedCoverage == SdkDexCoverage.COMPLETE) {
        require(parsedIssues.isEmpty()) { "Complete DEX scan cannot carry DEX issues" }
    } else {
        require(parsedIssues.isNotEmpty() && present.isNotEmpty()) {
            "Partial DEX cache entry must carry deterministic issues and matched facts"
        }
    }
    dexCoverage = parsedCoverage
    dexIssues.addAll(parsedIssues)
}

internal fun SdkFacts.isCacheable(): Boolean {
    if (dexCoverage == SdkDexCoverage.UNREADABLE) return false
    if (SdkDexIssue.TRANSIENT_IO_ERROR in dexIssues) return false
    if (dexCoverage == SdkDexCoverage.PARTIAL && present.isEmpty()) return false
    return true
}
