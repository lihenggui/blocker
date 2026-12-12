// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.data.device

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Bundle
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.data.repository.catalog.SdkSnapshot
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkVariant
import com.merxury.blocker.core.system.LocalPlatformPackages
import com.merxury.blocker.core.system.PlatformPackages
import com.merxury.blocker.core.system.UserNotReachableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SdkCodeRepositoryTest {
    @get:Rule
    val temp = TemporaryFolder()
    private val context get() = RuntimeEnvironment.getApplication()
    private val work = UserId(10)
    private val snapshot = SdkSnapshot(SdkRuleIndex(emptyList()), 1, "test", true, 1)

    private fun packages(read: (UserId) -> PackageInfo): PlatformPackages = object : PlatformPackages by LocalPlatformPackages(context) {
        override suspend fun packageInfo(packageName: String, flags: Int, user: UserId) = read(user)
    }

    private fun signer(value: Byte) = SigningInfo().also {
        shadowOf(it).setSignatures(arrayOf(Signature(byteArrayOf(value))))
    }

    private fun info(base: String) = PackageInfo().apply {
        packageName = "sample.app"
        longVersionCode = 1L
        signingInfo = signer(1)
        firstInstallTime = 1_000
        lastUpdateTime = 2_000
        applicationInfo = ApplicationInfo().apply {
            sourceDir = base
            uid = checkNotNull(installedApp("sample.app", work).uid)
        }
    }

    @Test
    fun givenNoCatalog_whenScanning_thenSkipsPackageLookup() = runTest {
        val repository = LocalSdkCodeRepository(
            { null },
            FakeSystem(),
            StandardTestDispatcher(testScheduler),
            packages { throw AssertionError("No package lookup needed") },
        )

        assertThat(repository.scan(installedApp("sample.app", work))).isEqualTo(SdkCodeResult.Unavailable)
    }

    @Test
    fun givenEmptyCatalog_whenCollectingFacts_thenDoesNotOpenTheApk() = runTest {
        val facts = scanSdkFacts(listOf(temp.root.resolve("unavailable.apk")), snapshot.index)

        assertThat(facts.present).isEmpty()
    }

    @Test
    fun givenSelectedProfile_whenScanning_thenReadsOnlyThatProfileAndRechecks() = runTest {
        val base = temp.newFile("base.apk")
        ZipOutputStream(base.outputStream()).close()
        val app = installedApp("sample.app", work).copy(apkPath = base.path)
        val reads = mutableListOf<UserId>()
        val repository = LocalSdkCodeRepository(
            { snapshot },
            FakeSystem(),
            StandardTestDispatcher(testScheduler),
            packages { user ->
                reads.add(user)
                info(base.path)
            },
        )

        val result = repository.scan(app)

        assertThat(result).isInstanceOf(SdkCodeResult.Scanned::class.java)
        assertThat((result as SdkCodeResult.Scanned).matches).isEmpty()
        assertThat(result.fresh).isTrue()
        assertThat(reads).containsExactly(work, work)
    }

    @Test
    fun givenSameVersionAndPaths_whenReinstalledOrModified_thenInvalidatesTheScan() = runTest {
        val base = temp.newFile("base.apk")
        val app = installedApp("sample.app", work).copy(apkPath = base.path)
        val state = info(base.path)
        val platform = packages { state }
        val before = platform.sdkApks(app)
        assertThat(platform.sdkApks(app)).isEqualTo(before)
        assertThat(before.revision).isNotNull()
        state.signingInfo = signer(2)
        val changedSigner = platform.sdkApks(app)
        assertThat(changedSigner.revision).isNotEqualTo(before.revision)
        state.firstInstallTime += 1
        val reinstalled = app.copy(firstInstallTime = kotlin.time.Instant.fromEpochMilliseconds(state.firstInstallTime))
        val after = platform.sdkApks(reinstalled)
        assertThat(after.revision).isNotEqualTo(changedSigner.revision)
        base.appendBytes(byteArrayOf(1))
        assertThat(platform.sdkApks(reinstalled).revision).isNotEqualTo(after.revision)
    }

    @Test
    fun givenChangedSplitsDuringScan_whenCompleting_thenDiscardsTheResult() = runTest {
        val base = temp.newFile("base.apk")
        ZipOutputStream(base.outputStream()).close()
        val app = installedApp("sample.app", work).copy(apkPath = base.path)
        var reads = 0
        val repository = LocalSdkCodeRepository(
            { snapshot },
            FakeSystem(),
            StandardTestDispatcher(testScheduler),
            packages {
                info(base.path).apply {
                    if (++reads == 2) applicationInfo?.splitSourceDirs = arrayOf("added.apk")
                }
            },
        )

        assertThat(repository.scan(app)).isEqualTo(SdkCodeResult.Unavailable)
        assertThat(reads).isEqualTo(2)
    }

    @Test
    fun givenChangedCatalogDuringScan_whenCompleting_thenRejectsOldEvidence() = runTest {
        val base = temp.newFile("base.apk")
        ZipOutputStream(base.outputStream()).close()
        val app = installedApp("sample.app", work).copy(apkPath = base.path)
        var current = snapshot
        var reads = 0
        val repository = LocalSdkCodeRepository(
            { current },
            FakeSystem(),
            StandardTestDispatcher(testScheduler),
            packages {
                if (++reads == 2) current = snapshot.copy(sequence = 2)
                info(base.path)
            },
        )

        assertThat(repository.scan(app)).isEqualTo(SdkCodeResult.Unavailable)
    }

    @Test
    fun givenProfileSpecificComponents_whenResolving_thenKeepsOnlyVerifiedStartupMetadata() = runTest {
        val app = installedApp("sample.app", work)
        val system = FakeSystem().apply { install(app, declaration("Events", ComponentType.SERVICE, "sample.app")) }
        val target = "initializer:sample.app.Init"
        val service = "component:service:sample.app.Events"
        val variant = SdkVariant(listOf("class:sample.app.Init", target))
        val rule = SdkRule("example", "Example", "analytics", variants = mapOf("v1" to variant), components = listOf(service))
        val index = SdkRuleIndex(listOf(rule))
        val provider = ProviderInfo().apply {
            packageName = app.key.packageName
            name = "androidx.startup.InitializationProvider"
            enabled = true
            metaData = Bundle().apply { putString("sample.app.Init", "androidx.startup") }
        }
        val repository = LocalSdkCodeRepository(
            { snapshot },
            system,
            StandardTestDispatcher(testScheduler),
            packages { user ->
                assertThat(user).isEqualTo(work)
                info("base.apk").apply { providers = arrayOf(provider) }
            },
        )
        val facts = SdkFacts()
        repository.recordDeclarations(app, index, facts)
        assertThat(facts.present).containsExactly(service, target)
        provider.enabled = false
        val disabled = SdkFacts()
        repository.recordDeclarations(app, index, disabled)
        assertThat(disabled.present).containsExactly(service)
    }

    @Test
    fun givenUnreadableProfile_whenScanning_thenDoesNotFallBackToOwner() = runTest {
        val app = installedApp("sample.app", work)
        val repository = LocalSdkCodeRepository(
            { snapshot },
            FakeSystem(),
            StandardTestDispatcher(testScheduler),
            packages { user ->
                assertThat(user).isEqualTo(work)
                throw UserNotReachableException(user)
            },
        )
        assertThat(repository.scan(app)).isEqualTo(SdkCodeResult.Unavailable)
    }

    @Test
    fun givenCancelledLookup_whenScanning_thenPropagatesCancellation() = runTest {
        val repository = LocalSdkCodeRepository(
            { snapshot },
            FakeSystem(),
            StandardTestDispatcher(testScheduler),
            packages {
                throw CancellationException("cancelled")
            },
        )
        val result = runCatching { repository.scan(installedApp("sample.app", work)) }

        assertThat(result.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
    }
}
