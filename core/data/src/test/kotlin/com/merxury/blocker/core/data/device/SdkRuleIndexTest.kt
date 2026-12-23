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
import com.merxury.blocker.core.model.sdk.SdkEvidence
import com.merxury.blocker.core.model.sdk.SdkInitSpec
import com.merxury.blocker.core.model.sdk.SdkInitialization
import com.merxury.blocker.core.model.sdk.SdkMatchClause
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkStartup
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

class SdkRuleIndexTest {
    private val app = installedApp("sample.app").key
    private val primary = "class:sample.sdk.Client"
    private val clause = SdkMatchClause(listOf(primary))
    private val rule = SdkRule(id = "sample.metrics", name = "Metrics", match = listOf(clause))

    @Test
    fun givenLargeCatalog_whenIndexCreated_thenMatchesTheLastRule() {
        val rules = List(5_000) { index ->
            val identity = SdkMatchClause(listOf("class:sample.sdk.Client$index"))
            rule.copy(id = "sample.sdk$index", match = listOf(identity))
        }
        val index = SdkRuleIndex(rules)
        val facts = SdkFacts().apply { present.add("class:sample.sdk.Client4999") }

        val match = SdkCodeMatches(index, facts).resolve(app, SdkManifest()).single()

        assertThat(match.sdkId).isEqualTo(rules.last().id)
        assertThat(match.evidence).isEqualTo(SdkEvidence.CODE)
    }

    @Test
    fun givenLargeRule_whenMatching_thenPreservesAllClausesAndComponents() {
        val classes = List(65) { "class:sample.sdk.C$it" } + ("class:sample.sdk." + "A".repeat(513))
        val targets = List(65) { SdkInitSpec(SdkStartup.EXPLICIT, "method:Lsample/sdk/Api;->init$it()V") }
        val clauses = (0..32).map { idx -> SdkMatchClause(classes + "class:sample.sdk.Extra$idx", targets) }
        val large = rule.copy(
            id = "sample." + "a".repeat(100),
            name = "A".repeat(257),
            match = clauses,
            components = List(1025) { "component:service:sample.sdk.Service$it" },
        )
        val index = SdkRuleIndex(listOf(large))
        val facts = SdkFacts().apply {
            present.addAll(classes)
            present.add("class:sample.sdk.Extra0")
        }
        val match = SdkCodeMatches(index, facts).resolve(app, SdkManifest()).single()
        assertThat(match.rule).isEqualTo(large)
    }

    @Test
    fun givenSharedFacts_whenMatching_thenChecksEveryConditionAndKeepsCatalogOrder() {
        val one = rule.copy(match = listOf(SdkMatchClause(listOf(primary, "class:sample.sdk.One"))))
        val two = rule.copy(id = "sample.other", match = listOf(SdkMatchClause(listOf(primary, "class:sample.sdk.Two"))))
        val index = SdkRuleIndex(listOf(one, two))
        val facts = SdkFacts().apply { present.addAll(listOf("class:sample.sdk.Two", "class:sample.sdk.One")) }
        assertThat(SdkCodeMatches(index, facts).resolve(app, SdkManifest())).isEmpty()
        facts.present.add(primary)
        assertThat(SdkCodeMatches(index, facts).resolve(app, SdkManifest()).map { it.rule })
            .containsExactly(one, two).inOrder()
    }

