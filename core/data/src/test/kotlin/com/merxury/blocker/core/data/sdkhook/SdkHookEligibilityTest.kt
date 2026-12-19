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

package com.merxury.blocker.core.data.sdkhook

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.sdk.SdkDexCoverage
import com.merxury.blocker.core.model.sdk.SdkEntryPoint
import com.merxury.blocker.core.model.sdk.SdkEvidence
import com.merxury.blocker.core.model.sdk.SdkHookEligibility
import com.merxury.blocker.core.model.sdk.SdkInitSpec
import com.merxury.blocker.core.model.sdk.SdkInitialization
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.model.sdk.SdkMatchClause
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkStartup
import org.junit.Test

class SdkHookEligibilityTest {
    private val app = AppKey("com.example.target", UserId.SYSTEM)
    private val rule = SdkRule(
        id = "com.example.ads",
        name = "Example Ads",
        match = listOf(SdkMatchClause(allOf = listOf("class:com.example.ads.AdsSdk"))),
    )

    @Test
    fun givenAllConcreteVoidMethodsAndProvider_whenEvaluating_thenReturnsSupportedExactAll() {
        val match = matchWith(
            initialization = listOf(
                SdkInitialization(
                    route = SdkStartup.EXPLICIT,
                    entryPoint = SdkEntryPoint.StaticMethod("Lcom/example/ads/AdsSdk;->init(Landroid/content/Context;)V"),
                    concrete = true,
                ),
                SdkInitialization(
                    route = SdkStartup.AUTOMATIC,
                    entryPoint = SdkEntryPoint.Provider("com.example.ads.AdsInitProvider"),
                    concrete = true,
                ),
            ),
        )

        val result = evaluateSdkHookEligibility(match)
        assertThat(result).isEqualTo(
            SdkHookEligibility.Supported.exactAll(
                entryPoints = listOf(
                    "component:provider:com.example.ads.AdsInitProvider",
                    "method:Lcom/example/ads/AdsSdk;->init(Landroid/content/Context;)V",
                ),
            ),
        )
    }

    @Test
    fun givenConcreteBooleanMethodAndInitializer_whenEvaluating_thenReturnsSupportedExactAll() {
        val mixedWithBoolean = matchWith(
            initialization = listOf(
                SdkInitialization(
                    route = SdkStartup.EXPLICIT,
                    entryPoint = SdkEntryPoint.StaticMethod("Lcom/example/ads/AdsSdk;->init()V"),
                    concrete = true,
                ),
                SdkInitialization(
                    route = SdkStartup.EXPLICIT,
                    entryPoint = SdkEntryPoint.StaticMethod("Lcom/example/ads/AdsSdk;->initWithResult()Z"),
                    concrete = true,
                ),
                SdkInitialization(
                    route = SdkStartup.AUTOMATIC,
                    entryPoint = SdkEntryPoint.Initializer("com.example.ads.AdsInitializer"),
                    concrete = true,
                ),
            ),
        )
        assertThat(evaluateSdkHookEligibility(mixedWithBoolean)).isEqualTo(
            SdkHookEligibility.Supported.exactAll(
                entryPoints = listOf(
                    "initializer:com.example.ads.AdsInitializer",
                    "method:Lcom/example/ads/AdsSdk;->init()V",
                    "method:Lcom/example/ads/AdsSdk;->initWithResult()Z",
                ),
            ),
        )
    }

