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

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.sdkhook.contract.BlockedSdkPolicy
import com.merxury.blocker.core.sdkhook.contract.SdkHookContract
import com.merxury.blocker.core.sdkhook.contract.buildPackageHookPolicy
import com.merxury.blocker.core.sdkhook.contract.encodePackageHookPolicy
import io.github.libxposed.api.XposedInterface
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SdkInitHookModuleTest {
    private val loader: ClassLoader = checkNotNull(SampleFinalSdk::class.java.classLoader)
    private val staticDesc = "method:L${SampleFinalSdk::class.java.name.replace('.', '/')};->init(Ljava/lang/String;)V"
    private val boolDesc = "method:L${SampleFinalSdk::class.java.name.replace('.', '/')};->initWithBool()Z"
    private val openOwner = SampleOpenSdk::class.java.name.replace('.', '/')
    private val fluentDesc = "instance:L$openOwner;->fluentInit()L$openOwner;"
    private val providerDesc = "component:provider:${SampleRealInitProvider::class.java.name}"
    private val identity1 = SdkHookContract.sha256Hex("runtime-target/1\nuid=10123\nbase.apk:100:1")
    private val identity2 = SdkHookContract.sha256Hex("runtime-target/1\nuid=10123\nbase.apk:200:2")

    @Test
    fun givenValidPolicyAndMatchingIdentity_whenApplyingHooks_thenHooksMethodsWithZeroLifecycleObservers() {
        val policy = buildPackageHookPolicy(
            targetPackage = "com.example.target",
            targetApkIdentity = identity1,
            blockedSdks = listOf(
                BlockedSdkPolicy.exactAll(
                    sdkId = "com.example.ad",
                    entryPoints = listOf(staticDesc, fluentDesc, providerDesc),
                ),
            ),
        )
        val harness = FakeXposedHarness(
            frameworkProperties = XposedInterface.PROP_CAP_REMOTE,
            prefsByGroup = mapOf(
                SdkHookContract.sdkHookPrefsGroup("com.example.target") to mapOf(
                    SdkHookContract.PREFS_KEY_POLICY to encodePackageHookPolicy(policy),
                ),
            ),
        )

        val count = applySdkInitHooks(
            xposed = harness.xposed,
            packageName = "com.example.target",
            classLoader = loader,
            currentTargetIdentity = identity1,
            moduleClassLoader = null,
            coordinators = ConcurrentHashMap(),
        )

        assertThat(count).isEqualTo(3)
        // Normal unpacked app must install ZERO framework lifecycle observers.
        assertThat(harness.hookedMethods.map { it.method.name }).containsExactly("init", "fluentInit", "onCreate")
        assertThat(harness.hookedMethods.map { it.exceptionMode })
            .containsExactly(
                XposedInterface.ExceptionMode.PROTECTIVE,
                XposedInterface.ExceptionMode.PROTECTIVE,
                XposedInterface.ExceptionMode.PROTECTIVE,
            )
        val initHook = harness.hookedMethods.single { it.method.name == "init" }
        val fluentHook = harness.hookedMethods.single { it.method.name == "fluentInit" }
        val providerHook = harness.hookedMethods.single { it.method.name == "onCreate" }
        val receiver = SampleOpenSdk()
        assertThat(initHook.interceptor.intercept(dummyChain())).isNull()
        assertThat(fluentHook.interceptor.intercept(dummyChain(receiver))).isSameInstanceAs(receiver)
        assertThat(providerHook.interceptor.intercept(dummyChain())).isEqualTo(false)
    }

    @Test
    fun givenExactAllGroupFailingMidInstall_whenInstalling_thenRollsBackPreviousHandlesAtomically() {
        val policy = buildPackageHookPolicy(
            targetPackage = "com.example.target",
            targetApkIdentity = identity1,
            blockedSdks = listOf(
                BlockedSdkPolicy.exactAll(
                    sdkId = "com.example.ad",
                    entryPoints = listOf(staticDesc, boolDesc),
                ),
            ),
        )
        val harness = FakeXposedHarness(
            frameworkProperties = XposedInterface.PROP_CAP_REMOTE,
            failOnMethodName = "initWithBool",
        )
        val ownership = SdkLoaderOwnership(moduleClassLoader = null).apply { register(loader) }
        val resolved = resolveTargetGroup(
            sdkId = "com.example.ad",
            groupIndex = 0,
            group = policy.blockedSdks.single().groups.single(),
            lookup = PassClassLookupCache(ownership),
        )
        val installer = SdkHookInstaller(harness.xposed, "com.example.target")

        val result = installer.installGroup(resolved)
        assertThat(result.succeeded).isFalse()
        assertThat(result.installedCount).isEqualTo(0)
        // First hook ("init") was installed and then rolled back via unhook(), and remained pass-through.
        val firstHook = harness.hookedMethods.single { it.method.name == "init" }
        assertThat(firstHook.unhooked).isTrue()
        var proceeded = false
        firstHook.interceptor.intercept(dummyChain(onProceed = { proceeded = true }))
        assertThat(proceeded).isTrue()
    }

    @Test
    fun givenAnyPresentGroupWithMidFailureAndRepeatedPass_whenInstalling_thenInstallsValidAndDeduplicatesMethods() {
        val policy = buildPackageHookPolicy(
            targetPackage = "com.example.target",
            targetApkIdentity = identity1,
            blockedSdks = listOf(
                BlockedSdkPolicy.anyPresent(
                    sdkId = "com.example.ad",
                    entryPoints = listOf(staticDesc, boolDesc),
                ),
            ),
        )
        val harness = FakeXposedHarness(
            frameworkProperties = XposedInterface.PROP_CAP_REMOTE,
            failOnMethodName = "initWithBool",
        )
        val ownership = SdkLoaderOwnership(moduleClassLoader = null).apply { register(loader) }
        val resolved = resolveTargetGroup(
            sdkId = "com.example.ad",
            groupIndex = 0,
            group = policy.blockedSdks.single().groups.single(),
            lookup = PassClassLookupCache(ownership),
        )
        val installer = SdkHookInstaller(harness.xposed, "com.example.target")

        val first = installer.installGroup(resolved)
        assertThat(first.succeeded).isTrue()
        assertThat(first.installedCount).isEqualTo(1)
        assertThat(first.installedEntries).containsExactly(staticDesc)

        // Second pass on the same resolved Method must NOT install a duplicate hook.
        harness.failOnMethodName = null
        val second = installer.installGroup(resolved)
        assertThat(second.installedCount).isEqualTo(1)
        assertThat(harness.hookedMethods.map { it.method.name }).containsExactly("init", "initWithBool")
    }

    @Test
    fun givenDeferredPackedApp_whenAttachAndOnCreateUnpackLoader_thenRetriesAndAutoUnhooksObservers() {
        val missingOverload = "method:L${SampleFinalSdk::class.java.name.replace('.', '/')};->notPresent(I)V"
        val policy = buildPackageHookPolicy(
            targetPackage = "com.example.packed",
            targetApkIdentity = identity1,
            blockedSdks = listOf(
                BlockedSdkPolicy.anyPresent(
                    sdkId = "com.example.ad",
                    entryPoints = listOf(staticDesc, providerDesc, missingOverload),
                ),
            ),
        )
        val harness = FakeXposedHarness(
            frameworkProperties = XposedInterface.PROP_CAP_REMOTE,
            prefsByGroup = mapOf(
                SdkHookContract.sdkHookPrefsGroup("com.example.packed") to mapOf(
                    SdkHookContract.PREFS_KEY_POLICY to encodePackageHookPolicy(policy),
                ),
            ),
        )
        // Stub ClassLoader at onPackageReady cannot see real SDK classes (no parent delegation).
        val stubLoader = object : ClassLoader(null) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> = throw ClassNotFoundException(name)
        }
        val coordinators = ConcurrentHashMap<CoordinatorKey, SdkHookCoordinator>()

        // Pass 1 (onPackageReady): stub loader sees nothing -> installs the 2 lifecycle observers.
        val pass1Installed = applySdkInitHooks(
            xposed = harness.xposed,
            packageName = "com.example.packed",
            classLoader = stubLoader,
            currentTargetIdentity = identity1,
            moduleClassLoader = null,
            coordinators = coordinators,
        )
        assertThat(pass1Installed).isEqualTo(0)
        assertThat(harness.hookedMethods.map { it.method.name })
            .containsExactly("attach", "callApplicationOnCreate")

        val attachObserver = harness.hookedMethods.single { it.method.name == "attach" }
        val onCreateObserver = harness.hookedMethods.single { it.method.name == "callApplicationOnCreate" }

        // Unrelated package attach must be ignored and keep observers active.
        val unrelatedContext = fakeContext("com.other.app", loader)
        val unrelatedApp = fakeApplication(unrelatedContext)
        attachObserver.interceptor.intercept(dummyChain(receiver = unrelatedApp, args = listOf(unrelatedContext)))
        assertThat(attachObserver.unhooked).isFalse()
        assertThat(harness.hookedMethods.map { it.method.name })
            .containsExactly("attach", "callApplicationOnCreate")

        // Target package Application.attach delivers the unpacked loader -> installs SDK hooks before ContentProvider.onCreate!
        val unpackedContext = fakeContext("com.example.packed", loader)
        val packedApp = fakeApplication(unpackedContext)
        attachObserver.interceptor.intercept(dummyChain(receiver = packedApp, args = listOf(unpackedContext)))
        assertThat(harness.hookedMethods.map { it.method.name })
            .containsExactly("attach", "callApplicationOnCreate", "init", "onCreate")
        // attach runs once per target app so its observer unhooks immediately after handling the target package;
        // callApplicationOnCreate stays active for one final pass because missingOverload is still pending.
        assertThat(attachObserver.unhooked).isTrue()
        assertThat(onCreateObserver.unhooked).isFalse()

        onCreateObserver.interceptor.intercept(dummyChain(args = listOf(packedApp)))
        assertThat(attachObserver.unhooked).isTrue()
        assertThat(onCreateObserver.unhooked).isTrue()
        // No duplicate hooks installed on final pass.
        assertThat(harness.hookedMethods.map { it.method.name })
            .containsExactly("attach", "callApplicationOnCreate", "init", "onCreate")
    }

    @Test
    fun givenSecondaryPackageOrFailedOnCreateObserver_whenApplyingHooks_thenNeverLeavesDanglingObservers() {
        val missingOverload = "method:L${SampleFinalSdk::class.java.name.replace('.', '/')};->notPresent(I)V"
        val policy = buildPackageHookPolicy(
            targetPackage = "com.example.packed",
            targetApkIdentity = identity1,
            blockedSdks = listOf(BlockedSdkPolicy.anyPresent("com.example.ad", listOf(missingOverload))),
        )
        val prefs = mapOf(
            SdkHookContract.sdkHookPrefsGroup("com.example.packed") to mapOf(
                SdkHookContract.PREFS_KEY_POLICY to encodePackageHookPolicy(policy),
            ),
        )
        val stubLoader = object : ClassLoader(null) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> = throw ClassNotFoundException(name)
        }

        // Secondary package (isFirstPackage = false) never runs Application lifecycle -> 0 observers installed.
        val secondaryHarness = FakeXposedHarness(XposedInterface.PROP_CAP_REMOTE, prefs)
        applySdkInitHooks(
            xposed = secondaryHarness.xposed,
            packageName = "com.example.packed",
            classLoader = stubLoader,
            currentTargetIdentity = identity1,
            isFirstPackage = false,
            moduleClassLoader = null,
            coordinators = ConcurrentHashMap(),
        )
        assertThat(secondaryHarness.hookedMethods).isEmpty()

        // When hooking callApplicationOnCreate fails, attach observer still unhooks itself after attach runs.
        val partialObserverHarness = FakeXposedHarness(
            frameworkProperties = XposedInterface.PROP_CAP_REMOTE,
            prefsByGroup = prefs,
            failOnMethodName = "callApplicationOnCreate",
        )
        applySdkInitHooks(
            xposed = partialObserverHarness.xposed,
            packageName = "com.example.packed",
            classLoader = stubLoader,
            currentTargetIdentity = identity1,
            isFirstPackage = true,
            moduleClassLoader = null,
            coordinators = ConcurrentHashMap(),
        )
        val attachOnly = partialObserverHarness.hookedMethods.single { it.method.name == "attach" }
        val unpackedContext = fakeContext("com.example.packed", loader)
        val packedApp = fakeApplication(unpackedContext)
        attachOnly.interceptor.intercept(dummyChain(receiver = packedApp, args = listOf(unpackedContext)))
        assertThat(attachOnly.unhooked).isTrue()

        // If lifecycle callbacks never arrive, the bounded timeout cleanup unhooks all observers (M3).
        var scheduledTimeout: (() -> Unit)? = null
        val timeoutHarness = FakeXposedHarness(XposedInterface.PROP_CAP_REMOTE, prefs)
        val coordinator = SdkHookCoordinator(
            xposed = timeoutHarness.xposed,
            policy = policy,
            ownership = SdkLoaderOwnership(moduleClassLoader = null),
            scheduleCleanup = { cb ->
                scheduledTimeout = cb
                null
            },
        )
        coordinator.onPackageReady(classLoader = stubLoader, isFirstPackage = true)
        assertThat(timeoutHarness.hookedMethods.map { it.method.name })
            .containsExactly("attach", "callApplicationOnCreate")
        assertThat(scheduledTimeout).isNotNull()
        scheduledTimeout!!.invoke()
        assertThat(timeoutHarness.hookedMethods.all { it.unhooked }).isTrue()
    }

    @Test
    fun givenCompletedAnyPresentGroup_whenNewUnpackedLoaderAttaches_thenReevaluatesAndHooksNewMethod() {
        val policy = buildPackageHookPolicy(
            targetPackage = "com.example.packed",
            targetApkIdentity = identity1,
            blockedSdks = listOf(
                BlockedSdkPolicy.anyPresent("com.example.ad", listOf(staticDesc)),
                BlockedSdkPolicy.anyPresent(
                    "com.example.pending",
                    listOf("method:L${SampleFinalSdk::class.java.name.replace('.', '/')};->notPresent(I)V"),
                ),
            ),
        )
        val harness = FakeXposedHarness(XposedInterface.PROP_CAP_REMOTE)
        val stubLoader = object : ClassLoader(null) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> = throw ClassNotFoundException(name)
        }
        val coordinator = SdkHookCoordinator(
            xposed = harness.xposed,
            policy = policy,
            ownership = SdkLoaderOwnership(moduleClassLoader = null),
            scheduleCleanup = { null },
        )
        coordinator.onPackageReady(classLoader = stubLoader, isFirstPackage = true)
        val attachObserver = harness.hookedMethods.single { it.method.name == "attach" }
        val unpackedContext = fakeContext("com.example.packed", loader)
        val packedApp = fakeApplication(unpackedContext)
        attachObserver.interceptor.intercept(dummyChain(receiver = packedApp, args = listOf(unpackedContext)))
        assertThat(harness.hookedMethods.map { it.method.name }).contains("init")

        // A second distinct loader delivering the same class still re-evaluates without duplicating identical Method.
        val childLoader = object : ClassLoader(loader) {}
        val onCreateObserver = harness.hookedMethods.single { it.method.name == "callApplicationOnCreate" }
        val secondContext = fakeContext("com.example.packed", childLoader)
        onCreateObserver.interceptor.intercept(dummyChain(args = listOf(fakeApplication(secondContext))))
        assertThat(harness.hookedMethods.count { it.method.name == "init" }).isEqualTo(1)
        assertThat(onCreateObserver.unhooked).isTrue()
    }

    @Test
    fun givenMissingRemoteCapability_whenApplyingHooks_thenDoesNothing() {
        val harness = FakeXposedHarness(frameworkProperties = 0L)

        val count = applySdkInitHooks(
            xposed = harness.xposed,
            packageName = "com.example.target",
            classLoader = loader,
            currentTargetIdentity = identity1,
            moduleClassLoader = null,
            coordinators = ConcurrentHashMap(),
        )

        assertThat(count).isEqualTo(0)
        assertThat(harness.hookedMethods).isEmpty()
    }

    @Test
    fun givenStaleApkIdentity_whenApplyingHooks_thenSkipsAllHooks() {
        val policy = buildPackageHookPolicy(
            targetPackage = "com.example.target",
            targetApkIdentity = identity1,
            blockedSdks = listOf(BlockedSdkPolicy.exactAll("com.example.ad", listOf(staticDesc))),
        )
        val harness = FakeXposedHarness(
            frameworkProperties = XposedInterface.PROP_CAP_REMOTE,
            prefsByGroup = mapOf(
                SdkHookContract.sdkHookPrefsGroup("com.example.target") to mapOf(
                    SdkHookContract.PREFS_KEY_POLICY to encodePackageHookPolicy(policy),
                ),
            ),
        )

        val count = applySdkInitHooks(
            xposed = harness.xposed,
            packageName = "com.example.target",
            classLoader = loader,
            currentTargetIdentity = identity2,
            moduleClassLoader = null,
            coordinators = ConcurrentHashMap(),
        )

        assertThat(count).isEqualTo(0)
        assertThat(harness.hookedMethods).isEmpty()
    }

    @Test
    fun givenMismatchedTargetPackage_whenApplyingHooks_thenSkipsAllHooks() {
        val policy = buildPackageHookPolicy(
            targetPackage = "com.example.other",
            targetApkIdentity = identity1,
            blockedSdks = listOf(BlockedSdkPolicy.exactAll("com.example.ad", listOf(staticDesc))),
        )
        val harness = FakeXposedHarness(
            frameworkProperties = XposedInterface.PROP_CAP_REMOTE,
            prefsByGroup = mapOf(
                SdkHookContract.sdkHookPrefsGroup("com.example.target") to mapOf(
                    SdkHookContract.PREFS_KEY_POLICY to encodePackageHookPolicy(policy),
                ),
            ),
        )

        val count = applySdkInitHooks(
            xposed = harness.xposed,
            packageName = "com.example.target",
            classLoader = loader,
            currentTargetIdentity = identity1,
            moduleClassLoader = null,
            coordinators = ConcurrentHashMap(),
        )

        assertThat(count).isEqualTo(0)
        assertThat(harness.hookedMethods).isEmpty()
    }

    @Test
    fun givenCorruptedPolicyJson_whenApplyingHooks_thenFailsClosed() {
        val harness = FakeXposedHarness(
            frameworkProperties = XposedInterface.PROP_CAP_REMOTE,
            prefsByGroup = mapOf(
                SdkHookContract.sdkHookPrefsGroup("com.example.target") to mapOf(
                    SdkHookContract.PREFS_KEY_POLICY to "{not-valid-json",
                ),
            ),
        )

        val count = applySdkInitHooks(
            xposed = harness.xposed,
            packageName = "com.example.target",
            classLoader = loader,
            currentTargetIdentity = identity1,
            moduleClassLoader = null,
            coordinators = ConcurrentHashMap(),
        )

        assertThat(count).isEqualTo(0)
        assertThat(harness.hookedMethods).isEmpty()
    }

    private fun fakeContext(pkg: String, cl: ClassLoader): Context = object : ContextWrapper(ApplicationProvider.getApplicationContext()) {
        override fun getPackageName(): String = pkg
        override fun getClassLoader(): ClassLoader = cl
    }

    private fun fakeApplication(base: Context): Application = object : Application() {
        init {
            attachBaseContext(base)
        }
    }
}

