// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.data.device

import android.content.pm.PackageManager
import com.merxury.blocker.core.data.repository.catalog.SdkSnapshotSource
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.extension.getVersionCode
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.model.system.getOrNull
import com.merxury.blocker.core.system.PlatformPackages
import com.merxury.blocker.core.system.SystemPackageReader
import com.merxury.blocker.core.system.UserNotReachableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject

/** Static APK evidence. No SDK code is loaded or run. */
sealed interface SdkCodeResult {
    data class Scanned(
        val matches: List<SdkMatch>,
        val supportedCount: Int,
        val sequence: Long,
        val fresh: Boolean,
    ) : SdkCodeResult

    data object Unavailable : SdkCodeResult
}

fun interface SdkCodeRepository {
    suspend fun scan(app: InstalledApp): SdkCodeResult
}

internal class LocalSdkCodeRepository @Inject constructor(
    private val catalog: SdkSnapshotSource,
    private val reader: SystemPackageReader,
    @Dispatcher(IO) private val io: CoroutineDispatcher,
    private val packages: PlatformPackages,
) : SdkCodeRepository {
    override suspend fun scan(app: InstalledApp): SdkCodeResult = withContext(io) {
        try {
            val snapshot = catalog.current() ?: return@withContext SdkCodeResult.Unavailable
            val apks = packages.sdkApks(app)
            val evidence = scanSdkFacts(apks.files, snapshot.index)
            if (snapshot.index.needsManifest && evidence.present.isNotEmpty()) {
                recordDeclarations(app, snapshot.index, evidence)
            }
            val matches = snapshot.index.match(app.key, evidence, apks.revision, snapshot.recognitionRevision)
            currentCoroutineContext().ensureActive()
            if (apks != packages.sdkApks(app)) throw IOException("APK set changed during scan")
            if (catalog.current() !== snapshot) throw IOException("SDK catalog changed during scan")
            SdkCodeResult.Scanned(matches, snapshot.index.rules.size, snapshot.sequence, snapshot.fresh)
        } catch (e: CancellationException) {
            throw e
        } catch (e: PackageManager.NameNotFoundException) {
            unavailable(app, e)
        } catch (e: UserNotReachableException) {
            unavailable(app, e)
        } catch (e: IOException) {
            unavailable(app, e)
        } catch (e: RuntimeException) {
            // Both dexlib and the platform reader report some malformed inputs as runtime errors.
            unavailable(app, e)
        }
    }

    /** Merge the platform's resolved view for the selected user with declarations across all DEX files. */
    internal suspend fun recordDeclarations(app: InstalledApp, index: SdkRuleIndex, evidence: SdkFacts) {
        val declarations = reader.declarations(app.key).getOrNull() ?: throw IOException("Unavailable component declarations")
        for (item in declarations) {
            if (item.id.packageName != app.key.packageName) throw IOException("Mismatched component package")
            val fact = "component:${item.type.name.lowercase()}:${item.id.className}"
            if (fact in index.facts) evidence.present.add(fact)
        }
        val initializers = index.facts.filter { it.startsWith("initializer:") }
        if (initializers.isEmpty()) return
        val flags = PackageManager.GET_PROVIDERS or PackageManager.GET_META_DATA or PackageManager.MATCH_DISABLED_COMPONENTS or
            PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE
        val info = packages.packageInfo(app.key.packageName, flags, app.key.userId)
        if (info.packageName != app.key.packageName) throw IOException("Mismatched provider package")
        for (provider in info.providers.orEmpty()) {
            if (!provider.enabled || provider.name != "androidx.startup.InitializationProvider") continue
            if (provider.packageName != app.key.packageName) throw IOException("Mismatched startup provider")
            val metadata = provider.metaData ?: continue
            for (fact in initializers) {
                if (metadata.getString(fact.substringAfter(':')) == "androidx.startup") evidence.present.add(fact)
            }
        }
    }

    private fun unavailable(app: InstalledApp, error: Exception): SdkCodeResult {
        Timber.w(error, "Cannot scan SDKs for %s", app.key)
        return SdkCodeResult.Unavailable
    }
}

/** Metadata for rejecting stale scans. A control adapter must independently verify the actual bytes. */
internal data class SdkApks(val files: List<File>, val revision: String?, val metadata: List<String>)

/** Re-read in the selected profile before and after scanning, including unchanged version codes. */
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
    return SdkApks(files, revision, metadata)
}
