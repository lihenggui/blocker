// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.data.wake

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import com.merxury.blocker.core.data.device.packageRevision
import com.merxury.blocker.core.data.device.packageSigners
import com.merxury.blocker.core.data.device.packageSigningFlags
import com.merxury.blocker.core.database.wake.WakeHistoryDao
import com.merxury.blocker.core.extension.getInstalledPackagesCompat
import com.merxury.blocker.core.extension.getVersionCode
import com.merxury.blocker.core.model.wake.WakeIdentity
import com.merxury.blocker.core.privileged.wake.WakePackageUid
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject

internal data class WakePackageLabel(val uid: Int, val packageName: String, val since: Long)

class WakeIdentityIndex @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val dao: WakeHistoryDao,
) {
    internal fun installedPackages(): List<PackageInfo> = context.packageManager.getInstalledPackagesCompat(0)

    internal fun labels(local: List<PackageInfo>, remote: List<WakePackageUid>, now: Long): Map<Int, List<WakePackageLabel>> {
        val localLabels = local.mapNotNull {
            val uid = it.applicationInfo?.uid ?: return@mapNotNull null
            WakePackageLabel(uid, it.packageName, maxOf(it.firstInstallTime, it.lastUpdateTime).takeIf { time -> time in 1..now } ?: now)
        }
        val otherLabels = remote.map { WakePackageLabel(it.uid, it.packageName, now) }
        return (localLabels + otherLabels).distinctBy { it.uid to it.packageName }.groupBy { it.uid }
    }

    @Suppress("DEPRECATION")
    internal suspend fun refresh(local: List<PackageInfo>, remote: List<WakePackageUid>, now: Long): List<WakeIdentity> {
        val pm = context.packageManager
        val known = dao.identities(now - WAKE_HISTORY_RETENTION_MILLIS).map { it.asModel() }.associateBy { Triple(it.uid, it.packageName, it.revision) }
        val flags = packageSigningFlags
        val result = mutableListOf<WakeIdentity>()
        val pending = ArrayList<WakeIdentity>(20)
        suspend fun record(identity: WakeIdentity) {
            // Keep installed identities cheap to correlate, and checkpoint a large first scan.
            result.add(identity.copy(components = ""))
            pending.add(identity)
            if (pending.size == 20) {
                dao.index(pending.map { it.asEntity() })
                pending.clear()
            }
        }
        for (summary in local) {
            val uid = summary.applicationInfo?.uid ?: continue
            val version = summary.getVersionCode()
            val revision = summary.packageRevision
            val previous = known[Triple(uid, summary.packageName, revision)]
            if (previous != null) {
                record(previous.copy(lastSeen = now))
                continue
            }
            val info = try {
                pm.getPackageInfo(summary.packageName, flags)
            } catch (_: PackageManager.NameNotFoundException) {
                continue
            }
            record(
                WakeIdentity(
                    uid,
                    info.packageName,
                    revision,
                    version,
                    info.packageSigners,
                    "[]",
                    maxOf(info.firstInstallTime, info.lastUpdateTime).takeIf { it in 1..now } ?: now,
                    now,
                ),
            )
        }
        val localKeys = result.map { it.uid to it.packageName }.toSet()
        for (other in remote) {
            if (other.uid to other.packageName in localKeys) continue
            val revision = "profile/${other.version}/${other.apkPath}"
            val prior = known[Triple(other.uid, other.packageName, revision)]
            if (prior != null && prior.signatures.isNotEmpty()) {
                record(prior.copy(lastSeen = now))
                continue
            }
            val archive = packageArchive(other, flags)
            record(
                WakeIdentity(
                    other.uid,
                    other.packageName,
                    revision,
                    other.version ?: -1L,
                    archive?.packageSigners.orEmpty(),
                    "[]",
                    prior?.firstSeen ?: now,
                    now,
                ),
            )
        }
        if (pending.isNotEmpty()) dao.index(pending.map { it.asEntity() })
        return result
    }

    @Suppress("DEPRECATION")
    private fun packageArchive(other: WakePackageUid, flags: Int): PackageInfo? {
        val path = other.apkPath ?: return null
        val info = try {
            context.packageManager.getPackageArchiveInfo(path, flags)
        } catch (e: SecurityException) {
            Timber.w(e, "Cannot read archive metadata for %s", other.packageName)
            return null
        }
        return info?.takeIf { it.packageName == other.packageName }
    }
}
