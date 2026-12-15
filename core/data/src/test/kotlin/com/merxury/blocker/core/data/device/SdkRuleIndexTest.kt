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

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.sdk.SdkCapabilityCondition
import com.merxury.blocker.core.model.sdk.SdkCapabilityKind
import com.merxury.blocker.core.model.sdk.SdkEntryPoint
import com.merxury.blocker.core.model.sdk.SdkInitSpec
import com.merxury.blocker.core.model.sdk.SdkInitialization
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkStartup
import com.merxury.blocker.core.model.sdk.SdkVariant
import org.junit.Assert.assertThrows
import org.junit.Test

class SdkRuleIndexTest {
    private val app = installedApp("sample.app").key
    private val primary = "class:sample.sdk.Client"
    private val variant = SdkVariant(listOf(primary))
    private val rule = SdkRule("sample.metrics", "Metrics", "analytics", variants = mapOf("main" to variant))

    @Test
    fun givenLargeCatalog_whenIndexCreated_thenMatchesTheLastRule() {
        val rules = List(5_000) { index ->
            val identity = SdkVariant(listOf("class:sample.sdk.Client$index"))
            rule.copy(id = "sample.sdk$index", variants = mapOf("main" to identity))
        }
        val index = SdkRuleIndex(rules)
        val facts = SdkFacts().apply { present.add("class:sample.sdk.Client4999") }

        val match = SdkCodeMatches(index, facts).resolve(app, SdkManifest()).single()

        assertThat(match.sdkId).isEqualTo(rules.last().id)
    }

    @Test
    fun givenLargeRule_whenMatching_thenPreservesAllVariantsAndStartupPaths() {
        val classes = List(65) { "class:sample.sdk.C$it" } + ("class:sample.sdk." + "A".repeat(513))
        val targets = List(65) { SdkInitSpec(SdkStartup.EXPLICIT, "method:Lsample/sdk/Api;->init$it()V") }
        val variants = (0..32).associate { "v$it" to SdkVariant(classes, targets) }
        val large = rule.copy(
            id = "sample." + "a".repeat(100),
            name = "A".repeat(257),
            variants = variants,
            components = List(1025) { "component:service:sample.sdk.Service$it" },
        )
        val index = SdkRuleIndex(listOf(large))
        val facts = SdkFacts().apply { present.addAll(classes) }
        val match = SdkCodeMatches(index, facts).resolve(app, SdkManifest()).single()
        assertThat(match.rule).isEqualTo(large)
        assertThat(match.variants).containsExactlyElementsIn(variants.keys)
    }

    @Test
    fun givenSharedFacts_whenMatching_thenChecksEveryConditionAndKeepsCatalogOrder() {
        val one = rule.copy(variants = mapOf("main" to SdkVariant(listOf(primary, "class:sample.sdk.One"))))
        val two = rule.copy(id = "sample.other", variants = mapOf("main" to SdkVariant(listOf(primary, "class:sample.sdk.Two"))))
        val index = SdkRuleIndex(listOf(one, two))
        val facts = SdkFacts().apply { present.addAll(listOf("class:sample.sdk.Two", "class:sample.sdk.One")) }
        assertThat(SdkCodeMatches(index, facts).resolve(app, SdkManifest())).isEmpty()
        facts.present.add(primary)
        assertThat(SdkCodeMatches(index, facts).resolve(app, SdkManifest()).map { it.rule })
            .containsExactly(one, two).inOrder()
    }

    @Test
    fun givenDuplicateIdsWithDifferentClasses_whenIndexCreated_thenRejectsTheCatalog() {
        val other = rule.copy(variants = mapOf("main" to SdkVariant(listOf("class:sample.sdk.Other"))))
        assertThrows(IllegalArgumentException::class.java) { SdkRuleIndex(listOf(rule, other)) }
    }