private data class RecordedHook(
    val method: Method,
    val exceptionMode: XposedInterface.ExceptionMode?,
    val interceptor: XposedInterface.Hooker,
    var unhooked: Boolean = false,
)

private class FakeXposedHarness(
    private val frameworkProperties: Long,
    private val prefsByGroup: Map<String, Map<String, String>> = emptyMap(),
    var failOnMethodName: String? = null,
) {
    val hookedMethods = mutableListOf<RecordedHook>()

    val xposed: XposedInterface = Proxy.newProxyInstance(
        XposedInterface::class.java.classLoader,
        arrayOf(XposedInterface::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getFrameworkProperties" -> frameworkProperties
            "getRemotePreferences" -> fakeSharedPrefs(prefsByGroup[args[0] as String].orEmpty())
            "hook" -> hookBuilder(args[0] as Method)
            "log" -> Unit
            else -> error("Unexpected XposedInterface call: ${method.name}")
        }
    } as XposedInterface

    private fun hookBuilder(targetMethod: Method): XposedInterface.HookBuilder {
        var mode: XposedInterface.ExceptionMode? = null
        lateinit var proxy: XposedInterface.HookBuilder
        proxy = Proxy.newProxyInstance(
            XposedInterface.HookBuilder::class.java.classLoader,
            arrayOf(XposedInterface.HookBuilder::class.java),
        ) { _, method, args ->
            when (method.name) {
                "setExceptionMode" -> {
                    mode = args[0] as XposedInterface.ExceptionMode
                    proxy
                }

                "intercept" -> {
                    if (failOnMethodName != null && targetMethod.name == failOnMethodName) {
                        throw IllegalStateException("Simulated hook failure for ${targetMethod.name}")
                    }
                    val recorded = RecordedHook(
                        method = targetMethod,
                        exceptionMode = mode,
                        interceptor = args[0] as XposedInterface.Hooker,
                    )
                    hookedMethods += recorded
                    fakeHandle(recorded)
                }

                else -> proxy
            }
        } as XposedInterface.HookBuilder
        return proxy
    }

    private fun fakeHandle(recorded: RecordedHook): XposedInterface.HookHandle = Proxy.newProxyInstance(
        XposedInterface.HookHandle::class.java.classLoader,
        arrayOf(XposedInterface.HookHandle::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getExecutable" -> recorded.method

            "unhook" -> {
                recorded.unhooked = true
                Unit
            }

            else -> error("Unexpected HookHandle call: ${method.name}")
        }
    } as XposedInterface.HookHandle

    private fun fakeSharedPrefs(values: Map<String, String>): SharedPreferences = Proxy.newProxyInstance(
        SharedPreferences::class.java.classLoader,
        arrayOf(SharedPreferences::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getString" -> values[args[0] as String] ?: args[1]
            else -> error("Unexpected SharedPreferences call: ${method.name}")
        }
    } as SharedPreferences
}

private fun dummyChain(
    receiver: Any? = null,
    args: List<Any?> = emptyList(),
    onProceed: () -> Any? = { null },
): XposedInterface.Chain = Proxy.newProxyInstance(
    XposedInterface.Chain::class.java.classLoader,
    arrayOf(XposedInterface.Chain::class.java),
) { _, method, callArgs ->
    when (method.name) {
        "getThisObject" -> receiver
        "getArgs" -> args
        "getArg" -> args[callArgs[0] as Int]
        "proceed" -> onProceed()
        else -> error("Unexpected Chain call: ${method.name}")
    }
} as XposedInterface.Chain