    @Test
    fun givenAnyNonConcreteOrObjectReturnEntry_whenEvaluating_thenReturnsUnsupported() {
        val nonConcrete = matchWith(
            initialization = listOf(
                SdkInitialization(
                    route = SdkStartup.EXPLICIT,
                    entryPoint = SdkEntryPoint.InstanceMethod("Lcom/example/ads/Client;->start()V"),
                    concrete = false,
                ),
            ),
        )
        assertThat(evaluateSdkHookEligibility(nonConcrete)).isEqualTo(SdkHookEligibility.Unsupported)

        val mixedWithObjectReturn = matchWith(
            initialization = listOf(
                SdkInitialization(
                    route = SdkStartup.EXPLICIT,
                    entryPoint = SdkEntryPoint.StaticMethod("Lcom/example/ads/AdsSdk;->init()V"),
                    concrete = true,
                ),
                SdkInitialization(
                    route = SdkStartup.EXPLICIT,
                    entryPoint = SdkEntryPoint.StaticMethod("Lcom/example/ads/AdsSdk;->initWithObject()Ljava/lang/Object;"),
                    concrete = true,
                ),
            ),
        )
        assertThat(evaluateSdkHookEligibility(mixedWithObjectReturn)).isEqualTo(SdkHookEligibility.Unsupported)
    }

    @Test
    fun givenUnreadableStartupMetadataOnCompleteDex_whenEvaluating_thenReturnsMetadataIncomplete() {
        val match = matchWith(
            metadataReadable = true,
            startupMetadataReadable = false,
            initialization = listOf(
                SdkInitialization(
                    route = SdkStartup.EXPLICIT,
                    entryPoint = SdkEntryPoint.StaticMethod("Lcom/example/ads/AdsSdk;->init()V"),
                    concrete = true,
                ),
            ),
        )

        assertThat(evaluateSdkHookEligibility(match)).isEqualTo(SdkHookEligibility.MetadataIncomplete)
    }

    @Test
    fun givenNoObservedStartupPaths_whenEvaluating_thenReturnsUnsupported() {
        assertThat(evaluateSdkHookEligibility(matchWith(initialization = emptyList())))
            .isEqualTo(SdkHookEligibility.Unsupported)
    }

    @Test
    fun givenDefinedInitWithoutStaticCaller_whenEvaluating_thenSupportsConcreteHookableAndFluentEntries() {
        val definedOnly = matchWith(
            initialization = emptyList(),
            definedInitialization = listOf(
                SdkInitialization(
                    route = SdkStartup.EXPLICIT,
                    entryPoint = SdkEntryPoint.StaticMethod("Lcom/example/ads/AdsSdk;->init()V"),
                    concrete = true,
                ),
                SdkInitialization(
                    route = SdkStartup.EXPLICIT,
                    entryPoint = SdkEntryPoint.InstanceMethod("Lcom/example/ads/Client;->init()Lcom/example/ads/Client;"),
                    concrete = true,
                ),
                // Unused unhookable overload should not poison hookable defined entries.
                SdkInitialization(
                    route = SdkStartup.EXPLICIT,
                    entryPoint = SdkEntryPoint.StaticMethod("Lcom/example/ads/AdsSdk;->initObj()Ljava/lang/Object;"),
                    concrete = true,
                ),
            ),
        )
        assertThat(evaluateSdkHookEligibility(definedOnly)).isEqualTo(
            SdkHookEligibility.Supported.exactAll(
                entryPoints = listOf(
                    "instance:Lcom/example/ads/Client;->init()Lcom/example/ads/Client;",
                    "method:Lcom/example/ads/AdsSdk;->init()V",
                ),
            ),
        )
    }