    @Test
    fun givenRemovedStartupMetadata_whenMatching_thenRetainsCodeIdentityWithoutInitialization() {
        val raw = """
            {"rules":[{"id":"sample.metrics","name":"Metrics","category":"analytics","variants":{
              "main":{"allOf":["$primary"],"initialization":[
                {"route":"automatic","entryPoint":"initializer:sample.sdk.Init"}
              ]}
            }}]}
        """.trimIndent()
        val index = SdkRuleIndex.decode(raw.byteInputStream())
        val evidence = SdkFacts().apply { present.addAll(listOf(primary, "class:sample.sdk.Init")) }

        val match = SdkCodeMatches(index, evidence).resolve(app, SdkManifest()).single()

        assertThat(match.sdkId).isEqualTo(rule.id)
        assertThat(match.initialization.getValue("main")).isEmpty()
    }

    @Test
    fun givenClassOnlyLibrary_whenDetected_thenReportsNoEntryPoints() {
        val index = SdkRuleIndex(listOf(rule))
        val facts = SdkFacts().apply { present.add(primary) }
        val item = SdkCodeMatches(index, facts).resolve(app, SdkManifest()).single()
        assertThat(item.sdkId).isEqualTo(rule.id)
        assertThat(item.initialization.getValue("main")).isEmpty()
    }

