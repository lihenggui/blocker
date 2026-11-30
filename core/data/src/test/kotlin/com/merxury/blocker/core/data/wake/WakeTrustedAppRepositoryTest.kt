// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.data.wake

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.database.wake.WakeTrustedAppDao
import com.merxury.blocker.core.database.wake.WakeTrustedAppEntity
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.system.AppEnabledSetting
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.testing.repository.device.FakeInstalledAppRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.time.Instant

class WakeTrustedAppRepositoryTest {
    private val dao = InMemoryWakeTrustedAppDao()
    private val installedApps = FakeInstalledAppRepository()
    private val signers = mutableMapOf("example.app" to "signer-v1")
    private val repository = LocalWakeTrustedAppRepository(dao, installedApps, { signers[it] }, Dispatchers.Unconfined)

    @Test
    fun givenInstalledApp_whenTrustingUpdatingAndReinstallingWithNewSigner_thenTrustFollowsSignerIdentity() = runTest {
        installedApps.sendApps(listOf(app("example.app", version = 1)))

        assertThat(repository.setTrusted("example.app", true)).isTrue()
        assertThat(repository.trustedPackages.first()).containsExactly("example.app")
        assertThat(repository.isTrusted("example.app").first()).isTrue()

        // Updating with the same signer preserves trust.
        installedApps.sendApps(listOf(app("example.app", version = 2)))
        assertThat(repository.isTrusted("example.app").first()).isTrue()

        // Uninstalling removes effective trust immediately.
        installedApps.sendApps(emptyList())
        assertThat(repository.trustedPackages.first()).isEmpty()
        assertThat(repository.isTrusted("example.app").first()).isFalse()

        // Reinstalling the same package name with a different signer does not inherit trust,
        // and expectedSigners rejects restoring trust onto the replacement APK.
        signers["example.app"] = "signer-v2"
        installedApps.sendApps(listOf(app("example.app", version = 3)))
        assertThat(repository.trustedPackages.first()).isEmpty()
        assertThat(repository.isTrusted("example.app").first()).isFalse()
        assertThat(repository.setTrusted("example.app", true, expectedSigners = "signer-v1")).isFalse()
        assertThat(repository.isTrusted("example.app").first()).isFalse()
        assertThat(repository.setTrusted("example.app", true, expectedSigners = "signer-v2")).isTrue()
        assertThat(repository.isTrusted("example.app").first()).isTrue()
    }

    @Test
    fun givenUninstalledAppOrDaoFailure_whenSettingTrust_thenReturnsFalseAndPropagatesCancellation() = runTest {
        assertThat(repository.setTrusted("missing.app", true)).isFalse()
        assertThat(dao.entries.value).isEmpty()

        dao.failure = IllegalStateException("disk full")
        assertThat(repository.setTrusted("example.app", true)).isFalse()

        dao.failure = CancellationException("cancelled")
        assertThrows(CancellationException::class.java) {
            kotlinx.coroutines.runBlocking { repository.setTrusted("example.app", true) }
        }
    }

    private fun app(packageName: String, version: Long) = InstalledApp(
        key = AppKey(packageName, UserId.SYSTEM),
        uid = 10123,
        label = packageName,
        versionName = "$version.0",
        versionCode = version,
        isSystem = false,
        enabled = true,
        enabledSetting = AppEnabledSetting.DEFAULT,
        apkPath = "/apk/$packageName",
        dataDir = null,
        firstInstallTime = Instant.fromEpochMilliseconds(0),
        lastUpdateTime = Instant.fromEpochMilliseconds(0),
        minSdk = 24,
        targetSdk = 36,
    )

    private class InMemoryWakeTrustedAppDao : WakeTrustedAppDao {
        val entries = MutableStateFlow<Map<String, WakeTrustedAppEntity>>(emptyMap())
        var failure: Throwable? = null

        override fun observeAll(): Flow<List<WakeTrustedAppEntity>> = entries.map { it.values.sortedBy(WakeTrustedAppEntity::packageName) }

        override fun observe(packageName: String): Flow<WakeTrustedAppEntity?> = entries.map { it[packageName] }

        override suspend fun trust(entry: WakeTrustedAppEntity) {
            failure?.let {
                failure = null
                throw it
            }
            entries.update { it + (entry.packageName to entry) }
        }

        override suspend fun untrust(packageName: String) {
            failure?.let {
                failure = null
                throw it
            }
            entries.update { it - packageName }
        }
    }
}
