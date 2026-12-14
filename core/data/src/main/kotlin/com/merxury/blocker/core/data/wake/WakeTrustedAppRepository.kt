// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.data.wake

import android.content.Context
import android.content.pm.PackageManager
import com.merxury.blocker.core.data.device.InstalledAppRepository
import com.merxury.blocker.core.data.device.packageSigners
import com.merxury.blocker.core.data.device.packageSigningFlags
import com.merxury.blocker.core.database.wake.WakeTrustedAppDao
import com.merxury.blocker.core.database.wake.WakeTrustedAppEntity
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.model.component.UserId
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** Persists apps the user explicitly trusts so background alerts ignore them. */
interface WakeTrustedAppRepository {
    val trustedPackages: Flow<Set<String>>

    fun isTrusted(packageName: String): Flow<Boolean>

    /** Returns the persisted signer digest previously approved for [packageName], or null. */
    suspend fun trustedSigners(packageName: String): String?

    /**
     * Returns true if the trust change was persisted, or false if the app is absent, its signers
     * no longer match [expectedSigners], or the write failed.
     */
    suspend fun setTrusted(packageName: String, trusted: Boolean, expectedSigners: String? = null): Boolean
}

internal fun interface WakePackageSignerReader {
    fun signers(packageName: String): String?
}

@Singleton
internal class PackageManagerWakeSignerReader @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : WakePackageSignerReader {
    @Suppress("DEPRECATION")
    override fun signers(packageName: String): String? = try {
        context.packageManager.getPackageInfo(packageName, packageSigningFlags).packageSigners.takeIf { it.isNotEmpty() }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}

@Singleton
internal class LocalWakeTrustedAppRepository @Inject constructor(
    private val dao: WakeTrustedAppDao,
    private val installedApps: InstalledAppRepository,
    private val signerReader: WakePackageSignerReader,
    @Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
) : WakeTrustedAppRepository {
    override val trustedPackages: Flow<Set<String>> = combine(
        dao.observeAll(),
        installedApps.apps(UserId.SYSTEM),
    ) { entries, apps ->
        val installedByPackage = apps.associateBy { it.key.packageName }
        entries.mapNotNullTo(mutableSetOf()) { entry ->
            entry.packageName.takeIf { it in installedByPackage && matchesSigner(entry) }
        }
    }.distinctUntilChanged().flowOn(ioDispatcher)

    override fun isTrusted(packageName: String): Flow<Boolean> = combine(
        dao.observe(packageName),
        installedApps.apps(UserId.SYSTEM),
    ) { entry, apps ->
        entry != null && apps.any { it.key.packageName == packageName } && matchesSigner(entry)
    }.distinctUntilChanged().flowOn(ioDispatcher)

    override suspend fun trustedSigners(packageName: String): String? = withContext(ioDispatcher) {
        dao.observe(packageName).first()?.signers?.takeIf { it.isNotEmpty() }
    }

    override suspend fun setTrusted(packageName: String, trusted: Boolean, expectedSigners: String?): Boolean = withContext(ioDispatcher) {
        try {
            if (trusted) {
                val signers = signerReader.signers(packageName) ?: return@withContext false
                if (expectedSigners != null && signers != expectedSigners) return@withContext false
                dao.trust(WakeTrustedAppEntity(packageName, signers))
            } else {
                dao.untrust(packageName)
            }
            true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.w(e, "Failed to update trust state for %s (trusted=%s)", packageName, trusted)
            false
        }
    }

    private fun matchesSigner(entry: WakeTrustedAppEntity): Boolean = entry.signers.isNotEmpty() && signerReader.signers(entry.packageName) == entry.signers
}