    @Test
    fun givenSharedOrMalformedTargets_whenIndexCreated_thenRejectsTheWholeCatalog() {
        val provider = "component:provider:androidx.startup.InitializationProvider"
        val target = SdkInitSpec(SdkStartup.AUTOMATIC, "initializer:sample.sdk.Init")
        val decoys = listOf(
            variant.copy(allOf = listOf(provider)),
            variant.copy(allOf = listOf(primary, "component:provider:sample.sdk.Init")),
            variant.copy(allOf = listOf("instance:Lsample/sdk/Api;->start()V")),
            variant.copy(allOf = listOf(primary, "initializer:sample.sdk.Init")),
            variant.copy(initialization = listOf(target.copy(entryPoint = provider))),
            variant.copy(initialization = listOf(target.copy(entryPoint = "method:Lsample/sdk/Init;->start()V"))),
            variant.copy(initialization = listOf(target.copy(route = SdkStartup.EXPLICIT))),
            variant.copy(initialization = listOf(target, target)),
            variant.copy(initialization = listOf(target.copy(entryPoint = "class:sample.sdk.Init"))),
            variant.copy(allOf = listOf("prefix:sample.sdk")),
            variant.copy(allOf = listOf("method:LClient;->start()V")),
            variant.copy(allOf = listOf("method:Lsample/sdk/Client;->start(V)V")),
            variant.copy(allOf = listOf(primary, primary)),
        )
        for (candidate in decoys) {
            assertThrows(IllegalArgumentException::class.java) {
                SdkRuleIndex(listOf(rule.copy(variants = mapOf("main" to candidate))))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SdkRuleIndex(listOf(rule, rule.copy(id = "sample.other")))
        }
    }

    @Test
    fun givenComponentClaimedByAnotherModule_whenIndexCreated_thenRejectsTheCatalog() {
        val other = rule.copy(
            id = "sample.other",
            components = listOf("component:service:sample.sdk.Client"),
            variants = mapOf("main" to SdkVariant(listOf("class:sample.sdk.Other"))),
        )
        assertThrows(IllegalArgumentException::class.java) { SdkRuleIndex(listOf(rule, other)) }
    }

    @Test
    fun givenTwoVersionsOfOneModule_whenMatching_thenReturnsOneRowWithBothVariants() {
        val extra = "class:sample.sdk.Extra"
        val variants = mapOf("first" to variant, "second" to variant.copy(allOf = listOf(primary, extra)))
        val index = SdkRuleIndex(listOf(rule.copy(variants = variants)))
        val facts = SdkFacts().apply { present.add(primary) }
        assertThat(SdkCodeMatches(index, facts).resolve(app, SdkManifest()).single().variants).containsExactly("first")
        facts.present.add(extra)
        assertThat(SdkCodeMatches(index, facts).resolve(app, SdkManifest()).single().variants).containsExactly("first", "second")
    }

    @Test
    fun givenSdkWithMoreComponentsThanInstalled_whenMatched_thenExposesOnlyTheSelectedAppAndProfile() {
        val installed = "component:service:sample.sdk.Work"
        val index = SdkRuleIndex(listOf(rule.copy(components = listOf(installed, "component:receiver:sample.sdk.Events"))))
        val facts = SdkFacts().apply { present.add(primary) }
        val manifest = SdkManifest(components = setOf(installed, "component:receiver:sample.sdk.Work"))
        val component = SdkCodeMatches(index, facts).resolve(app, manifest).single().components.single()
        assertThat(component.key.id.packageName).isEqualTo(app.packageName)
        assertThat(component.key.id.className).isEqualTo("sample.sdk.Work")
        assertThat(component.key.userId).isEqualTo(app.userId)
        assertThat(component.type).isEqualTo(ComponentType.SERVICE)
    }

    @Test
    fun givenVariantsWithSameIdentity_whenOneStartupIsPresent_thenKeepsOnlyThatVariantsPath() {
        val initializer = "sample.sdk.Initializer"
        val target = "initializer:$initializer"
        val provider = "component:provider:sample.sdk.Provider"
        fun auto(entry: String) = variant.copy(initialization = listOf(SdkInitSpec(SdkStartup.AUTOMATIC, entry)))
        val variants = mapOf("first" to auto(provider), "second" to auto(target))
        val index = SdkRuleIndex(listOf(rule.copy(variants = variants)))
        val facts = SdkFacts().apply { present.addAll(listOf(primary, "class:$initializer", "class:sample.sdk.Provider")) }
        val manifest = SdkManifest(automatic = setOf(target))

        val match = SdkCodeMatches(index, facts).resolve(app, manifest).single()

        assertThat(match.variants).containsExactly("first", "second")
        assertThat(match.initialization.getValue("first")).isEmpty()
        assertThat(match.initialization.getValue("second")).containsExactly(
            SdkInitialization(SdkStartup.AUTOMATIC, SdkEntryPoint.Initializer(initializer)),
        )
    }

    @Test
    fun givenManifestButNoImplementation_whenResolving_thenRequiresTheSpecificClassForEachPath() {
        val init = "initializer:sample.sdk.Init"
        val provider = "component:provider:sample.sdk.Provider"
        val entries = listOf(init, provider).map { SdkInitSpec(SdkStartup.AUTOMATIC, it) }
        val index = SdkRuleIndex(listOf(rule.copy(variants = mapOf("main" to variant.copy(initialization = entries)))))
        val manifest = SdkManifest(automatic = setOf(init, provider))
        val facts = SdkFacts().apply { present.add(primary) }
        fun observed() = SdkCodeMatches(index, facts).resolve(app, manifest).single().initialization.getValue("main")

        assertThat(observed()).isEmpty()
        facts.present.add("class:sample.sdk.Provider")
        assertThat(observed().single().entryPoint).isEqualTo(SdkEntryPoint.Provider("sample.sdk.Provider"))
        facts.present.add("class:sample.sdk.Init")
        assertThat(observed()).hasSize(2)
        facts.present.remove(primary)
        assertThat(SdkCodeMatches(index, facts).resolve(app, manifest)).isEmpty()
    }

    @Test
    fun givenAnotherModuleOwnsStartupClass_whenBuildingIndex_thenRejectsBothRules() {
        val other = rule.copy(
            id = "sample.other",
            variants = mapOf(
                "new" to SdkVariant(listOf("class:sample.sdk.Other"), listOf(SdkInitSpec(SdkStartup.AUTOMATIC, "initializer:sample.sdk.Client"))),
            ),
        )
        assertThrows(IllegalArgumentException::class.java) { SdkRuleIndex(listOf(rule, other)) }
    }

    @Test
    fun givenSharedComponent_whenBuildingIndex_thenRejectsUnconfirmedOrConflictingClaims() {
        val shared = "component:provider:sample.sdk.Common"
        val first = rule.copy(sharedComponents = listOf(shared))
        val second = first.copy(id = "other", variants = mapOf("main" to SdkVariant(listOf("class:sample.sdk.Other"))))
        val startup = variant.copy(initialization = listOf(SdkInitSpec(SdkStartup.AUTOMATIC, shared)))
        val invalid = listOf(
            listOf(first),
            listOf(first.copy(sharedComponents = listOf(shared, shared))),
            listOf(first, second.copy(sharedComponents = listOf(shared.replace("provider", "service")))),
            listOf(first, second.copy(components = listOf(shared))),
            listOf(first, second, rule.copy(id = "third", variants = mapOf("main" to SdkVariant(listOf("class:sample.sdk.Common"))))),
            listOf(first.copy(variants = mapOf("main" to startup)), second),
        )
        for (rules in invalid) {
            assertThrows(IllegalArgumentException::class.java) { SdkRuleIndex(rules) }
        }
    }

    @Test
    fun givenCapabilityConditions_whenMatching_thenAppliesAndWithinConditionAndOrPerKindAndRequiresIdentity() {
        val adA = "class:sample.sdk.Ads\$Banner"
        val adB = "class:sample.sdk.AdsLoader"
        val adAlt = "class:sample.sdk.Interstitial"
        val track = "class:sample.sdk.Tracker"
        val configured = rule.copy(
            capabilities = listOf(
                capability(SdkCapabilityKind.ADS, adA, adB),
                capability(SdkCapabilityKind.ADS, adAlt),
                capability(SdkCapabilityKind.TRACKING, track),
            ),
        )
        val index = SdkRuleIndex(listOf(configured))

        val capabilityOnly = SdkFacts().apply { present.addAll(listOf(adA, adB, adAlt, track)) }
        assertThat(index.candidates(capabilityOnly.present)).isEmpty()
        assertThat(SdkCodeMatches(index, capabilityOnly).resolve(app, SdkManifest())).isEmpty()

        val facts = SdkFacts().apply { present.add(primary) }
        fun resolved() = SdkCodeMatches(index, facts).resolve(app, SdkManifest()).single()
        assertThat(resolved().capabilities).isEmpty()
        assertThat(resolved().components).isEmpty()
        assertThat(resolved().initialization.getValue("main")).isEmpty()
        assertThat(resolved().metadataReadable).isTrue()

        facts.present.add(adA)
        assertThat(resolved().capabilities).isEmpty()
        facts.present.add(adB)
        assertThat(resolved().capabilities).containsExactly(SdkCapabilityKind.ADS)
        facts.present.remove(adB)
        facts.present.add(adAlt)
        assertThat(resolved().capabilities).containsExactly(SdkCapabilityKind.ADS)
        facts.present.add(track)

        val both = resolved()
        assertThat(both.capabilities).containsExactly(SdkCapabilityKind.ADS, SdkCapabilityKind.TRACKING)
        assertThat(both.variants).containsExactly("main")
        assertThat(both.components).isEmpty()
        assertThat(both.sharedComponents).isEmpty()
        assertThat(both.callers).isEmpty()
    }

    @Test
    fun givenMalformedOrDuplicateCapabilities_whenIndexCreated_thenRejectsTheCatalog() {
        val adA = "class:sample.sdk.AdA"
        val adB = "class:sample.sdk.AdB"
        val reservedMarkers = listOf(
            "class:android.app.Activity",
            "class:androidx.startup.Init",
            "class:java.lang.String",
            "class:javax.crypto.Cipher",
            "class:kotlin.Unit",
            "class:kotlinx.coroutines.Job",
        )
        val badMarkers = listOf(
            "method:Lsample/sdk/AdA;->show()V",
            "instance:Lsample/sdk/AdA;->show()V",
            "component:service:sample.sdk.AdA",
            "initializer:sample.sdk.AdA",
            "prefix:sample.sdk",
            "class:AdA",
            "class:sample..AdA",
            "class:sample/sdk/AdA",
        ) + reservedMarkers
        val invalidCapabilities = badMarkers.map { listOf(capability(SdkCapabilityKind.ADS, it)) } + listOf(
            listOf(capability(SdkCapabilityKind.ADS)),
            listOf(capability(SdkCapabilityKind.ADS, adA, adA)),
            listOf(capability(SdkCapabilityKind.ADS, adA), capability(SdkCapabilityKind.ADS, adA)),
            listOf(capability(SdkCapabilityKind.ADS, adA, adB), capability(SdkCapabilityKind.ADS, adB, adA)),
        )
        for (capabilities in invalidCapabilities) {
            assertThrows(IllegalArgumentException::class.java) {
                SdkRuleIndex(listOf(rule.copy(capabilities = capabilities)))
            }
        }
        val reservedSignals = reservedMarkers + listOf(
            "method:Ljavax/crypto/Cipher;->getInstance()V",
            "method:Lkotlinx/coroutines/Job;->cancel()V",
        )
        for (signal in reservedSignals) {
            assertThrows(IllegalArgumentException::class.java) {
                SdkRuleIndex(listOf(sdkRule(rule.id, listOf(signal))))
            }
        }

        val dual = SdkRuleIndex(
            listOf(
                rule.copy(
                    capabilities = listOf(
                        capability(SdkCapabilityKind.ADS, adA),
                        capability(SdkCapabilityKind.TRACKING, adA),
                    ),
                ),
            ),
        )
        val facts = SdkFacts().apply { present.addAll(listOf(primary, adA)) }
        assertThat(SdkCodeMatches(dual, facts).resolve(app, SdkManifest()).single().capabilities)
            .containsExactly(SdkCapabilityKind.ADS, SdkCapabilityKind.TRACKING)

        val invalidJson = listOf(
            """[{"kind":"analytics","allOf":["$adA"]}]""",
            """[{"kind":"ADS","allOf":["$adA"]}]""",
            "null",
            """[{"kind":"ads","allOf":["$adA"],"extra":true}]""",
        )
        for (capabilities in invalidJson) {
            assertThrows(IllegalArgumentException::class.java) {
                SdkRuleIndex.decode(rawCatalog(capabilities).byteInputStream(), format = 3)
            }
        }
    }

    @Test
    fun givenCapabilitiesInOlderFormats_whenDecoding_thenRejectsInjection() {
        val without = rawCatalog()
        val empty = rawCatalog("[]")
        val populated = rawCatalog("""[{"kind":"ads","allOf":["class:sample.sdk.Ad"]}]""")

        for (legacy in listOf(1, 2)) {
            assertThat(SdkRuleIndex.decode(without.byteInputStream(), legacy).rules).hasSize(1)
            for (injected in listOf(empty, populated)) {
                assertThrows(IllegalArgumentException::class.java) {
                    SdkRuleIndex.decode(injected.byteInputStream(), legacy)
                }
            }
        }
        assertThat(SdkRuleIndex.decode(without.byteInputStream(), 3).rules.single().capabilities).isEmpty()
        assertThat(SdkRuleIndex.decode(empty.byteInputStream(), 3).rules.single().capabilities).isEmpty()
        assertThat(SdkRuleIndex.decode(populated.byteInputStream(), 3).rules.single().capabilities).hasSize(1)
        for (unsupported in listOf(0, 4)) {
            assertThrows(IllegalArgumentException::class.java) {
                SdkRuleIndex.decode(without.byteInputStream(), unsupported)
            }
        }
    }

    @Test
    fun givenCapabilityMarkerOwnedByAnotherSdk_whenIndexCreated_thenRejectsBothRuleOrders() {
        val marker = "class:sample.shared.Marker"
        val otherCore = "class:sample.other.Core"
        val sharedProvider = "component:provider:sample.shared.Marker"
        val owner = rule.copy(capabilities = listOf(capability(SdkCapabilityKind.ADS, marker)))
        fun other(
            allOf: List<String> = listOf(otherCore),
            initialization: List<SdkInitSpec> = emptyList(),
            components: List<String> = emptyList(),
            sharedComponents: List<String> = emptyList(),
            capabilities: List<SdkCapabilityCondition> = emptyList(),
        ) = sdkRule("sample.other", allOf, initialization, components, sharedComponents, capabilities)

        val conflicts = listOf(
            listOf(owner, other(capabilities = listOf(capability(SdkCapabilityKind.TRACKING, marker)))),
            listOf(owner, other(allOf = listOf(marker))),
            listOf(owner, other(allOf = listOf("method:Lsample/shared/Marker;->run()V"))),
            listOf(
                owner.copy(variants = mapOf("main" to SdkVariant(listOf(primary, marker)))),
                other(allOf = listOf(otherCore, marker)),
            ),
            listOf(
                owner.copy(variants = mapOf("main" to SdkVariant(listOf(primary, "method:Lsample/shared/Marker;->a()V")))),
                other(allOf = listOf(otherCore, "method:Lsample/shared/Marker;->b()V")),
            ),
            listOf(owner, other(initialization = listOf(SdkInitSpec(SdkStartup.AUTOMATIC, "initializer:sample.shared.Marker")))),
            listOf(owner, other(initialization = listOf(SdkInitSpec(SdkStartup.AUTOMATIC, sharedProvider)))),
            listOf(owner, other(initialization = listOf(SdkInitSpec(SdkStartup.EXPLICIT, "method:Lsample/shared/Marker;->init()V")))),
            listOf(owner, other(initialization = listOf(SdkInitSpec(SdkStartup.DEFERRED, "instance:Lsample/shared/Marker;->init()V")))),
            listOf(owner, other(components = listOf("component:service:sample.shared.Marker"))),
            listOf(owner.copy(sharedComponents = listOf(sharedProvider)), other(sharedComponents = listOf(sharedProvider))),
            listOf(
                owner,
                other(sharedComponents = listOf(sharedProvider)),
                sdkRule("sample.third", listOf("class:sample.third.Core"), sharedComponents = listOf(sharedProvider)),
            ),
        )

        for (rules in conflicts) {
            assertThrows(IllegalArgumentException::class.java) { SdkRuleIndex(rules) }
            assertThrows(IllegalArgumentException::class.java) { SdkRuleIndex(rules.reversed()) }
        }
    }

    @Test
    fun givenSameSdkOwnsClassAcrossSections_whenIndexCreated_thenAllowsSelfReuseAndIndexesCapabilityClasses() {
        val methodOwner = "class:sample.sdk.Api"
        val componentClass = "class:sample.sdk.AdService"
        val standalone = "class:sample.sdk.AdBanner"
        val selfRule = sdkRule(
            id = rule.id,
            allOf = listOf("method:Lsample/sdk/Api;->start()V"),
            initialization = listOf(SdkInitSpec(SdkStartup.AUTOMATIC, "initializer:sample.sdk.Init")),
            components = listOf("component:service:sample.sdk.AdService"),
            capabilities = listOf(
                capability(SdkCapabilityKind.ADS, methodOwner, componentClass, standalone),
                capability(SdkCapabilityKind.TRACKING, "class:sample.sdk.Init"),
            ),
        )
        val index = SdkRuleIndex(listOf(selfRule))

        for (descriptor in listOf("Lsample/sdk/Api;", "Lsample/sdk/AdService;", "Lsample/sdk/AdBanner;", "Lsample/sdk/Init;")) {
            assertThat(descriptor in index).isTrue()
        }
        assertThat(index.candidates(setOf(standalone, componentClass, methodOwner))).isEmpty()
    }

    private fun capability(kind: SdkCapabilityKind, vararg markers: String) = SdkCapabilityCondition(kind, markers.toList())

    private fun sdkRule(
        id: String,
        allOf: List<String>,
        initialization: List<SdkInitSpec> = emptyList(),
        components: List<String> = emptyList(),
        sharedComponents: List<String> = emptyList(),
        capabilities: List<SdkCapabilityCondition> = emptyList(),
    ) = rule.copy(
        id = id,
        variants = mapOf("main" to SdkVariant(allOf, initialization)),
        components = components,
        sharedComponents = sharedComponents,
        capabilities = capabilities,
    )

    private fun rawCatalog(capabilities: String? = null): String {
        val tail = capabilities?.let { ""","capabilities":$it""" }.orEmpty()
        return """{"rules":[{"id":"sample.metrics","name":"Metrics","category":"analytics","variants":{"main":{"allOf":["$primary"]}}$tail}]}"""
    }
}
