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

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Bundle
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.data.repository.catalog.SdkSnapshot
import com.merxury.blocker.core.data.sdkhook.evaluateSdkHookEligibility
import com.merxury.blocker.core.database.cache.ComponentCacheDatabase
import com.merxury.blocker.core.database.cache.DeviceUserEntity
import com.merxury.blocker.core.database.cache.SdkDexScanCacheEntity
import com.merxury.blocker.core.database.cache.asEntity
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.sdk.SdkDexCoverage
import com.merxury.blocker.core.model.sdk.SdkDexIssue
import com.merxury.blocker.core.model.sdk.SdkEvidence
import com.merxury.blocker.core.model.sdk.SdkHookEligibility
import com.merxury.blocker.core.model.sdk.SdkHookTargetMode
import com.merxury.blocker.core.model.sdk.SdkInitSpec
import com.merxury.blocker.core.model.sdk.SdkMatchClause
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkStartup
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.model.system.UserKind
import com.merxury.blocker.core.system.LocalPlatformPackages
import com.merxury.blocker.core.system.PlatformPackages
import com.merxury.blocker.core.system.UserNotReachableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.jf.dexlib2.Opcode
import org.jf.dexlib2.immutable.ImmutableMethod
import org.jf.dexlib2.immutable.ImmutableMethodImplementation
import org.jf.dexlib2.immutable.instruction.ImmutableInstruction10x
import org.jf.dexlib2.immutable.instruction.ImmutableInstruction35c
import org.jf.dexlib2.immutable.reference.ImmutableMethodReference
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Locale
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

        assertThat(repository.scan(installedApp("sample.app", work))).isEqualTo(SdkCodeResult.Unavailable())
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

        assertThat(repository.scan(app)).isEqualTo(SdkCodeResult.Unavailable())
        assertThat(reads).isEqualTo(2)
    }

    @Test
    fun givenMetadataOnlyCatalogUpdateDuringScan_whenCompleting_thenSucceedsWithLatestSequence() = runTest {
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

        val result = repository.scan(app) as SdkCodeResult.Scanned
        assertThat(result.sequence).isEqualTo(2L)
    }

    @Test
    fun givenChangedSdkDigestDuringScan_whenCompleting_thenRejectsOldEvidence() = runTest {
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
                if (++reads == 2) current = snapshot.copy(sequence = 2, digest = "updated-sdks-digest")
                info(base.path)
            },
        )

        assertThat(repository.scan(app)).isEqualTo(SdkCodeResult.Unavailable())
    }

    @Test
    fun givenSharedProvider_whenMatching_thenRequiresIndependentIdentityAndManifest() = runTest {
        val app = installedApp("sample.app", work)
        val shared = "component:provider:sample.app.Common"
        fun rule(name: String) = SdkRule(
            id = name,
            name = name,
            match = listOf(SdkMatchClause(listOf("class:sample.sdk.$name"))),
            sharedComponents = listOf(shared),
        )
        val index = SdkRuleIndex(listOf(rule("one"), rule("two")))
        val facts = SdkFacts().apply { present.add("class:sample.app.Common") }
        val system = FakeSystem().apply { install(app, declaration("Common", ComponentType.PROVIDER, "sample.app")) }
        val platform = packages { error("A shared component cannot establish an SDK startup path") }
        val manifest = SdkManifest(components = setOf(shared), automatic = setOf(shared))
        assertThat(SdkCodeMatches(index, facts).resolve(app.key, manifest)).isEmpty()

        facts.present.add("class:sample.sdk.one")
        val matches = SdkCodeMatches(index, facts)
        assertThat(matches.resolve(app.key, SdkManifest()).single().sharedComponents).isEmpty()
        assertThat(matches.resolve(app.key, SdkManifest(unreadable = setOf(shared))).single().metadataReadable).isFalse()
        val observed = matches.manifestTargets.read(app.key, true, system, platform)
        val match = matches.resolve(app.key, observed).single()
        assertThat(match.sdkId).isEqualTo("one")
        assertThat(match.components).isEmpty()
        assertThat(match.initialization).isEmpty()
        assertThat(match.sharedComponents.single().key.id.className).isEqualTo("sample.app.Common")
    }

    @Test
    fun givenProfileSpecificComponents_whenResolving_thenKeepsOnlyVerifiedStartupMetadata() = runTest {
        val app = installedApp("sample.app", work)
        val startup = declaration("Startup", ComponentType.PROVIDER, "sample.app").copy(
            id = ComponentId("sample.app", "androidx.startup.InitializationProvider"),
        )
        val system = FakeSystem().apply { install(app, declaration("Events", ComponentType.SERVICE, "sample.app"), startup) }
        val target = "initializer:sample.app.Init"
        val service = "component:service:sample.app.Events"
        val request = SdkManifestRequest(setOf(service), setOf(target))
        val provider = ProviderInfo().apply {
            packageName = app.key.packageName
            name = startup.id.className
            enabled = true
            metaData = Bundle().apply { putString("sample.app.Init", "androidx.startup") }
        }
        val platform = packages { user ->
            assertThat(user).isEqualTo(work)
            info("base.apk").apply { providers = arrayOf(provider) }
        }
        suspend fun read() = request.read(app.key, true, system, platform)

        assertThat(read().automatic).containsExactly(target)
        provider.metaData = null
        assertThat(read().automatic).isEmpty()
        provider.metaData = Bundle().apply { putString("sample.app.Init", "androidx.startup") }
        system.put(work, startup, PmSetting.DISABLED)
        val disabled = read()
        assertThat(disabled.components).containsExactly(service)
        assertThat(disabled.automatic).isEmpty()
        assertThat(disabled.unreadable).isEmpty()
        assertThat(disabled.declaredRead).isTrue()
        assertThat(disabled.allDeclared).containsExactly(service, "component:provider:${startup.id.className}")
        system.put(work, startup, PmSetting.UNKNOWN)
        assertThat(read().unreadable).containsExactly(target)
        system.put(work, startup, PmSetting.DEFAULT)
        val broken = packages { throw SecurityException("metadata unavailable") }
        val partial = request.read(app.key, true, system, broken)
        assertThat(partial.components).containsExactly(service)
        assertThat(partial.unreadable).containsExactly(target)
        val cancelled = packages { throw CancellationException("cancelled metadata") }
        val result = runCatching { request.read(app.key, true, system, cancelled) }
        assertThat(result.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
    }

    @Test
    @Config(qualifiers = "tr-rTR")
    fun givenDisabledProvider_whenResolving_thenPreservesOwnershipAndRespectsPerUserOverrides() = runTest {
        assertThat(Locale.getDefault().language).isEqualTo("tr")
        val base = temp.sdkApk(sdkDefinition(type = "Lsample/app/Core;"), sdkDefinition(type = "Lsample/app/Init;"))
        val app = installedApp("sample.app", work).copy(apkPath = base.path)
        val provider = declaration("Init", ComponentType.PROVIDER, "sample.app").copy(enabledInManifest = false)
        val system = FakeSystem().apply { install(app, provider) }
        val target = "component:provider:sample.app.Init"
        val clause = SdkMatchClause(listOf("class:sample.app.Core"), listOf(SdkInitSpec(SdkStartup.AUTOMATIC, target)))
        val rule = SdkRule("example", name = "Example", match = listOf(clause), components = listOf(target))
        val installed = info(base.path)
        val catalog = snapshot.copy(index = SdkRuleIndex(listOf(rule)))
        val repository = LocalSdkCodeRepository(
            { catalog },
            system,
            StandardTestDispatcher(testScheduler),
            packages { user ->
                assertThat(user).isEqualTo(work)
                installed
            },
        )
        suspend fun read() = (repository.scan(app) as SdkCodeResult.Scanned).matches.single()

        val readableScan = repository.scan(app) as SdkCodeResult.Scanned
        assertThat(readableScan.declaredComponents).containsExactly(target)
        assertThat(readableScan.matches.single().components.single().key.userId).isEqualTo(work)
        assertThat(readableScan.matches.single().initialization).isEmpty()
        system.put(work, provider, PmSetting.ENABLED)
        assertThat(read().initialization).hasSize(1)
        installed.applicationInfo?.enabled = false
        assertThat(read().initialization).isEmpty()
        installed.applicationInfo?.enabled = true
        system.put(work, provider, PmSetting.DISABLED)
        assertThat(read().initialization).isEmpty()
        assertThat(read().components).hasSize(1)
        system.pmFailures["sample.app"] = ReadFailure.ChannelUnavailable
        val missingSetting = read()
        assertThat(missingSetting.components).hasSize(1)
        assertThat(missingSetting.metadataReadable).isFalse()
        system.pmFailures["sample.app"] = ReadFailure.UserNotReachable(work)
        assertThat(repository.scan(app)).isEqualTo(SdkCodeResult.Unavailable(setOf("sample.app.Init")))
        system.declarationFailures["sample.app"] = ReadFailure.ManifestUnreadable("sample.app")
        val partialScan = repository.scan(app) as SdkCodeResult.Scanned
        assertThat(partialScan.declaredComponents).isNull()
        val partial = partialScan.matches.single()
        assertThat(partial.sdkId).isEqualTo("example")
        assertThat(partial.metadataReadable).isFalse()
        assertThat(partial.initialization).isEmpty()
        system.declarationFailures["sample.app"] = ReadFailure.PackageNotFound(app.key)
        assertThat(repository.scan(app)).isEqualTo(SdkCodeResult.Unavailable(setOf("sample.app.Init")))
    }

    @Test
    fun givenLossOfAccessDuringMetadataRead_whenScanning_thenInvalidatesTheEntireResult() = runTest {
        val base = temp.sdkApk(sdkDefinition(type = "Lsample/app/Core;"), sdkDefinition(type = "Lsample/app/Init;"))
        val app = installedApp("sample.app", work).copy(apkPath = base.path)
        val startup = declaration("Startup", ComponentType.PROVIDER, "sample.app").copy(
            id = ComponentId("sample.app", "androidx.startup.InitializationProvider"),
        )
        val system = FakeSystem().apply { install(app, startup) }
        val target = SdkInitSpec(SdkStartup.AUTOMATIC, "initializer:sample.app.Init")
        val clause = SdkMatchClause(listOf("class:sample.app.Core"), listOf(target))
        val rule = SdkRule("example", name = "Example", match = listOf(clause))
        val catalog = snapshot.copy(index = SdkRuleIndex(listOf(rule)))
        val platform = object : PlatformPackages by LocalPlatformPackages(context) {
            override suspend fun packageInfo(packageName: String, flags: Int, user: UserId): PackageInfo {
                if (flags and android.content.pm.PackageManager.GET_META_DATA != 0) throw UserNotReachableException(user)
                return info(base.path)
            }
        }
        val repository = LocalSdkCodeRepository({ catalog }, system, StandardTestDispatcher(testScheduler), platform)

        assertThat(repository.scan(app)).isEqualTo(SdkCodeResult.Unavailable())
        assertThat(system.reads("pm ")).isEqualTo(1)
    }

    @Test
    fun givenMissingStartupClass_whenScanning_thenSkipsManifestReadsForThatPath() = runTest {
        val base = temp.sdkApk(sdkDefinition(type = "Lsample/app/Core;"))
        val app = installedApp("sample.app", work).copy(apkPath = base.path)
        val system = FakeSystem()
        val target = SdkInitSpec(SdkStartup.AUTOMATIC, "initializer:sample.app.Missing")
        val clause = SdkMatchClause(listOf("class:sample.app.Core"), listOf(target))
        val rule = SdkRule("example", name = "Example", match = listOf(clause))
        val catalog = snapshot.copy(index = SdkRuleIndex(listOf(rule)))
        val repository = LocalSdkCodeRepository({ catalog }, system, StandardTestDispatcher(testScheduler), packages { info(base.path) })

        val match = (repository.scan(app) as SdkCodeResult.Scanned).matches.single()

        assertThat(match.metadataReadable).isTrue()
        assertThat(match.initialization).isEmpty()
        assertThat(system.reads("declarations ")).isEqualTo(0)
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
        assertThat(repository.scan(app)).isEqualTo(SdkCodeResult.Unavailable())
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

    @Test
    fun givenRepeatedScanOfUnchangedApp_whenScanning_thenReusesCachedDexFactsAndRereadsManifest() = runTest {
        val base = temp.sdkApk(sdkDefinition(type = "Lsample/app/Core;"), sdkDefinition(type = "Lsample/app/InitProvider;"))
        val app = installedApp("sample.app", work).copy(apkPath = base.path)
        val provider = declaration("InitProvider", ComponentType.PROVIDER, "sample.app")
        val system = FakeSystem().apply { install(app, provider) }
        val target = SdkInitSpec(SdkStartup.AUTOMATIC, "component:provider:sample.app.InitProvider")
        val clause = SdkMatchClause(listOf("class:sample.app.Core"), listOf(target))
        val rule = SdkRule("example", name = "Example", match = listOf(clause), components = listOf(target.entryPoint))
        val catalog = snapshot.copy(index = SdkRuleIndex(listOf(rule)))
        var dexScans = 0
        val repository = LocalSdkCodeRepository(
            { catalog },
            system,
            StandardTestDispatcher(testScheduler),
            packages { info(base.path) },
        ) { files, index, includeCallers ->
            dexScans++
            scanSdkFacts(files, index, includeCallers)
        }

        val first = repository.scan(app) as SdkCodeResult.Scanned
        assertThat(dexScans).isEqualTo(1)
        assertThat(first.matches.single().initialization).hasSize(1)

        // Disabling the provider must be reflected without re-scanning DEX.
        system.put(work, provider, PmSetting.DISABLED)
        val second = repository.scan(app) as SdkCodeResult.Scanned
        assertThat(dexScans).isEqualTo(1)
        assertThat(second.matches.single().initialization).isEmpty()
    }

    @Test
    fun givenMissingSignerRevision_whenScanning_thenDoesNotCacheDexFacts() = runTest {
        val base = temp.sdkApk(sdkDefinition(type = "Lsample/app/Core;"))
        val app = installedApp("sample.app", work).copy(apkPath = base.path)
        val rule = SdkRule("example", name = "Example", match = listOf(SdkMatchClause(listOf("class:sample.app.Core"))))
        val catalog = snapshot.copy(index = SdkRuleIndex(listOf(rule)))
        var dexScans = 0
        val repository = LocalSdkCodeRepository(
            { catalog },
            FakeSystem(),
            StandardTestDispatcher(testScheduler),
            packages { info(base.path).apply { signingInfo = null } },
        ) { files, index, includeCallers ->
            dexScans++
            scanSdkFacts(files, index, includeCallers)
        }

        val first = repository.scan(app) as SdkCodeResult.Scanned
        val second = repository.scan(app) as SdkCodeResult.Scanned

        assertThat(first.matches.single().apkSetRevision).isNull()
        assertThat(second.matches.single().apkSetRevision).isNull()
        assertThat(dexScans).isEqualTo(2)
    }

    @Test
    fun givenSameCatalogBecomingFreshDuringScan_whenScanning_thenSucceedsWithoutRethrowing() = runTest {
        val base = temp.sdkApk(sdkDefinition(type = "Lsample/app/Core;"))
        val app = installedApp("sample.app", work).copy(apkPath = base.path)
        val rule = SdkRule("example", name = "Example", match = listOf(SdkMatchClause(listOf("class:sample.app.Core"))))
        val stale = snapshot.copy(index = SdkRuleIndex(listOf(rule)), fresh = false)
        var current = stale
        val repository = LocalSdkCodeRepository(
            { current },
            FakeSystem(),
            StandardTestDispatcher(testScheduler),
            packages { info(base.path) },
        ) { files, index, includeCallers ->
            current = stale.copy(fresh = true)
            scanSdkFacts(files, index, includeCallers)
        }

        val result = repository.scan(app) as SdkCodeResult.Scanned

        assertThat(result.matches).hasSize(1)
        assertThat(result.fresh).isFalse()
    }

    @Test
    fun givenSameMetadataInDifferentDirectories_whenScanning_thenDoesNotShareDexCache() = runTest {
        val dirA = temp.newFolder("dir-a")
        val dirB = temp.newFolder("dir-b")
        val source = temp.sdkApk(sdkDefinition(type = "Lsample/app/Core;"))
        val apkA = dirA.resolve("base.apk").apply {
            writeBytes(source.readBytes())
            setLastModified(123_456_000L)
        }
        val apkB = dirB.resolve("base.apk").apply {
            writeBytes(source.readBytes())
            setLastModified(123_456_000L)
        }
        val appA = installedApp("sample.app", work).copy(apkPath = apkA.path)
        val appB = installedApp("sample.app", work).copy(apkPath = apkB.path)
        val rule = SdkRule("example", name = "Example", match = listOf(SdkMatchClause(listOf("class:sample.app.Core"))))
        val catalog = snapshot.copy(index = SdkRuleIndex(listOf(rule)))
        var activePath = apkA.path
        var dexScans = 0
        val repository = LocalSdkCodeRepository(
            { catalog },
            FakeSystem(),
            StandardTestDispatcher(testScheduler),
            packages { info(activePath) },
        ) { files, index, includeCallers ->
            dexScans++
            scanSdkFacts(files, index, includeCallers)
        }

        assertThat(repository.scan(appA)).isInstanceOf(SdkCodeResult.Scanned::class.java)
        activePath = apkB.path
        assertThat(repository.scan(appB)).isInstanceOf(SdkCodeResult.Scanned::class.java)
        assertThat(dexScans).isEqualTo(2)
    }

    @Test
    fun givenComponentOnlyScan_whenScanning_thenSkipsCallersAndStartupProbes() = runTest {
        val targetRef = ImmutableMethodReference(SDK_OWNER, "start", emptyList<String>(), "V")
        val callerBody = ImmutableMethodImplementation(
            1,
            listOf(ImmutableInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0, targetRef), ImmutableInstruction10x(Opcode.RETURN_VOID)),
            emptyList(),
            emptyList(),
        )
        val callerMethod = ImmutableMethod("Lapp/Main;", "onCreate", null, "V", 1, null, null, callerBody)
        val base = temp.sdkApk(
            sdkDefinition(),
            sdkDefinition(type = "Lsample/app/InitProvider;"),
            callerMethod,
        )
        val app = installedApp("sample.app", work).copy(apkPath = base.path)
        val provider = declaration("InitProvider", ComponentType.PROVIDER, "sample.app")
        val system = FakeSystem().apply { install(app, provider) }
        val autoTarget = SdkInitSpec(SdkStartup.AUTOMATIC, "component:provider:sample.app.InitProvider")
        val callTarget = SdkInitSpec(SdkStartup.EXPLICIT, "method:$SDK_OWNER->start()V")
        val clause = SdkMatchClause(listOf("class:example.sdk.Init"), listOf(autoTarget, callTarget))
        val rule = SdkRule("example", name = "Example", match = listOf(clause), components = listOf(autoTarget.entryPoint))
        val catalog = snapshot.copy(index = SdkRuleIndex(listOf(rule)))
        val repository = LocalSdkCodeRepository(
            { catalog },
            system,
            StandardTestDispatcher(testScheduler),
            packages { info(base.path) },
        )

        val light = repository.scan(app, includeStartup = false) as SdkCodeResult.Scanned
        val match = light.matches.single()
        assertThat(match.components.map { it.key.id.className }).containsExactly("sample.app.InitProvider")
        assertThat(match.callers).isEmpty()
        assertThat(match.initialization).isEmpty()

        // A later full scan still computes callers and startup evidence without reusing the light cache entry.
        val full = repository.scan(app) as SdkCodeResult.Scanned
        assertThat(full.matches.single().callers).isNotEmpty()
        assertThat(full.matches.single().initialization).hasSize(2)

        // A component-only scan after a full scan still omits callers and startup paths deterministically.
        val lightAfterFull = repository.scan(app, includeStartup = false) as SdkCodeResult.Scanned
        assertThat(lightAfterFull.matches.single().components.map { it.key.id.className }).containsExactly("sample.app.InitProvider")
        assertThat(lightAfterFull.matches.single().callers).isEmpty()
        assertThat(lightAfterFull.matches.single().initialization).isEmpty()
    }

    @Test
    fun givenObfuscatedDexWithExclusiveManifestComponent_whenScanning_thenMatchesSdkWithComponentsAndNoVariants() = runTest {
        val base = temp.sdkApk(sdkDefinition(type = "Lsample/app/ObfuscatedA;"))
        val app = installedApp("sample.app", work).copy(apkPath = base.path)
        val adActivity = declaration("AdActivity", ComponentType.ACTIVITY, "sample.app").copy(
            id = ComponentId("sample.app", "sample.ads.AdActivity"),
        )
        val sharedInit = declaration("SharedInit", ComponentType.PROVIDER, "sample.app").copy(
            id = ComponentId("sample.app", "sample.shared.SharedInit"),
        )
        val system = FakeSystem().apply { install(app, adActivity, sharedInit) }
        val adRule = SdkRule(
            id = "example.ads",
            name = "Example Ads",
            match = listOf(SdkMatchClause(listOf("class:sample.ads.CoreClient"))),
            components = listOf("component:activity:sample.ads.AdActivity"),
            sharedComponents = listOf("component:provider:sample.shared.SharedInit"),
        )
        val coOwnerRule = SdkRule(
            id = "example.other",
            name = "Other SDK",
            match = listOf(SdkMatchClause(listOf("class:sample.other.Core"))),
            sharedComponents = listOf("component:provider:sample.shared.SharedInit"),
        )
        val catalog = snapshot.copy(index = SdkRuleIndex(listOf(adRule, coOwnerRule)))
        val repository = LocalSdkCodeRepository(
            { catalog },
            system,
            StandardTestDispatcher(testScheduler),
            packages { info(base.path) },
        )

        val scanned = repository.scan(app, includeStartup = false) as SdkCodeResult.Scanned
        // Only example.ads has a declared exclusive component; coOwnerRule only has a shared component so it must not match.
        val match = scanned.matches.single()
        assertThat(match.sdkId).isEqualTo("example.ads")
        assertThat(match.evidence).isEqualTo(SdkEvidence.EXCLUSIVE_MANIFEST)
        assertThat(match.initialization).isEmpty()
        assertThat(match.metadataReadable).isTrue()
        assertThat(match.components.map { it.key.id.className }).containsExactly("sample.ads.AdActivity")
        assertThat(match.sharedComponents.map { it.key.id.className }).containsExactly("sample.shared.SharedInit")
    }

    @Test
    fun givenPersistentRoomScanCache_whenScanningAcrossRestarts_thenReusesDiskCacheAndInvalidatesOnUpdates() = runTest {
        val database = Room.inMemoryDatabaseBuilder(context, ComponentCacheDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = database.componentCacheDao()
            val diskCache = RoomSdkDexScanCache(dao)
            val base = temp.sdkApk(sdkDefinition(type = "Lsample/app/Core;"), sdkDefinition(type = "Lsample/app/InitProvider;"))
            val app = installedApp("sample.app", work).copy(apkPath = base.path)
            dao.upsertUser(DeviceUserEntity(work.value, "Work", UserKind.WORK_PROFILE, 0, true))
            dao.upsertApp(app.asEntity())
            val provider = declaration("InitProvider", ComponentType.PROVIDER, "sample.app")
            val system = FakeSystem().apply { install(app, provider) }
            val target = SdkInitSpec(SdkStartup.AUTOMATIC, "component:provider:sample.app.InitProvider")
            val clause = SdkMatchClause(listOf("class:sample.app.Core"), listOf(target))
            val rule = SdkRule("example", name = "Example", match = listOf(clause), components = listOf(target.entryPoint))
            var catalog = snapshot.copy(index = SdkRuleIndex(listOf(rule)))
            val installed = info(base.path)
            var dexScans = 0
            fun newRepository() = LocalSdkCodeRepository(
                catalog = { catalog },
                reader = system,
                io = StandardTestDispatcher(testScheduler),
                packages = packages { installed },
                scanCache = diskCache,
            ) { files, index, includeCallers ->
                dexScans++
                scanSdkFacts(files, index, includeCallers)
            }

            // First scan misses both L1 and L2, scans DEX, and writes to Room.
            val first = newRepository().scan(app, includeStartup = true) as SdkCodeResult.Scanned
            assertThat(dexScans).isEqualTo(1)
            assertThat(first.matches.single().initialization).hasSize(1)

            // A fresh repository (empty L1 memory cache) reuses Room L2 cache and still observes live PM overrides.
            system.put(work, provider, PmSetting.DISABLED)
            val second = newRepository().scan(app, includeStartup = true) as SdkCodeResult.Scanned
            assertThat(dexScans).isEqualTo(1)
            assertThat(second.matches.single().initialization).isEmpty()

            // A component-only scan on a fresh repository reuses the persisted includeCallers=true row.
            val light = newRepository().scan(app, includeStartup = false) as SdkCodeResult.Scanned
            assertThat(dexScans).isEqualTo(1)
            assertThat(light.matches.single().components.map { it.key.id.className }).containsExactly("sample.app.InitProvider")

            // Corrupt includeCallers=true row does not shadow a valid light row and gets evicted on read.
            val apkRev = checkNotNull(first.matches.single().apkSetRevision)
            val pathsJson = "[\"${base.path}\"]"
            val validLightJson = """{"present":["class:sample.app.Core"],"methods":{},"callers":[],"truncatedTargets":[]}"""
            dao.storeSdkDexScanCache(
                SdkDexScanCacheEntity(app.key.packageName, work.value, false, apkRev, pathsJson, catalog.catalogRevision, validLightJson),
                app.versionCode,
                app.lastUpdateTime,
            )
            dao.storeSdkDexScanCache(
                SdkDexScanCacheEntity(app.key.packageName, work.value, true, apkRev, pathsJson, catalog.catalogRevision, "{corrupt"),
                app.versionCode,
                app.lastUpdateTime,
            )
            val lightWithCorruptFull = newRepository().scan(app, includeStartup = false) as SdkCodeResult.Scanned
            assertThat(dexScans).isEqualTo(1)
            assertThat(lightWithCorruptFull.matches.single().sdkId).isEqualTo("example")

            // Structurally incomplete JSON (missing required fields / inconsistent method metadata) is rejected and evicted.
            val incompleteJson = """{"present":["method:Lsample/app/Core;->init()V"],"methods":{},"callers":[],"truncatedTargets":[]}"""
            dao.storeSdkDexScanCache(
                SdkDexScanCacheEntity(app.key.packageName, work.value, true, apkRev, pathsJson, catalog.catalogRevision, incompleteJson),
                app.versionCode,
                app.lastUpdateTime,
            )
            val recovered = newRepository().scan(app, includeStartup = true) as SdkCodeResult.Scanned
            assertThat(dexScans).isEqualTo(2)
            assertThat(recovered.matches.single().sdkId).isEqualTo("example")

            // A non-SDK catalog update (new sequence, identical sdks.json SHA-256) reuses the cached DEX scan.
            catalog = catalog.copy(sequence = 2)
            val metadataOnlyUpdate = newRepository().scan(app, includeStartup = true) as SdkCodeResult.Scanned
            assertThat(dexScans).isEqualTo(2)
            assertThat(metadataOnlyUpdate.sequence).isEqualTo(2)

            // Updating sdks.json SHA-256 invalidates the cached row and triggers a fresh scan.
            catalog = catalog.copy(sequence = 3, digest = "updated-sdks-digest")
            val updatedCatalog = newRepository().scan(app, includeStartup = true) as SdkCodeResult.Scanned
            assertThat(dexScans).isEqualTo(3)
            assertThat(updatedCatalog.sequence).isEqualTo(3)

            // Deleting the app cascades to sdk_dex_scan_cache, and a late in-flight write cannot resurrect it.
            dao.deleteApp(app.key.packageName, work.value)
            assertThat(
                dao.storeSdkDexScanCache(
                    SdkDexScanCacheEntity(app.key.packageName, work.value, true, apkRev, pathsJson, catalog.catalogRevision, validLightJson),
                    app.versionCode,
                    app.lastUpdateTime,
                ),
            ).isFalse()
            newRepository().scan(app, includeStartup = true)
            assertThat(dexScans).isEqualTo(4)
            assertThat(dao.getSdkDexScanCacheEntry(app.key.packageName, work.value, apkRev, pathsJson, catalog.catalogRevision, true))
                .isNull()
        } finally {
            database.close()
        }
    }

    @Test
    fun givenSdkCatalogAndCache_whenReadingManifestCatalogAndDexIds_thenReusesCacheWithoutManifestIpc() = runTest {
        val base = temp.sdkApk(sdkDefinition(type = "Lsample/app/Core;"))
        val app = installedApp("sample.app", work).copy(apkPath = base.path)
        val uncachedApp = installedApp("other.app", work).copy(apkPath = base.path)
        val rule = SdkRule(
            id = "com.example.core",
            name = "Example Core",
            match = listOf(SdkMatchClause(listOf("class:sample.app.Core"))),
            components = listOf("component:service:sample.app.CoreService"),
        )
        val catalog = snapshot.copy(index = SdkRuleIndex(listOf(rule)))
        val database = Room.inMemoryDatabaseBuilder(context, ComponentCacheDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = database.componentCacheDao()
            dao.upsertUser(DeviceUserEntity(work.value, "Work", UserKind.WORK_PROFILE, 0, true))
            dao.upsertApp(app.asEntity())
            dao.upsertApp(uncachedApp.asEntity())
            val system = FakeSystem()
            val cache = RoomSdkDexScanCache(dao)
            var dexScans = 0
            fun newRepository() = LocalSdkCodeRepository(
                catalog = { catalog },
                reader = system,
                io = StandardTestDispatcher(testScheduler),
                packages = packages { info(base.path) },
                scanCache = cache,
            ) { files, index, includeCallers ->
                dexScans++
                assertThat(includeCallers).isFalse()
                scanSdkFacts(files, index, includeCallers)
            }

            val repo1 = newRepository()
            val manifest = repo1.manifestCatalog()
            assertThat(manifest.catalogRevision).isEqualTo(catalog.catalogRevision)
            assertThat(manifest.exclusiveComponentOwners)
                .containsExactly("component:service:sample.app.CoreService", "com.example.core")
            assertThat(manifest.reservedComponentClasses).containsExactly("sample.app.CoreService")

            assertThat(repo1.cachedDexIds(work, listOf(app, uncachedApp))).isEmpty()
            assertThat(repo1.scanDexIds(app)).containsExactly("com.example.core")
            assertThat(dexScans).isEqualTo(1)
            assertThat(system.reads("declarations ")).isEqualTo(0)

            // A fresh repository reads only the cached app from Room without scanning DEX.
            val repo2 = newRepository()
            assertThat(repo2.cachedDexIds(work, listOf(app, uncachedApp)))
                .containsExactly(app.key, setOf("com.example.core"))
            assertThat(dexScans).isEqualTo(1)
        } finally {
            database.close()
        }
    }

    @Test
    fun givenPreviousScannerFormatCacheRow_whenScanning_thenRescansAndPersistsUnverifiedSignals() = runTest {
        val database = Room.inMemoryDatabaseBuilder(context, ComponentCacheDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = database.componentCacheDao()
            val cache = RoomSdkDexScanCache(dao)
            val descriptor = "$SDK_OWNER->start()V"
            val entrySignal = "method:$descriptor"
            val base = temp.sdkApk(sdkDefinition())
            val app = installedApp("sample.app", work).copy(apkPath = base.path)
            dao.upsertUser(DeviceUserEntity(work.value, "Work", UserKind.WORK_PROFILE, 0, true))
            dao.upsertApp(app.asEntity())
            val rule = SdkRule(
                id = "example",
                name = "Example",
                match = listOf(
                    SdkMatchClause(
                        allOf = listOf("class:example.sdk.Init"),
                        initialization = listOf(SdkInitSpec(SdkStartup.DEFERRED, entrySignal)),
                    ),
                ),
            )
            val catalog = snapshot.copy(index = SdkRuleIndex(listOf(rule)))
            assertThat(catalog.catalogRevision).isEqualTo("sdk-scanner/5:test")
            val installed = info(base.path)
            val apkRev = checkNotNull(packages { installed }.sdkApks(app).revision)
            val pathsJson = "[\"${base.path}\"]"

            // Seed a stale format-4 Room cache row with empty truncation evidence.
            val staleFormatJson = """{"present":["class:example.sdk.Init","$entrySignal"],"methods":{"$entrySignal":{"descriptor":"$descriptor","dispatch":"STATIC"}},"hookableSignals":["$entrySignal"],"callers":[],"truncatedTargets":[]}"""
            dao.storeSdkDexScanCache(
                SdkDexScanCacheEntity(app.key.packageName, work.value, true, apkRev, pathsJson, "sdk-scanner/4:test", staleFormatJson),
                app.versionCode,
                app.lastUpdateTime,
            )

            var dexScans = 0
            fun newRepository() = LocalSdkCodeRepository(
                catalog = { catalog },
                reader = FakeSystem(),
                io = StandardTestDispatcher(testScheduler),
                packages = packages { installed },
                scanCache = cache,
            ) { files, index, includeCallers ->
                dexScans++
                scanSdkFacts(files, index, includeCallers).apply {
                    unverifiedSignals.add(entrySignal)
                }
            }

            // Format-5 scan must bypass the stale format-4 row, rescan, and persist unverifiedSignals.
            val first = newRepository().scan(app, includeStartup = true) as SdkCodeResult.Scanned
            assertThat(dexScans).isEqualTo(1)
            assertThat(first.matches.single().startupMetadataReadable).isFalse()

            // A fresh repository reusing the format-5 Room row preserves startupMetadataReadable = false.
            val cached = newRepository().scan(app, includeStartup = true) as SdkCodeResult.Scanned
            assertThat(dexScans).isEqualTo(1)
            assertThat(cached.matches.single().startupMetadataReadable).isFalse()
        } finally {
            database.close()
        }
    }

    @Test
    fun givenOversized106MiBStubDex_whenScanning_thenPreservesExclusiveManifestAndCandidateEligibility() = runTest {
        val database = Room.inMemoryDatabaseBuilder(context, ComponentCacheDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = database.componentCacheDao()
            val cache = RoomSdkDexScanCache(dao)
            // Build a synthetic 106 MiB deflated classes.dex (tiny on disk, 106 MiB uncompressed size).
            val oversizedApk = temp.newFile("packed.apk")
            ZipOutputStream(oversizedApk.outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("classes.dex"))
                val chunk = ByteArray(64 * 1024)
                val targetBytes = 106L * 1024L * 1024L
                var written = 0L
                while (written < targetBytes) {
                    val toWrite = minOf(chunk.size.toLong(), targetBytes - written).toInt()
                    zip.write(chunk, 0, toWrite)
                    written += toWrite
                }
                zip.closeEntry()
            }
            val app = installedApp("sample.app", work).copy(apkPath = oversizedApk.path)
            dao.upsertUser(DeviceUserEntity(work.value, "Work", UserKind.WORK_PROFILE, 0, true))
            dao.upsertApp(app.asEntity())

            val providerDecl = declaration("AdsInitProvider", ComponentType.PROVIDER, "sample.app").copy(
                id = ComponentId("sample.app", "sample.ads.AdsInitProvider"),
            )
            val system = FakeSystem().apply { install(app, providerDecl) }
            val rule = SdkRule(
                id = "example.packed.ads",
                name = "Packed Ads",
                match = listOf(
                    SdkMatchClause(
                        allOf = listOf("class:sample.ads.AdsSdk"),
                        initialization = listOf(
                            SdkInitSpec(SdkStartup.EXPLICIT, "method:Lsample/ads/AdsSdk;->init(Landroid/content/Context;)V"),
                            SdkInitSpec(SdkStartup.AUTOMATIC, "component:provider:sample.ads.AdsInitProvider"),
                            SdkInitSpec(SdkStartup.AUTOMATIC, "initializer:sample.ads.AdsInitializer"),
                        ),
                    ),
                ),
                components = listOf("component:provider:sample.ads.AdsInitProvider"),
            )
            val catalog = snapshot.copy(index = SdkRuleIndex(listOf(rule)))
            val installed = info(oversizedApk.path)
            val repository = LocalSdkCodeRepository(
                catalog = { catalog },
                reader = system,
                io = StandardTestDispatcher(testScheduler),
                packages = packages { installed },
                scanCache = cache,
            )

            val scanned = repository.scan(app, includeStartup = true) as SdkCodeResult.Scanned
            assertThat(scanned.dexCoverage).isEqualTo(SdkDexCoverage.UNREADABLE)
            val match = scanned.matches.single()
            assertThat(match.sdkId).isEqualTo("example.packed.ads")
            assertThat(match.evidence).isEqualTo(SdkEvidence.EXCLUSIVE_MANIFEST)
            assertThat(match.startupMetadataReadable).isFalse()
            assertThat(match.runnableAutomaticProviders).containsExactly("component:provider:sample.ads.AdsInitProvider")

            val eligibility = evaluateSdkHookEligibility(match) as SdkHookEligibility.Supported
            assertThat(eligibility.verified).isFalse()
            assertThat(eligibility.groups.single().mode).isEqualTo(SdkHookTargetMode.ANY_PRESENT)
            assertThat(eligibility.entryPoints).containsExactly(
                "component:provider:sample.ads.AdsInitProvider",
                "method:Lsample/ads/AdsSdk;->init(Landroid/content/Context;)V",
            )

            // Unreadable DEX scan must NOT be persisted in Room or reported as an authoritative empty DEX scan.
            assertThat(dao.getCachedSdkPackages(work.value, catalog.catalogRevision)).isEmpty()
            assertThat(repository.scanDexIds(app)).isNull()
        } finally {
            database.close()
        }
    }

    @Test
    fun givenValidBaseDexAndMalformedSplitDex_whenScanning_thenRetainsBaseFactsWithoutLeakingMalformedDex() = runTest {
        val baseApk = temp.sdkApk(sdkDefinition(type = "Lexample/sdk/Init;"))
        val malformedSplit = temp.newFile("split_bad.apk")
        ZipOutputStream(malformedSplit.outputStream()).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("classes.dex"))
            // Invalid DEX magic / truncated bytes that dexlib2 rejects.
            zip.write(byteArrayOf(0x64, 0x65, 0x78, 0x0A, 0x30, 0x33, 0x35, 0x00, 0x01, 0x02))
            zip.closeEntry()
        }
        val rule = SdkRule(
            id = "example.base",
            name = "Base SDK",
            match = listOf(
                SdkMatchClause(
                    allOf = listOf("class:example.sdk.Init"),
                    initialization = listOf(
                        SdkInitSpec(SdkStartup.EXPLICIT, "method:Lexample/sdk/Init;->start()V"),
                    ),
                ),
            ),
        )
        val index = SdkRuleIndex(listOf(rule))

        val facts = scanSdkFacts(listOf(baseApk, malformedSplit), index, includeCallers = true)
        assertThat(facts.dexCoverage).isEqualTo(SdkDexCoverage.PARTIAL)
        assertThat(facts.dexIssues).containsExactly(SdkDexIssue.MALFORMED_ENTRY)
        assertThat(facts.present).contains("class:example.sdk.Init")
        assertThat(facts.present).contains("method:Lexample/sdk/Init;->start()V")

        // Verify partial coverage sets startupMetadataReadable = false while still deriving ANY_PRESENT eligibility.
        val app = installedApp("sample.app", work).copy(apkPath = baseApk.path)
        val installed = info(baseApk.path).apply {
            applicationInfo?.splitSourceDirs = arrayOf(malformedSplit.path)
        }
        val repository = LocalSdkCodeRepository(
            catalog = { snapshot.copy(index = index) },
            reader = FakeSystem(),
            io = StandardTestDispatcher(testScheduler),
            packages = packages { installed },
        )
        val scanned = repository.scan(app, includeStartup = true) as SdkCodeResult.Scanned
        assertThat(scanned.dexCoverage).isEqualTo(SdkDexCoverage.PARTIAL)
        val match = scanned.matches.single()
        assertThat(match.evidence).isEqualTo(SdkEvidence.CODE)
        assertThat(match.startupMetadataReadable).isFalse()
        assertThat(evaluateSdkHookEligibility(match)).isEqualTo(
            SdkHookEligibility.Supported.anyPresent(listOf("method:Lexample/sdk/Init;->start()V")),
        )
    }

    @Test
    fun givenLateFailureMidDex_whenScanning_thenDiscardsEarlierClassFactsFromFailedDexCompletely() = runTest {
        // Build a valid 2-class DEX: class 1 is a matching SDK class, class 2 has a method body.
        // Then corrupt class 2's class_data_off in the class_defs table so DexBackedDexFile constructs
        // cleanly and stages class 1, then throws when inspecting class 2.
        val validTwoClassApk = temp.sdkApk(
            sdkDefinition(type = "Lexample/sdk/Poison;"),
            sdkDefinition(type = "Lexample/sdk/Second;"),
        )
        val dexBytes = java.util.zip.ZipFile(validTwoClassApk).use { zip ->
            zip.getInputStream(zip.getEntry("classes.dex")).readBytes()
        }
        val buf = java.nio.ByteBuffer.wrap(dexBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val classDefsSize = buf.getInt(96)
        val classDefsOff = buf.getInt(100)
        assertThat(classDefsSize).isEqualTo(2)
        // Corrupt the second class_def's class_data_off (offset +24 inside 32-byte class_def_item)
        // to point past the end of the DEX buffer so iterating class 2's methods fails late.
        buf.putInt(classDefsOff + 32 + 24, dexBytes.size + 4096)

        val corruptedDexApk = temp.newFile("late_corrupt.apk")
        ZipOutputStream(corruptedDexApk.outputStream()).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("classes.dex"))
            zip.write(dexBytes)
            zip.closeEntry()
        }
        val goodSplit = temp.sdkApk(sdkDefinition(type = "Lexample/sdk/Good;"))
        val index = SdkRuleIndex(
            listOf(
                SdkRule(
                    id = "example.poison",
                    name = "Poison",
                    match = listOf(SdkMatchClause(listOf("class:example.sdk.Poison"))),
                ),
                SdkRule(
                    id = "example.good",
                    name = "Good",
                    match = listOf(SdkMatchClause(listOf("class:example.sdk.Good"))),
                ),
            ),
        )

        val facts = scanSdkFacts(listOf(corruptedDexApk, goodSplit), index, includeCallers = true)
        assertThat(facts.dexCoverage).isEqualTo(SdkDexCoverage.PARTIAL)
        assertThat(facts.dexIssues).containsExactly(SdkDexIssue.MALFORMED_ENTRY)
        // Class 1 from the failed DEX must leave ZERO residue in facts; goodSplit's class must survive.
        assertThat(facts.present).doesNotContain("class:example.sdk.Poison")
        assertThat(facts.present).contains("class:example.sdk.Good")
    }

    @Test
    fun givenRepeatedMalformedDexEntries_whenScanningWithTightTotalBudget_thenChargesDeclaredBytesBeforeReading() = runTest {
        val apk = temp.newFile("budget.apk")
        ZipOutputStream(apk.outputStream()).use { zip ->
            for (name in listOf("classes.dex", "classes2.dex", "classes3.dex")) {
                zip.putNextEntry(java.util.zip.ZipEntry(name))
                zip.write(ByteArray(1024) { 0x42 })
                zip.closeEntry()
            }
        }
        val index = SdkRuleIndex(
            listOf(SdkRule("example.a", name = "A", match = listOf(SdkMatchClause(listOf("class:example.sdk.A"))))),
        )
        var opened = 0
        val facts = scanSdkFactsWithOptions(
            apks = listOf(apk),
            index = index,
            includeCallers = false,
            options = SdkScanOptions(
                maxTotalBytes = 2048L,
                onDexOpen = { _, _, _ -> opened++ },
            ),
        )
        assertThat(opened).isEqualTo(2)
        assertThat(facts.dexCoverage).isEqualTo(SdkDexCoverage.UNREADABLE)
        assertThat(facts.dexIssues).containsExactly(
            SdkDexIssue.MALFORMED_ENTRY,
            SdkDexIssue.TOTAL_BYTE_BUDGET_EXCEEDED,
        )
    }
}
