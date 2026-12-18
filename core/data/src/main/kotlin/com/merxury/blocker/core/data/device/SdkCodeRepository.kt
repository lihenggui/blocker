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
import com.merxury.blocker.core.data.repository.catalog.SdkCatalogVersion
import com.merxury.blocker.core.data.repository.catalog.SdkSnapshotSource
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.extension.getVersionCode
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.sdkhook.contract.RuntimeApkFile
import com.merxury.blocker.core.sdkhook.contract.computeRuntimeTargetIdentity
import com.merxury.blocker.core.system.PlatformPackages
import com.merxury.blocker.core.system.SystemPackageReader
import com.merxury.blocker.core.system.UserNotReachableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private const val MAX_CACHED_DEX_SCANS = 8

/** Static APK evidence. No SDK code is loaded or run. */
sealed interface SdkCodeResult {
    /** Component class names owned exclusively or jointly by any SDK in the active catalog. */
    val reservedComponentClasses: Set<String>

    data class Scanned(
        val matches: List<SdkMatch>,
        val supportedCount: Int,
        val sequence: Long,
        val fresh: Boolean,
        override val reservedComponentClasses: Set<String> = emptySet(),
        /**
         * Live manifest declarations (`component:<type>:<className>`) observed during this scan,
         * or null when manifest declarations were not read or could not be read.
         */
        val declaredComponents: Set<String>? = null,
        /** True when this scan included Dalvik call-site and automatic-startup analysis. */
        val startupScanned: Boolean = false,
        /** Runtime-verifiable target identity (UID + base/split APK metadata) matching the Extension Pack. */
        val runtimeTargetIdentity: String? = null,
        /** Sorted SHA-256 signing certificate digest string for target reinstall detection. */
        val targetSigners: String? = null,
        /** Target firstInstallTime epoch ms observed during this scan. */
        val firstInstallTimeMs: Long? = null,
    ) : SdkCodeResult

    data class Unavailable(
        override val reservedComponentClasses: Set<String> = emptySet(),
    ) : SdkCodeResult
}

fun interface SdkCodeRepository {
    suspend fun scan(app: InstalledApp): SdkCodeResult

    /**
     * Scans [app] for SDK identities and declared components; when [includeStartup] is false,
     * skips Dalvik call-site traversal and startup-provider probes.
     */
    suspend fun scan(app: InstalledApp, includeStartup: Boolean): SdkCodeResult = scan(app)

    /** Component class names owned exclusively or jointly by any SDK in the active catalog. */
    suspend fun reservedComponentClasses(): Set<String> = emptySet()

    /** Emits whenever the installed SDK catalog snapshot or its freshness changes, or null before one is loaded. */
    val catalogVersion: Flow<SdkCatalogVersion?> get() = flowOf(null)
}

