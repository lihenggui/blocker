// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.data.device

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.sdk.SdkEntryPoint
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
    fun givenClassOnlyLibrary_whenDetected_thenReportsNoEntryPoints() {
        val index = SdkRuleIndex(listOf(rule))
        val facts = SdkFacts().apply { present.add(primary) }
        val item = index.match(app, facts, "apk", "index").single()
        assertThat(item.sdkId).isEqualTo(rule.id)
        assertThat(item.initialization.getValue("main").entries).isEmpty()
    }

    @Test
    fun givenSharedOrMalformedTargets_whenIndexCreated_thenRejectsTheWholeCatalog() {
        val provider = "component:provider:androidx.startup.InitializationProvider"
        val decoys = listOf(
            variant.copy(allOf = listOf(provider)),
            variant.copy(allOf = listOf(primary, provider), entryPoints = listOf(provider), startup = listOf(SdkStartup.AUTOMATIC)),
            variant.copy(entryPoints = listOf("method:Lsample/sdk/Missing;->start()V"), startup = listOf(SdkStartup.EXPLICIT)),
            variant.copy(allOf = listOf("prefix:sample.sdk")),
            variant.copy(allOf = listOf("method:LClient;->start()V")),
            variant.copy(startup = listOf(SdkStartup.AUTOMATIC)),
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
        assertThat(index.match(app, facts).single().variants).containsExactly("first")
        facts.present.add(extra)
        assertThat(index.match(app, facts).single().variants).containsExactly("first", "second")
    }

    @Test
    fun givenSdkWithMoreComponentsThanInstalled_whenMatched_thenExposesOnlyTheSelectedAppAndProfile() {
        val installed = "component:service:sample.sdk.Work"
        val index = SdkRuleIndex(listOf(rule.copy(components = listOf(installed, "component:receiver:sample.sdk.Events"))))
        val facts = SdkFacts().apply { present.addAll(listOf(primary, installed, "component:receiver:sample.sdk.Work")) }
        val component = index.match(app, facts).single().components.single()
        assertThat(component.key.id.packageName).isEqualTo(app.packageName)
        assertThat(component.key.id.className).isEqualTo("sample.sdk.Work")
        assertThat(component.key.userId).isEqualTo(app.userId)
        assertThat(component.type).isEqualTo(ComponentType.SERVICE)
    }

    @Test
    fun givenSharedProvider_whenScanning_thenRequiresBothInitializerClassAndMetadata() {
        val initializer = "sample.sdk.Initializer"
        val target = "initializer:$initializer"
        val auto = SdkVariant(listOf("class:$initializer", target), listOf(target), listOf(SdkStartup.AUTOMATIC))
        val index = SdkRuleIndex(listOf(rule.copy(variants = mapOf("auto" to auto))))
        val facts = SdkFacts().apply { present.add(target) }
        assertThat(index.match(app, facts)).isEmpty()
        facts.present.add("class:$initializer")
        val match = index.match(app, facts, "apk", "index").single()
        assertThat(match.initialization.getValue("auto").entries).containsExactly(SdkEntryPoint.Initializer(initializer))
    }
}
