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

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.Cursor
import android.net.Uri
import androidx.startup.Initializer
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.sdkhook.contract.BlockedSdkPolicy
import com.merxury.blocker.core.sdkhook.contract.HookResolutionMode
import com.merxury.blocker.core.sdkhook.contract.HookReturnStrategy
import com.merxury.blocker.core.sdkhook.contract.HookTargetGroup
import com.merxury.blocker.core.sdkhook.contract.SdkHookContract
import com.merxury.blocker.core.sdkhook.contract.buildPackageHookPolicy
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SdkHookResolverTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val loader: ClassLoader = checkNotNull(SampleFinalSdk::class.java.classLoader)
    private val apkIdentity = SdkHookContract.sha256Hex("runtime-target/1\nuid=10123\nbase.apk:10:1")

    private fun ownershipFor(vararg accepted: ClassLoader): SdkLoaderOwnership = SdkLoaderOwnership(moduleClassLoader = null).apply {
        accepted.forEach(::register)
    }

    @Test
    fun givenConcreteVoidMethodsAndRealProvider_whenResolving_thenReturnsExpectedTargets() {
        val staticDesc = "method:L${SampleFinalSdk::class.java.name.replace('.', '/')};->init(Ljava/lang/String;)V"
        val finalInstanceDesc = "instance:L${SampleFinalSdk::class.java.name.replace('.', '/')};->start()V"
        val finalMethodOnOpenClassDesc = "instance:L${SampleOpenSdk::class.java.name.replace('.', '/')};->startFinal()V"
        val providerDesc = "component:provider:${SampleRealInitProvider::class.java.name}"

        val policy = buildPackageHookPolicy(
            targetPackage = "com.example.app",
            targetApkIdentity = apkIdentity,
            blockedSdks = listOf(
                BlockedSdkPolicy.exactAll(
                    sdkId = "com.example.ads",
                    entryPoints = listOf(staticDesc, finalInstanceDesc, finalMethodOnOpenClassDesc, providerDesc),
                ),
            ),
        )

        val resolved = resolvePolicyTargets(policy, ownershipFor(loader))
        assertThat(resolved.skippedSdkIds).isEmpty()
        assertThat(resolved.targets.map { it.entryPoint }).containsExactly(
            staticDesc,
            finalInstanceDesc,
            finalMethodOnOpenClassDesc,
            providerDesc,
        )
        val providerTarget = resolved.targets.single { it.entryPoint == providerDesc }
        assertThat(providerTarget.strategy).isEqualTo(HookReturnStrategy.PROVIDER_FALSE)
        assertThat(providerTarget.replacementValue).isEqualTo(false)
    }

    @Test
    fun givenNonProviderOrAbstractProvider_whenResolving_thenRejectsThem() {
        val plainClassProvider = "component:provider:${SampleNonProvider::class.java.name}"
        val abstractProvider = "component:provider:${SampleAbstractInitProvider::class.java.name}"
        val ownership = ownershipFor(loader)

        assertThat(
            resolveSingleSdk(BlockedSdkPolicy.exactAll("sdk.plain", listOf(plainClassProvider)), ownership),
        ).isNull()
        assertThat(
            resolveSingleSdk(BlockedSdkPolicy.exactAll("sdk.abstract", listOf(abstractProvider)), ownership),
        ).isNull()
    }

    @Test
    fun givenOpenConcreteBooleanFluentAndInitializerEntries_whenResolving_thenReturnsTargetsAndRejectsFakeInitializer() {
        val openOwner = SampleOpenSdk::class.java.name.replace('.', '/')
        val openInstance = "instance:L$openOwner;->startOpen()V"
        val fluentInstance = "instance:L$openOwner;->fluentInit()L$openOwner;"
        val boolStatic = "method:L${SampleFinalSdk::class.java.name.replace('.', '/')};->initWithBool()Z"
        val realInitializer = "initializer:${SampleRealInitializer::class.java.name}"
        val fakeInitializer = "initializer:${SampleFakeInitializer::class.java.name}"
        val abstractMethod = "instance:L${SampleAbstractSdk::class.java.name.replace('.', '/')};->init()V"
        val ownership = ownershipFor(loader)

        val openTargets = resolveSingleSdk(
            BlockedSdkPolicy.exactAll("sdk.open", listOf(openInstance, fluentInstance, boolStatic, realInitializer)),
            ownership,
        )
        assertThat(openTargets).isNotNull()
        assertThat(openTargets!!.single { it.entryPoint == fluentInstance }.strategy)
            .isEqualTo(HookReturnStrategy.RETURN_THIS)
        assertThat(openTargets.single { it.entryPoint == boolStatic }.strategy).isEqualTo(HookReturnStrategy.BOOLEAN_FALSE)
        assertThat(openTargets.single { it.entryPoint == boolStatic }.replacementValue).isEqualTo(false)
        assertThat(openTargets.single { it.entryPoint == realInitializer }.strategy).isEqualTo(HookReturnStrategy.INITIALIZER_NULL)
        assertThat(openTargets.single { it.entryPoint == realInitializer }.replacementValue).isNull()

        // A class with create(Context) that does NOT implement androidx.startup.Initializer must be rejected.
        assertThat(resolveSingleSdk(BlockedSdkPolicy.exactAll("sdk.fakeInit", listOf(fakeInitializer)), ownership)).isNull()
        assertThat(resolveSingleSdk(BlockedSdkPolicy.exactAll("sdk.abs", listOf(abstractMethod)), ownership)).isNull()
    }

    @Test
    fun givenPartiallyResolvableExactAllSdk_whenResolvingPolicy_thenSkipsIncompleteSdkAtomically() {
        val validStatic = "method:L${SampleFinalSdk::class.java.name.replace('.', '/')};->init(Ljava/lang/String;)V"
        val missingStatic = "method:L${SampleFinalSdk::class.java.name.replace('.', '/')};->doesNotExist()V"
        val validInstance = "instance:L${SampleFinalSdk::class.java.name.replace('.', '/')};->start()V"

        val policy = buildPackageHookPolicy(
            targetPackage = "com.example.app",
            targetApkIdentity = apkIdentity,
            blockedSdks = listOf(
                BlockedSdkPolicy.exactAll("sdk.incomplete", listOf(validStatic, missingStatic)),
                BlockedSdkPolicy.exactAll("sdk.complete", listOf(validInstance)),
            ),
        )

        val resolved = resolvePolicyTargets(policy, ownershipFor(loader))
        assertThat(resolved.skippedSdkIds).containsExactly("sdk.incomplete")
        assertThat(resolved.targets.map { it.entryPoint }).containsExactly(validInstance)
    }

    @Test
    fun givenAnyPresentMultiOverloadGroup_whenResolving_thenResolvesMatchingOverloadsAndTracksUnresolved() {
        val validStatic = "method:L${SampleFinalSdk::class.java.name.replace('.', '/')};->init(Ljava/lang/String;)V"
        val validBool = "method:L${SampleFinalSdk::class.java.name.replace('.', '/')};->initWithBool()Z"
        val missingOverload = "method:L${SampleFinalSdk::class.java.name.replace('.', '/')};->init(I)V"

        val group = HookTargetGroup(
            mode = HookResolutionMode.ANY_PRESENT,
            entryPoints = listOf(validStatic, validBool, missingOverload),
        )
        val result = resolveTargetGroup(
            sdkId = "sdk.multi",
            groupIndex = 0,
            group = group,
            lookup = PassClassLookupCache(ownershipFor(loader)),
        )
        assertThat(result.targets.map { it.entryPoint }).containsExactly(validStatic, validBool)
        assertThat(result.unresolvedEntries).containsExactly(missingOverload)
        assertThat(result.isFullyResolved).isFalse()
    }

    @Test
    fun givenLoaderOwnership_whenCheckingReferenceIdentityAndDelegation_thenAcceptsRegisteredAndRejectsSpoofedOrForbidden() {
        val spoofEqualsLoader = object : ClassLoader(loader) {
            override fun equals(other: Any?): Boolean = true
            override fun hashCode(): Int = 0
        }
        val childLoader = object : ClassLoader(loader) {}
        val staticDesc = "method:L${SampleFinalSdk::class.java.name.replace('.', '/')};->init(Ljava/lang/String;)V"

        // Only childLoader registered -> parent-defined class must be rejected.
        assertThat(
            resolveSingleSdk(BlockedSdkPolicy.exactAll("sdk.child", listOf(staticDesc)), ownershipFor(childLoader)),
        ).isNull()

        // Spoofed equals() loader must NOT match registered childLoader by reference identity (===).
        val spoofOwnership = ownershipFor(spoofEqualsLoader)
        assertThat(spoofOwnership.isAcceptedDefiningLoader(loader)).isFalse()
        assertThat(spoofOwnership.isAcceptedDefiningLoader(spoofEqualsLoader)).isTrue()

        // When BOTH parent (e.g. defaultClassLoader) and child are registered, delegation resolves cleanly.
        val delegatedOwnership = ownershipFor(loader, childLoader)
        assertThat(
            resolveSingleSdk(BlockedSdkPolicy.exactAll("sdk.delegated", listOf(staticDesc)), delegatedOwnership),
        ).hasSize(1)

        // Extension Pack's own moduleClassLoader and boot classloader must ALWAYS be rejected.
        val strictOwnership = SdkLoaderOwnership(moduleClassLoader = loader)
        assertThat(strictOwnership.register(loader)).isFalse()
        assertThat(strictOwnership.register(null)).isFalse()
        assertThat(strictOwnership.isAcceptedDefiningLoader(loader)).isFalse()
        assertThat(strictOwnership.isAcceptedDefiningLoader(Any::class.java.classLoader)).isFalse()
    }

    @Test
    fun givenApplicationInfo_whenComputingRuntimeTargetIdentity_thenValidatesFilesAndUid() {
        val baseApk = tempFolder.newFile("base.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val splitApk = tempFolder.newFile("split_arm64.apk").apply { writeBytes(byteArrayOf(4, 5, 6, 7)) }

        val info = ApplicationInfo().apply {
            uid = 10123
            sourceDir = baseApk.absolutePath
            splitSourceDirs = arrayOf(splitApk.absolutePath)
        }
        val id1 = computeRuntimeTargetIdentity(info)
        assertThat(id1).isNotNull()

        val differentUid = ApplicationInfo().apply {
            uid = 1010123
            sourceDir = baseApk.absolutePath
            splitSourceDirs = arrayOf(splitApk.absolutePath)
        }
        assertThat(computeRuntimeTargetIdentity(differentUid)).isNotEqualTo(id1)

        val blankSplit = ApplicationInfo().apply {
            uid = 10123
            sourceDir = baseApk.absolutePath
            splitSourceDirs = arrayOf("")
        }
        assertThat(computeRuntimeTargetIdentity(blankSplit)).isNull()

        val duplicateSplit = ApplicationInfo().apply {
            uid = 10123
            sourceDir = baseApk.absolutePath
            splitSourceDirs = arrayOf(baseApk.absolutePath)
        }
        assertThat(computeRuntimeTargetIdentity(duplicateSplit)).isNull()
    }
}

class SampleFinalSdk {
    companion object {
        @JvmStatic
        fun init(key: String) = Unit

        @JvmStatic
        fun initWithBool(): Boolean = true
    }

    fun start() = Unit
}

class SampleRealInitializer : Initializer<Any> {
    override fun create(context: Context): Any = context
}

class SampleFakeInitializer {
    fun create(context: Context): Any = context
}

open class SampleOpenSdk {
    open fun startOpen() = Unit
    fun startFinal() = Unit
    fun fluentInit(): SampleOpenSdk = this
}

abstract class SampleAbstractSdk {
    abstract fun init()
}

class SampleNonProvider {
    fun onCreate(): Boolean = true
}

abstract class SampleAbstractInitProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
}

class SampleRealInitProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