    @Test
    fun givenDuplicateIdsOrInvalidRuleLinks_whenIndexCreated_thenRejectsTheCatalog() {
        val other = rule.copy(match = listOf(SdkMatchClause(listOf("class:sample.sdk.Other"))))
        assertThrows(IllegalArgumentException::class.java) { SdkRuleIndex(listOf(rule, other)) }
        // Linked product must omit name and match rule-<ruleId>.
        assertThrows(IllegalArgumentException::class.java) {
            SdkRuleIndex(listOf(SdkRule(id = "rule-10", ruleId = 10, name = "Both", match = listOf(clause))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SdkRuleIndex(listOf(SdkRule(id = "wrong.id", ruleId = 10, match = listOf(clause))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SdkRuleIndex(listOf(SdkRule(id = "rule-10", name = "Reserved", match = listOf(clause))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SdkRuleIndex(listOf(SdkRule(id = "rule-10", ruleId = 10, match = listOf(clause))), allowedRuleIds = setOf(1L))
        }
    }

    @Test
    fun givenBundledCatalog_whenDecodedAsInstalled_thenItEqualsTheValidatedIndex() {
        val catalog = File("src/main/assets/catalog/sdks.json")

        val validated = catalog.inputStream().use { SdkRuleIndex.decode(it) }
        val installed = catalog.inputStream().use(SdkRuleIndex.Companion::decodeInstalled)

        assertThat(installed.rules).isEqualTo(validated.rules)
        assertThat(installed.summaries).isEqualTo(validated.summaries)
        assertThat(installed.methodOwners).isEqualTo(validated.methodOwners)
        assertThat(installed.providerOwners).isEqualTo(validated.providerOwners)
        assertThat(installed.exclusiveAutomaticProviders).isEqualTo(validated.exclusiveAutomaticProviders)
        assertThat(installed.exclusiveComponentIds).isEqualTo(validated.exclusiveComponentIds)
        assertThat(installed.knownComponentClasses).isEqualTo(validated.knownComponentClasses)
    }

    @Test
    fun givenMalformedSignal_whenDecodingForInstall_thenItIsRejected() {
        val payload = """{"sdks":[{"id":"sample.metrics","name":"Metrics","match":[{"allOf":["class:not a class"]}]}]}"""

        assertThrows(IllegalArgumentException::class.java) { SdkRuleIndex.decode(payload.byteInputStream()) }
    }

    @Test
    fun givenRemovedStartupMetadata_whenMatching_thenRetainsCodeIdentityWithoutInitialization() {
        val raw = """
            {"sdks":[{"id":"sample.metrics","name":"Metrics","match":[
              {"allOf":["$primary"],"initialization":[
                {"route":"automatic","entryPoint":"initializer:sample.sdk.Init"}
              ]}
            ]}]}
        """.trimIndent()
        val index = SdkRuleIndex.decode(raw.byteInputStream())
        val evidence = SdkFacts().apply { present.addAll(listOf(primary, "class:sample.sdk.Init")) }

        val match = SdkCodeMatches(index, evidence).resolve(app, SdkManifest()).single()

        assertThat(match.sdkId).isEqualTo(rule.id)
        assertThat(match.initialization).isEmpty()
    }

    @Test
    fun givenClassOnlyLibrary_whenDetected_thenReportsNoEntryPoints() {
        val index = SdkRuleIndex(listOf(rule))
        val facts = SdkFacts().apply { present.add(primary) }
        val item = SdkCodeMatches(index, facts).resolve(app, SdkManifest()).single()
        assertThat(item.sdkId).isEqualTo(rule.id)
        assertThat(item.initialization).isEmpty()
    }

    @Test
    fun givenSharedOrMalformedTargets_whenIndexCreated_thenRejectsTheWholeCatalog() {
        val provider = "component:provider:androidx.startup.InitializationProvider"
        val target = SdkInitSpec(SdkStartup.AUTOMATIC, "initializer:sample.sdk.Init")
        val decoys = listOf(
            clause.copy(allOf = listOf(provider)),
            clause.copy(allOf = listOf(primary, "component:provider:sample.sdk.Init")),
            clause.copy(allOf = listOf("instance:Lsample/sdk/Api;->start()V")),
            clause.copy(allOf = listOf(primary, "initializer:sample.sdk.Init")),
            clause.copy(initialization = listOf(target.copy(entryPoint = provider))),
            clause.copy(initialization = listOf(target.copy(entryPoint = "method:Lsample/sdk/Init;->start()V"))),
            clause.copy(initialization = listOf(target.copy(route = SdkStartup.EXPLICIT))),
            clause.copy(initialization = listOf(target, target)),
            clause.copy(initialization = listOf(target.copy(entryPoint = "class:sample.sdk.Init"))),
            clause.copy(allOf = listOf("prefix:sample.sdk")),
            clause.copy(allOf = listOf("method:LClient;->start()V")),
            clause.copy(allOf = listOf("method:Lsample/sdk/Client;->start(V)V")),
            clause.copy(allOf = listOf(primary, primary)),
        )
        for (candidate in decoys) {
            assertThrows(IllegalArgumentException::class.java) {
                SdkRuleIndex(listOf(rule.copy(match = listOf(candidate))))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SdkRuleIndex(listOf(rule, rule.copy(id = "sample.other")))
        }
    }

    @Test
    fun givenComponentClaimedByAnotherProduct_whenIndexCreated_thenRejectsTheCatalog() {
        val other = rule.copy(
            id = "sample.other",
            components = listOf("component:service:sample.sdk.Client"),
            match = listOf(SdkMatchClause(listOf("class:sample.sdk.Other"))),
        )
        assertThrows(IllegalArgumentException::class.java) { SdkRuleIndex(listOf(rule, other)) }
    }

    @Test
    fun givenWeakerAndStrongerClauses_whenMatching_thenScopesInitializationToMatchedClauses() {
        val extra = "class:sample.sdk.Extra"
        val weakInit = "initializer:sample.sdk.WeakInit"
        val strongInit = "initializer:sample.sdk.StrongInit"
        val clauses = listOf(
            SdkMatchClause(listOf(primary), listOf(SdkInitSpec(SdkStartup.AUTOMATIC, weakInit))),
            SdkMatchClause(listOf(primary, extra), listOf(SdkInitSpec(SdkStartup.AUTOMATIC, strongInit))),
        )
        val index = SdkRuleIndex(listOf(rule.copy(match = clauses)))
        val manifest = SdkManifest(automatic = setOf(weakInit, strongInit))
        val facts = SdkFacts().apply {
            present.addAll(listOf(primary, "class:sample.sdk.WeakInit", "class:sample.sdk.StrongInit"))
        }

        // Only weak clause matches -> strong clause's init must NOT be included.
        val weakMatch = SdkCodeMatches(index, facts).resolve(app, manifest).single()
        assertThat(weakMatch.initialization).containsExactly(
            SdkInitialization(SdkStartup.AUTOMATIC, SdkEntryPoint.Initializer("sample.sdk.WeakInit")),
        )

        // Both clauses match -> both init paths are observed.
        facts.present.add(extra)
        val fullMatch = SdkCodeMatches(index, facts).resolve(app, manifest).single()
        assertThat(fullMatch.initialization).containsExactly(
            SdkInitialization(SdkStartup.AUTOMATIC, SdkEntryPoint.Initializer("sample.sdk.StrongInit")),
            SdkInitialization(SdkStartup.AUTOMATIC, SdkEntryPoint.Initializer("sample.sdk.WeakInit")),
        )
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
    fun givenManifestButNoImplementation_whenResolving_thenRequiresTheSpecificClassForEachPath() {
        val init = "initializer:sample.sdk.Init"
        val provider = "component:provider:sample.sdk.Provider"
        val entries = listOf(init, provider).map { SdkInitSpec(SdkStartup.AUTOMATIC, it) }
        val index = SdkRuleIndex(listOf(rule.copy(match = listOf(clause.copy(initialization = entries)))))
        val manifest = SdkManifest(automatic = setOf(init, provider))
        val facts = SdkFacts().apply { present.add(primary) }
        fun observed() = SdkCodeMatches(index, facts).resolve(app, manifest).single().initialization

        assertThat(observed()).isEmpty()
        facts.present.add("class:sample.sdk.Provider")
        assertThat(observed().single().entryPoint).isEqualTo(SdkEntryPoint.Provider("sample.sdk.Provider"))
        facts.present.add("class:sample.sdk.Init")
        assertThat(observed()).hasSize(2)
        facts.present.remove(primary)
        assertThat(SdkCodeMatches(index, facts).resolve(app, manifest)).isEmpty()
    }

    @Test
    fun givenAnotherProductOwnsStartupClass_whenBuildingIndex_thenRejectsBothRules() {
        val other = rule.copy(
            id = "sample.other",
            match = listOf(
                SdkMatchClause(
                    listOf("class:sample.sdk.Other"),
                    listOf(SdkInitSpec(SdkStartup.AUTOMATIC, "initializer:sample.sdk.Client")),
                ),
            ),
        )
        assertThrows(IllegalArgumentException::class.java) { SdkRuleIndex(listOf(rule, other)) }
    }

    @Test
    fun givenSharedComponent_whenBuildingIndex_thenRejectsUnconfirmedOrConflictingClaims() {
        val shared = "component:provider:sample.sdk.Common"
        val first = rule.copy(sharedComponents = listOf(shared))
        val second = first.copy(id = "other", match = listOf(SdkMatchClause(listOf("class:sample.sdk.Other"))))
        val startup = clause.copy(initialization = listOf(SdkInitSpec(SdkStartup.AUTOMATIC, shared)))
        val invalid = listOf(
            listOf(first),
            listOf(first.copy(sharedComponents = listOf(shared, shared))),
            listOf(first, second.copy(sharedComponents = listOf(shared.replace("provider", "service")))),
            listOf(first, second.copy(components = listOf(shared))),
            listOf(first, second, rule.copy(id = "third", match = listOf(SdkMatchClause(listOf("class:sample.sdk.Common"))))),
            listOf(first.copy(match = listOf(startup)), second),
        )
        for (rules in invalid) {
            assertThrows(IllegalArgumentException::class.java) { SdkRuleIndex(rules) }
        }
    }

    @Test
    fun givenUnknownKeysNullsOrUnsortedIdsInPayload_whenDecoding_thenRejectsPayload() {
        val unknownClauseKey = """
            {"sdks":[{"id":"sample.one","name":"One","match":[{"allOf":["class:sample.sdk.One"],"extra":true}]}]}
        """.trimIndent()
        val unknownRuleKey = """
            {"sdks":[{"id":"sample.one","name":"One","unknownField":"ads","match":[{"allOf":["class:sample.sdk.One"]}]}]}
        """.trimIndent()
        val explicitNull = """
            {"sdks":[{"id":"rule-1","ruleId":1,"name":null,"match":[{"allOf":["class:sample.sdk.One"]}]}]}
        """.trimIndent()
        val unsortedIds = """
            {"sdks":[{"id":"b.sdk","name":"B","match":[{"allOf":["class:sample.sdk.B"]}]},{"id":"a.sdk","name":"A","match":[{"allOf":["class:sample.sdk.A"]}]}]}
        """.trimIndent()
        val stringRuleId = """
            {"sdks":[{"id":"rule-1","ruleId":"1","match":[{"allOf":["class:sample.sdk.One"]}]}]}
        """.trimIndent()
        val unknownTopLevelKey = """{"sdks":[],"extra":true}"""

        assertThrows(SerializationException::class.java) { SdkRuleIndex.decode(unknownClauseKey.byteInputStream()) }
        assertThrows(SerializationException::class.java) { SdkRuleIndex.decode(unknownRuleKey.byteInputStream()) }
        assertThrows(SerializationException::class.java) { SdkRuleIndex.decode(explicitNull.byteInputStream()) }
        assertThrows(SerializationException::class.java) { SdkRuleIndex.decode(stringRuleId.byteInputStream()) }
        assertThrows(IllegalArgumentException::class.java) { SdkRuleIndex.decode(unsortedIds.byteInputStream()) }
        assertThrows(SerializationException::class.java) { SdkRuleIndex.decode(unknownTopLevelKey.byteInputStream()) }
    }

    @Test
    fun givenDisplayMetadataFieldsInPayload_whenDecoding_thenPreservesMetadataAndRejectsUnknownI18nKeys() {
        val validPayload = """
            {
              "sdks": [
                {
                  "id": "com.example.ads",
                  "name": "Example Ads",
                  "category": "advertising",
                  "capabilities": ["ad-serving", "ad-mediation"],
                  "icon": "example-ads.svg",
                  "website": "https://ads.example.com",
                  "i18n": {
                    "en": {
                      "name": "Example Ads SDK",
                      "company": "Example Corp",
                      "description": "Mobile advertising SDK."
                    },
                    "zh-CN": {
                      "name": "示例广告 SDK",
                      "company": "示例公司",
                      "description": "移动广告投放 SDK。"
                    }
                  },
                  "match": [{"allOf": ["class:com.example.ads.AdsSdk"]}]
                }
              ]
            }
        """.trimIndent()

        val decoded = SdkRuleIndex.decode(validPayload.byteInputStream())
        val rule = decoded.rules.single()
        assertThat(rule.category).isEqualTo("advertising")
        assertThat(rule.capabilities).containsExactly("ad-serving", "ad-mediation").inOrder()
        assertThat(rule.icon).isEqualTo("example-ads.svg")
        assertThat(rule.website).isEqualTo("https://ads.example.com")
        assertThat(rule.i18n["en"]?.company).isEqualTo("Example Corp")
        assertThat(rule.i18n["zh-CN"]?.name).isEqualTo("示例广告 SDK")
        assertThat(rule.i18n["zh-CN"]?.description).isEqualTo("移动广告投放 SDK。")

        val unknownI18nKey = """
            {"sdks":[{"id":"sample.one","name":"One","i18n":{"en":{"extra":"bad"}},"match":[{"allOf":["class:sample.sdk.One"]}]}]}
        """.trimIndent()
        assertThrows(SerializationException::class.java) { SdkRuleIndex.decode(unknownI18nKey.byteInputStream()) }
    }
}
