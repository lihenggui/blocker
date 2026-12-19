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

package com.merxury.blocker.core.sdkhook.contract

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class SdkHookPolicyTest {
    private val validApkIdentity = SdkHookContract.sha256Hex("base.apk:100:200")

    @Test
    fun givenValidVoidMethodsAndProviders_whenParsed_thenReturnsExpectedEntries() {
        val staticMethod = parseHookableEntryPoint("method:Lcom/example/ads/AdsSdk;->init(Landroid/content/Context;)V")
        assertThat(staticMethod).isEqualTo(
            ParsedEntryPoint.Method(
                descriptor = ParsedMethodDescriptor(
                    ownerClassName = "com.example.ads.AdsSdk",
                    methodName = "init",
                    parameterDescriptors = listOf("Landroid/content/Context;"),
                    returnDescriptor = "V",
                ),
                isStatic = true,
            ),
        )

        val instanceMethod = parseHookableEntryPoint("instance:Lcom/example/ads/Client;->start([Ljava/lang/String;I)V")
        assertThat(instanceMethod).isEqualTo(
            ParsedEntryPoint.Method(
                descriptor = ParsedMethodDescriptor(
                    ownerClassName = "com.example.ads.Client",
                    methodName = "start",
                    parameterDescriptors = listOf("[Ljava/lang/String;", "I"),
                    returnDescriptor = "V",
                ),
                isStatic = false,
            ),
        )

        val provider = parseHookableEntryPoint("component:provider:com.example.ads.AdsInitProvider")
        assertThat(provider).isEqualTo(ParsedEntryPoint.Provider("com.example.ads.AdsInitProvider"))

        val boolMethod = parseHookableEntryPoint("method:Lcom/example/ads/AdsSdk;->init()Z")
        assertThat(boolMethod).isEqualTo(
            ParsedEntryPoint.Method(
                descriptor = ParsedMethodDescriptor(
                    ownerClassName = "com.example.ads.AdsSdk",
                    methodName = "init",
                    parameterDescriptors = emptyList(),
                    returnDescriptor = "Z",
                ),
                isStatic = true,
            ),
        )

        val initializer = parseHookableEntryPoint("initializer:com.example.ads.AdsInitializer")
        assertThat(initializer).isEqualTo(ParsedEntryPoint.Initializer("com.example.ads.AdsInitializer"))

        val fluentInstance = parseHookableEntryPoint(
            "instance:Lcom/appsflyer/AppsFlyerLib;->init(Ljava/lang/String;)Lcom/appsflyer/AppsFlyerLib;",
        )
        assertThat(fluentInstance).isEqualTo(
            ParsedEntryPoint.Method(
                descriptor = ParsedMethodDescriptor(
                    ownerClassName = "com.appsflyer.AppsFlyerLib",
                    methodName = "init",
                    parameterDescriptors = listOf("Ljava/lang/String;"),
                    returnDescriptor = "Lcom/appsflyer/AppsFlyerLib;",
                ),
                isStatic = false,
            ),
        )
        assertThat(
            methodReturnStrategy((fluentInstance as ParsedEntryPoint.Method).descriptor, isStatic = false),
        ).isEqualTo(HookReturnStrategy.RETURN_THIS)
    }

    @Test
    fun givenUnsafeOrDisallowedEntries_whenParsed_thenRejectsThem() {
        val rejected = listOf(
            "method:Lcom/example/ads/AdsSdk;->init()Lkotlin/Unit;",
            "method:Lcom/example/ads/AdsSdk;->init()Ljava/lang/Object;",
            "method:Lcom/example/ads/AdsSdk;->getInstance()Lcom/example/ads/AdsSdk;",
            "instance:Lcom/example/ads/AdsSdk;->init()Lcom/example/ads/Other;",
            "method:Lcom/example/ads/AdsSdk;->init()I",
            "method:Lcom/example/ads/AdsSdk;-><init>()V",
            "method:Lcom/example/ads/AdsSdk;-><clinit>()V",
            "method:Landroid/app/Application;->onCreate()V",
            "method:Landroidx/work/WorkManager;->initialize()V",
            "method:Ljava/lang/System;->loadLibrary(Ljava/lang/String;)V",
            "component:provider:androidx.startup.InitializationProvider",
            "component:provider:android.content.ContentProvider",
            "initializer:androidx.work.WorkManagerInitializer",
            "constructor:Lcom/example/ads/AdsSdk;-><init>()V",
            "not-a-valid-entry",
        )
        for (entry in rejected) {
            assertThat(parseHookableEntryPoint(entry)).isNull()
        }
    }

    @Test
    fun givenV2PolicyWithMixedGroups_whenEncodedAndDecoded_thenRoundTripsDeterministically() {
        val policy = buildPackageHookPolicy(
            targetPackage = "com.target.app",
            targetApkIdentity = validApkIdentity,
            blockedSdks = listOf(
                BlockedSdkPolicy.exactAll(
                    sdkId = "rule-24",
                    entryPoints = listOf(
                        "method:Lcom/example/ads/Ads;->init()V",
                        "component:provider:com.example.ads.AdsProvider",
                    ),
                ),
                BlockedSdkPolicy.anyPresent(
                    sdkId = "com.example.analytics",
                    entryPoints = listOf(
                        "instance:Lcom/example/analytics/Tracker;->start()V",
                        "method:Lcom/example/analytics/Tracker;->init(Landroid/content/Context;)V",
                    ),
                ),
            ),
        )
        assertThat(policy.schemaVersion).isEqualTo(SdkHookContract.POLICY_SCHEMA_VERSION)
        assertThat(policy.requiresSchemaV2()).isTrue()

        val encoded = encodePackageHookPolicy(policy)
        val decoded = decodePackageHookPolicy(encoded)
        assertThat(decoded).isEqualTo(policy)
        assertThat(decoded?.blockedSdks?.map { it.sdkId }).containsExactly("com.example.analytics", "rule-24").inOrder()
    }

    @Test
    fun givenV1Policy_whenEncodedAndDecoded_thenMapsIntoSingleExactAllGroup() {
        val v1Policy = buildPackageHookPolicy(
            targetPackage = "com.target.app",
            targetApkIdentity = validApkIdentity,
            blockedSdks = listOf(
                BlockedSdkPolicy.exactAll(
                    sdkId = "rule-24",
                    entryPoints = listOf(
                        "method:Lcom/example/ads/Ads;->init()V",
                        "component:provider:com.example.ads.AdsProvider",
                    ),
                ),
            ),
            schemaVersion = SdkHookContract.POLICY_SCHEMA_VERSION_V1,
        )
        assertThat(v1Policy.schemaVersion).isEqualTo(1)
        assertThat(v1Policy.requiresSchemaV2()).isFalse()

        val encoded = encodePackageHookPolicy(v1Policy)
        assertThat(encoded).contains("\"entryPoints\"")
        assertThat(encoded).doesNotContain("\"groups\"")

        val decoded = decodePackageHookPolicy(encoded)
        assertThat(decoded).isEqualTo(v1Policy)
        assertThat(decoded?.blockedSdks?.single()?.groups).containsExactly(
            HookTargetGroup(
                mode = HookResolutionMode.EXACT_ALL,
                entryPoints = listOf(
                    "component:provider:com.example.ads.AdsProvider",
                    "method:Lcom/example/ads/Ads;->init()V",
                ),
            ),
        )
    }

    @Test
    fun givenAnyPresentGroupWithV1Schema_whenBuilding_thenRejectsWithoutSilentDowngrade() {
        val result = runCatching {
            buildPackageHookPolicy(
                targetPackage = "com.target.app",
                targetApkIdentity = validApkIdentity,
                blockedSdks = listOf(
                    BlockedSdkPolicy.anyPresent("rule-24", listOf("method:Lcom/example/ads/Ads;->init()V")),
                ),
                schemaVersion = SdkHookContract.POLICY_SCHEMA_VERSION_V1,
            )
        }
        assertThat(result.isFailure).isTrue()
    }

    @Test
    fun givenInitializerInAnyPresentGroup_whenBuilding_thenRejects() {
        val result = runCatching {
            buildPackageHookPolicy(
                targetPackage = "com.target.app",
                targetApkIdentity = validApkIdentity,
                blockedSdks = listOf(
                    BlockedSdkPolicy.anyPresent("rule-24", listOf("initializer:com.example.ads.AdsInitializer")),
                ),
            )
        }
        assertThat(result.isFailure).isTrue()
    }

    @Test
    fun givenExcessGroupsOrCandidateOwners_whenBuilding_thenRejects() {
        val tooManyGroups = (1..(SdkHookContract.MAX_GROUPS_PER_SDK + 1)).map { idx ->
            HookTargetGroup(
                mode = HookResolutionMode.ANY_PRESENT,
                entryPoints = listOf("method:Lcom/example/ads/Owner$idx;->init()V"),
            )
        }
        assertThat(
            runCatching {
                buildPackageHookPolicy(
                    targetPackage = "com.target.app",
                    targetApkIdentity = validApkIdentity,
                    blockedSdks = listOf(BlockedSdkPolicy("rule-1", tooManyGroups)),
                )
            }.isFailure,
        ).isTrue()

        val tooManyCandidateOwners = (1..(SdkHookContract.MAX_CANDIDATE_OWNERS_PER_PACKAGE + 1)).map { idx ->
            "method:Lcom/example/owner$idx/Sdk;->init()V"
        }
        assertThat(
            runCatching {
                buildPackageHookPolicy(
                    targetPackage = "com.target.app",
                    targetApkIdentity = validApkIdentity,
                    blockedSdks = listOf(BlockedSdkPolicy.anyPresent("rule-1", tooManyCandidateOwners)),
                )
            }.isFailure,
        ).isTrue()

        // Raw entry count must be enforced before deduplication (L1).
        val duplicateOverLimit = List(SdkHookContract.MAX_ENTRY_POINTS_PER_PACKAGE + 1) {
            "method:Lcom/example/ads/Ads;->init()V"
        }
        assertThat(
            runCatching {
                buildPackageHookPolicy(
                    targetPackage = "com.target.app",
                    targetApkIdentity = validApkIdentity,
                    blockedSdks = listOf(BlockedSdkPolicy.exactAll("rule-1", duplicateOverLimit)),
                )
            }.isFailure,
        ).isTrue()
    }

    @Test
    fun givenTamperedOrUnknownFieldJson_whenDecoded_thenReturnsNull() {
        val policy = buildPackageHookPolicy(
            targetPackage = "com.target.app",
            targetApkIdentity = validApkIdentity,
            blockedSdks = listOf(
                BlockedSdkPolicy.exactAll("rule-1", listOf("method:Lcom/example/Sdk;->init()V")),
            ),
        )
        val encoded = encodePackageHookPolicy(policy)
        assertThat(decodePackageHookPolicy(encoded.replace(policy.policyRevision, "0".repeat(64)))).isNull()
        assertThat(decodePackageHookPolicy(encoded.dropLast(1) + ""","extra":true}""")).isNull()
        assertThat(
            decodePackageHookPolicy(
                """{"schemaVersion":3,"targetPackage":"com.a.b","targetApkIdentity":"","policyRevision":"${"a".repeat(64)}","blockedSdks":[]}""",
            ),
        ).isNull()
        assertThat(
            decodePackageHookPolicy(
                """{"targetPackage":"com.a.b","targetApkIdentity":"","policyRevision":"${"a".repeat(64)}","blockedSdks":[]}""",
            ),
        ).isNull()
    }

    @Test
    fun givenUnsupportedSchemaVersion_whenEncoding_thenThrows() {
        val valid = buildPackageHookPolicy(
            targetPackage = "com.target.app",
            targetApkIdentity = validApkIdentity,
            blockedSdks = listOf(BlockedSdkPolicy.exactAll("rule-1", listOf("method:Lcom/example/Sdk;->init()V"))),
        )
        val wrongVersion = valid.copy(schemaVersion = SdkHookContract.POLICY_SCHEMA_VERSION + 1)
        val failed = runCatching { encodePackageHookPolicy(wrongVersion) }.isFailure
        assertThat(failed).isTrue()
    }

    @Test
    fun givenEmptyClearPolicy_whenEncodedAndDecodedInV1AndV2_thenSucceeds() {
        for (version in listOf(SdkHookContract.POLICY_SCHEMA_VERSION_V1, SdkHookContract.POLICY_SCHEMA_VERSION)) {
            val empty = buildPackageHookPolicy(
                targetPackage = "com.target.app",
                targetApkIdentity = "",
                blockedSdks = emptyList(),
                schemaVersion = version,
            )
            val decoded = decodePackageHookPolicy(encodePackageHookPolicy(empty))
            assertThat(decoded).isEqualTo(empty)
            assertThat(decoded?.schemaVersion).isEqualTo(version)
            assertThat(decoded?.blockedSdks).isEmpty()
        }
    }

    @Test
    fun givenApkEntriesInDifferentOrder_whenComputingIdentity_thenProducesSameDigest() {
        val first = computeRuntimeTargetIdentity(
            targetUid = 10123,
            apkFiles = listOf(
                RuntimeApkFile("split_b.apk", 20L, 2L),
                RuntimeApkFile("base.apk", 10L, 1L),
            ),
        )
        val second = computeRuntimeTargetIdentity(
            targetUid = 10123,
            apkFiles = listOf(
                RuntimeApkFile("base.apk", 10L, 1L),
                RuntimeApkFile("split_b.apk", 20L, 2L),
            ),
        )
        val differentProfileUid = computeRuntimeTargetIdentity(
            targetUid = 1010123,
            apkFiles = listOf(
                RuntimeApkFile("base.apk", 10L, 1L),
                RuntimeApkFile("split_b.apk", 20L, 2L),
            ),
        )
        assertThat(first).isNotNull()
        assertThat(first).isEqualTo(second)
        assertThat(first).isNotEqualTo(differentProfileUid)
    }

    @Test
    fun givenInvalidRuntimeIdentityInputs_whenComputingIdentity_thenReturnsNull() {
        val validFile = RuntimeApkFile("base.apk", 10L, 1L)
        assertThat(computeRuntimeTargetIdentity(0, listOf(validFile))).isNull()
        assertThat(computeRuntimeTargetIdentity(-1, listOf(validFile))).isNull()
        assertThat(computeRuntimeTargetIdentity(10123, emptyList())).isNull()
        assertThat(computeRuntimeTargetIdentity(10123, listOf(RuntimeApkFile(" ", 10L, 1L)))).isNull()
        assertThat(computeRuntimeTargetIdentity(10123, listOf(RuntimeApkFile("base.apk", 0L, 1L)))).isNull()
        assertThat(computeRuntimeTargetIdentity(10123, listOf(RuntimeApkFile("base.apk", 10L, 0L)))).isNull()
        assertThat(computeRuntimeTargetIdentity(10123, listOf(validFile, validFile))).isNull()
    }
}
