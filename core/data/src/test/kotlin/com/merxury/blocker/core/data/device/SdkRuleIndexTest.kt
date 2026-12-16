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
import com.merxury.blocker.core.model.sdk.SdkEntryPoint
import com.merxury.blocker.core.model.sdk.SdkInitSpec
import com.merxury.blocker.core.model.sdk.SdkInitialization
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkStartup
import com.merxury.blocker.core.model.sdk.SdkVariant
import kotlinx.serialization.SerializationException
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
    fun givenPayloadWithCapabilities_whenDecodingAndMatching_thenIgnoresCapabilitiesAndPreservesComponents() {
        val installed = "component:service:sample.sdk.Work"
        val payload = """
            {"rules":[{"id":"${rule.id}","name":"Metrics","category":"analytics",
              "variants":{"main":{"allOf":["$primary"]}},
              "components":["$installed","component:service:sample.sdk.Unused"],
              "capabilities":[{"kind":"ads","allOf":["class:sample.sdk.AdBanner"]}]
            }]}
        """.trimIndent()
        val index = SdkRuleIndex.decode(payload.byteInputStream())
        val manifest = SdkManifest(components = setOf(installed))

        assertThat("Lsample/sdk/AdBanner;" in index).isFalse()
        val capabilityOnly = SdkFacts().apply { present.add("class:sample.sdk.AdBanner") }
        assertThat(SdkCodeMatches(index, capabilityOnly).resolve(app, manifest)).isEmpty()

        val facts = SdkFacts().apply { present.add(primary) }
        val match = SdkCodeMatches(index, facts).resolve(app, manifest).single()
        val component = match.components.single()
        assertThat(match.sdkId).isEqualTo(rule.id)
        assertThat(component.key.id.packageName).isEqualTo(app.packageName)
        assertThat(component.key.id.className).isEqualTo("sample.sdk.Work")
        assertThat(component.key.userId).isEqualTo(app.userId)
        assertThat(component.type).isEqualTo(ComponentType.SERVICE)
    }

    @Test
    fun givenUnknownKeysOutsideRule_whenDecoding_thenRejectsPayload() {
        val unknownVariantKey = """
            {"rules":[{"id":"sample.one","name":"One","category":"ads","variants":{"main":{"allOf":["class:sample.sdk.One"],"extra":true}}}]}
        """.trimIndent()
        val unknownTopLevelKey = """{"rules":[],"extra":true}"""

        assertThrows(SerializationException::class.java) { SdkRuleIndex.decode(unknownVariantKey.byteInputStream()) }
        assertThrows(SerializationException::class.java) { SdkRuleIndex.decode(unknownTopLevelKey.byteInputStream()) }
    }
}