@Singleton
internal class LocalSdkCodeRepository internal constructor(
    private val catalog: SdkSnapshotSource,
    private val reader: SystemPackageReader,
    private val io: CoroutineDispatcher,
    private val packages: PlatformPackages,
    private val scanCache: SdkDexScanCache? = null,
    private val scanDex: suspend (List<File>, SdkRuleIndex, Boolean) -> SdkFacts = ::scanSdkFacts,
) : SdkCodeRepository {
    @Inject
    constructor(
        catalog: SdkSnapshotSource,
        reader: SystemPackageReader,
        @Dispatcher(IO) io: CoroutineDispatcher,
        packages: PlatformPackages,
        scanCache: SdkDexScanCache,
    ) : this(catalog, reader, io, packages, scanCache, ::scanSdkFacts)

    private data class DexCacheKey(
        val apkRevision: String,
        val apkPaths: List<String>,
        val catalogRevision: String,
        val includeCallers: Boolean,
    )

    private val cacheLock = Any()
    private val dexCache = object : LinkedHashMap<DexCacheKey, SdkFacts>(MAX_CACHED_DEX_SCANS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<DexCacheKey, SdkFacts>): Boolean = size > MAX_CACHED_DEX_SCANS
    }

    override val catalogVersion: Flow<SdkCatalogVersion?> = catalog.version

    override suspend fun scan(app: InstalledApp): SdkCodeResult = scan(app, includeStartup = true)

    override suspend fun scan(app: InstalledApp, includeStartup: Boolean): SdkCodeResult = withContext(io) {
        var reserved: Set<String> = emptySet()
        try {
            val snapshot = catalog.current() ?: return@withContext SdkCodeResult.Unavailable()
            reserved = snapshot.index.knownComponentClasses
            val apks = packages.sdkApks(app)
            val apkPaths = apks.files.map(File::getPath)
            val cacheKey = apks.revision?.let { DexCacheKey(it, apkPaths, snapshot.catalogRevision, includeStartup) }
            val memoryCached = cacheKey?.let { key ->
                synchronized(cacheLock) {
                    dexCache[key] ?: if (!includeStartup) dexCache[key.copy(includeCallers = true)] else null
                }
            }
            val diskCached = if (memoryCached == null && cacheKey != null) {
                scanCache?.read(app.key, cacheKey.apkRevision, apkPaths, snapshot.catalogRevision, includeStartup)
            } else {
                null
            }
            val evidence = memoryCached ?: diskCached ?: scanDex(apks.files, snapshot.index, includeStartup)
            val identities = SdkCodeMatches(snapshot.index, evidence, includeStartup)
            val manifest = identities.manifestTargets.read(app.key, apks.enabled, reader, packages)
            val matches = identities.resolve(app.key, manifest, apks.revision, snapshot.recognitionRevision)
            currentCoroutineContext().ensureActive()
            if (apks != packages.sdkApks(app)) throw IOException("APK set changed during scan")
            val current = catalog.current()
            if (current == null || current.catalogRevision != snapshot.catalogRevision || (snapshot.fresh && !current.fresh)) {
                if (current != null) reserved = current.index.knownComponentClasses
                throw IOException("SDK catalog changed during scan")
            }
            if (cacheKey != null) {
                if (memoryCached == null) {
                    synchronized(cacheLock) { dexCache[cacheKey] = evidence }
                }
                if (memoryCached == null && diskCached == null) {
                    scanCache?.write(app, cacheKey.apkRevision, apkPaths, snapshot.catalogRevision, includeStartup, evidence)
                }
            }
            SdkCodeResult.Scanned(
                matches = matches,
                supportedCount = current.index.rules.size,
                sequence = current.sequence,
                fresh = snapshot.fresh,
                reservedComponentClasses = current.index.knownComponentClasses,
                declaredComponents = if (manifest.declarationsReadable && manifest.declaredRead) manifest.allDeclared else null,
                startupScanned = includeStartup,
                runtimeTargetIdentity = apks.runtimeTargetIdentity,
                targetSigners = apks.signers.takeIf { it.isNotBlank() },
                firstInstallTimeMs = apks.firstInstallTimeMs,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: PackageManager.NameNotFoundException) {
            unavailable(app, e, reserved)
        } catch (e: UserNotReachableException) {
            unavailable(app, e, reserved)
        } catch (e: IOException) {
            unavailable(app, e, reserved)
        } catch (e: RuntimeException) {
            // Both dexlib and the platform reader report some malformed inputs as runtime errors.
            unavailable(app, e, reserved)
        }
    }

    override suspend fun reservedComponentClasses(): Set<String> = withContext(io) {
        catalog.current()?.index?.knownComponentClasses.orEmpty()
    }

    private fun unavailable(app: InstalledApp, error: Exception, reserved: Set<String>): SdkCodeResult {
        Timber.w(error, "Cannot scan SDKs for %s", app.key)
        return SdkCodeResult.Unavailable(reservedComponentClasses = reserved)
    }
}

/** The scanner compares this metadata before and after the scan to detect app updates. */
internal data class SdkApks(
    val files: List<File>,
    val revision: String?,
    val metadata: List<String>,
    val enabled: Boolean,
    val runtimeTargetIdentity: String?,
    val signers: String,
    val firstInstallTimeMs: Long,
)

internal suspend fun PlatformPackages.sdkApks(app: InstalledApp): SdkApks {
    val info = packageInfo(app.key.packageName, packageSigningFlags, app.key.userId)
    val installed = info.applicationInfo ?: throw IOException("Missing APK information")
    val base = installed.sourceDir
    if (base.isNullOrBlank() || app.apkPath != base || info.packageName != app.key.packageName ||
        info.getVersionCode() != app.versionCode || info.lastUpdateTime != app.lastUpdateTime.toEpochMilliseconds() ||
        info.firstInstallTime != app.firstInstallTime.toEpochMilliseconds() || (app.uid != null && app.uid != installed.uid)
    ) {
        throw IOException("Stale SDK scan request")
    }
    val paths = listOf(base) + installed.splitSourceDirs.orEmpty().sorted()
    if (paths.size > 256 || paths.any { it.isBlank() } || paths.distinct().size != paths.size) throw IOException("Invalid split APKs")
    val files = paths.map(::File)
    val signers = info.packageSigners
    val runtimeTargetIdentity = computeRuntimeTargetIdentity(
        targetUid = installed.uid,
        apkFiles = files.map { file ->
            RuntimeApkFile(name = file.name, length = file.length(), lastModified = file.lastModified())
        },
    )
    val metadata = listOf(
        signers,
        app.key.packageName,
        app.key.userId.value.toString(),
        installed.uid.toString(),
        info.firstInstallTime.toString(),
        info.lastUpdateTime.toString(),
        app.versionCode.toString(),
    ) + files.flatMap { listOf(it.name, it.length().toString(), it.lastModified().toString()) }
    val revision = if (signers.isNotBlank()) Json.encodeToString(metadata).encodeToByteArray().hexDigest() else null
    return SdkApks(
        files = files,
        revision = revision,
        metadata = metadata,
        enabled = installed.enabled,
        runtimeTargetIdentity = runtimeTargetIdentity,
        signers = signers,
        firstInstallTimeMs = info.firstInstallTime,
    )
}