    @Test
    fun givenExclusiveManifestMatch_whenEvaluating_thenDerivesSafeAnyPresentCandidatesExcludingInitializersAndUnrunnableProviders() {
        val catalogRule = SdkRule(
            id = "com.example.packed",
            name = "Packed SDK",
            match = listOf(
                SdkMatchClause(
                    allOf = listOf("class:com.example.packed.Sdk"),
                    initialization = listOf(
                        SdkInitSpec(SdkStartup.EXPLICIT, "method:Lcom/example/packed/Sdk;->init(Landroid/content/Context;)V"),
                        SdkInitSpec(SdkStartup.EXPLICIT, "method:Lcom/example/packed/Sdk;->initBool()Z"),
                        SdkInitSpec(SdkStartup.EXPLICIT, "instance:Lcom/example/packed/Client;->setup()Lcom/example/packed/Client;"),
                        SdkInitSpec(SdkStartup.EXPLICIT, "method:Lcom/example/packed/Sdk;->create()Ljava/lang/Object;"),
                        SdkInitSpec(SdkStartup.AUTOMATIC, "initializer:com.example.packed.SdkInitializer"),
                        SdkInitSpec(SdkStartup.AUTOMATIC, "component:provider:com.example.packed.ExclusiveRunnableProvider"),
                        SdkInitSpec(SdkStartup.AUTOMATIC, "component:provider:com.example.packed.ExclusiveDisabledProvider"),
                        SdkInitSpec(SdkStartup.AUTOMATIC, "component:provider:com.example.shared.SharedProvider"),
                    ),
                ),
            ),
            components = listOf(
                "component:provider:com.example.packed.ExclusiveRunnableProvider",
                "component:provider:com.example.packed.ExclusiveDisabledProvider",
            ),
            sharedComponents = listOf("component:provider:com.example.shared.SharedProvider"),
        )
        val match = matchWith(
            rule = catalogRule,
            evidence = SdkEvidence.EXCLUSIVE_MANIFEST,
            dexCoverage = SdkDexCoverage.UNREADABLE,
            initialization = emptyList(),
            startupMetadataReadable = false,
            runnableAutomaticProviders = setOf(
                "component:provider:com.example.packed.ExclusiveRunnableProvider",
                "component:provider:com.example.shared.SharedProvider",
            ),
        )

        assertThat(evaluateSdkHookEligibility(match)).isEqualTo(
            SdkHookEligibility.Supported.anyPresent(
                entryPoints = listOf(
                    "component:provider:com.example.packed.ExclusiveRunnableProvider",
                    "instance:Lcom/example/packed/Client;->setup()Lcom/example/packed/Client;",
                    "method:Lcom/example/packed/Sdk;->init(Landroid/content/Context;)V",
                    "method:Lcom/example/packed/Sdk;->initBool()Z",
                ),
            ),
        )
    }

    @Test
    fun givenPartialDexCodeMatch_whenEvaluating_thenDerivesAnyPresentCandidates() {
        val catalogRule = SdkRule(
            id = "com.example.partial",
            name = "Partial SDK",
            match = listOf(
                SdkMatchClause(
                    allOf = listOf("class:com.example.partial.Sdk"),
                    initialization = listOf(
                        SdkInitSpec(SdkStartup.EXPLICIT, "method:Lcom/example/partial/Sdk;->init()V"),
                    ),
                ),
            ),
        )
        val match = matchWith(
            rule = catalogRule,
            evidence = SdkEvidence.CODE,
            dexCoverage = SdkDexCoverage.PARTIAL,
            initialization = emptyList(),
            startupMetadataReadable = false,
        )

        assertThat(evaluateSdkHookEligibility(match)).isEqualTo(
            SdkHookEligibility.Supported.anyPresent(
                entryPoints = listOf("method:Lcom/example/partial/Sdk;->init()V"),
            ),
        )
    }

    private fun matchWith(
        rule: SdkRule = this.rule,
        evidence: SdkEvidence = SdkEvidence.CODE,
        dexCoverage: SdkDexCoverage = SdkDexCoverage.COMPLETE,
        initialization: List<SdkInitialization>,
        definedInitialization: List<SdkInitialization> = emptyList(),
        runnableAutomaticProviders: Set<String> = emptySet(),
        metadataReadable: Boolean = true,
        startupMetadataReadable: Boolean = true,
    ) = SdkMatch(
        app = app,
        rule = rule,
        evidence = evidence,
        dexCoverage = dexCoverage,
        initialization = initialization,
        definedInitialization = definedInitialization,
        runnableAutomaticProviders = runnableAutomaticProviders,
        metadataReadable = metadataReadable,
        startupMetadataReadable = startupMetadataReadable,
        callers = emptyList(),
        callersTruncated = false,
        apkSetRevision = "rev",
        recognitionRevision = "rec",
    )
}
