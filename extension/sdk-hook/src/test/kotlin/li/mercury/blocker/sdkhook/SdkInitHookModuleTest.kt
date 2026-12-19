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

import android.content.SharedPreferences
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SdkInitHookModuleTest {
    private val loader: ClassLoader = checkNotNull(SampleFinalSdk::class.java.classLoader)
    private val staticDesc = "method:L${SampleFinalSdk::class.java.name.replace('.', '/')};->init(Ljava/lang/String;)V"
    private val openOwner = SampleOpenSdk::class.java.name.replace('.', '/')
    private val fluentDesc = "instance:L$openOwner;->fluentInit()L$openOwner;"
    private val providerDesc = "component:provider:${SampleRealInitProvider::class.java.name}"
    private val identity1 = SdkHookContract.sha256Hex("runtime-target/1\nuid=10123\nbase.apk:100:1")
    private val identity2 = SdkHookContract.sha256Hex("runtime-target/1\nuid=10123\nbase.apk:200:2")

    @Test
    fun givenValidPolicyAndMatchingIdentity_whenApplyingHooks_thenHooksMethodsWithProtectiveMode() {
        val policy = buildPackageHookPolicy(
            targetPackage = "com.example.target",
            targetApkIdentity = identity1,
            blockedSdks = listOf(
                BlockedSdkPolicy(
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
        )

        assertThat(count).isEqualTo(3)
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
    fun givenMissingRemoteCapability_whenApplyingHooks_thenDoesNothing() {
        val harness = FakeXposedHarness(frameworkProperties = 0L)

        val count = applySdkInitHooks(
            xposed = harness.xposed,
            packageName = "com.example.target",
            classLoader = loader,
            currentTargetIdentity = identity1,
        )

        assertThat(count).isEqualTo(0)
        assertThat(harness.hookedMethods).isEmpty()
    }

    @Test
    fun givenStaleApkIdentity_whenApplyingHooks_thenSkipsAllHooks() {
        val policy = buildPackageHookPolicy(
            targetPackage = "com.example.target",
            targetApkIdentity = identity1,
            blockedSdks = listOf(BlockedSdkPolicy("com.example.ad", listOf(staticDesc))),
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
        )

        assertThat(count).isEqualTo(0)
        assertThat(harness.hookedMethods).isEmpty()
    }

    @Test
    fun givenMismatchedTargetPackage_whenApplyingHooks_thenSkipsAllHooks() {
        val policy = buildPackageHookPolicy(
            targetPackage = "com.example.other",
            targetApkIdentity = identity1,
            blockedSdks = listOf(BlockedSdkPolicy("com.example.ad", listOf(staticDesc))),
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
        )

        assertThat(count).isEqualTo(0)
        assertThat(harness.hookedMethods).isEmpty()
    }
}

private data class RecordedHook(
    val method: Method,
    val exceptionMode: XposedInterface.ExceptionMode?,
    val interceptor: XposedInterface.Hooker,
)

private class FakeXposedHarness(
    private val frameworkProperties: Long,
    private val prefsByGroup: Map<String, Map<String, String>> = emptyMap(),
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
                    hookedMethods += RecordedHook(
                        method = targetMethod,
                        exceptionMode = mode,
                        interceptor = args[0] as XposedInterface.Hooker,
                    )
                    null
                }

                else -> proxy
            }
        } as XposedInterface.HookBuilder
        return proxy
    }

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

private fun dummyChain(receiver: Any? = null): XposedInterface.Chain = Proxy.newProxyInstance(
    XposedInterface.Chain::class.java.classLoader,
    arrayOf(XposedInterface.Chain::class.java),
) { _, method, _ ->
    when (method.name) {
        "getThisObject" -> receiver
        else -> error("Unexpected Chain call: ${method.name}")
    }
} as XposedInterface.Chain
