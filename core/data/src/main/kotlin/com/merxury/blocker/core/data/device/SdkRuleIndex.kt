// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.data.device

import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkStartup
import com.merxury.blocker.core.model.sdk.SdkVariant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val idPattern = Regex("[a-z][a-z0-9]*(?:[.-][a-z0-9]+)*")
private const val NAME = "[A-Za-z_$][A-Za-z0-9_$]*"
private const val TYPE = "\\[{0,255}(?:[BCDFIJSZ]|L$NAME(?:/$NAME)*;)"
private val signalPattern = Regex(
    "(?:class:|initializer:|component:(?:activity|service|receiver|provider):)$NAME(?:\\.$NAME)+" +
        "|method:L$NAME(?:/$NAME)+;->$NAME\\((?:$TYPE)*+\\)(?:V|$TYPE)",
)

@Serializable
private data class Payload(val rules: List<SdkRule>)

/** Immutable index of one verified SDK distribution. No artifact registry ships with the app. */
internal class SdkRuleIndex(val rules: List<SdkRule>) {
    val facts: Set<String>
    val methods: Set<String>
    val needsManifest: Boolean

    init {
        require(rules.size <= 4096 && rules.distinctBy { it.id }.size == rules.size)
        val owners = mutableMapOf<String, MutableSet<String>>()
        val classes = mutableMapOf<String, MutableSet<String>>()
        val components = mutableSetOf<String>()
        for (rule in rules) {
            require(rule.id.validId() && rule.category.validId() && rule.name.isNotBlank() && rule.name.length <= 256)
            require(rule.variants.size in 1..32 && (rule.v2RuleId ?: 1) > 0)
            require(rule.components.size <= 1024)
            for (component in rule.components) {
                require(component.startsWith("component:") && component.length <= 512 && signalPattern.matches(component))
                require(component.ownerClass().isSdkClass())
                require(components.add(component.substringAfterLast(':')))
                owners.getOrPut(component, ::mutableSetOf).add(rule.id)
                classes.getOrPut(component.ownerClass(), ::mutableSetOf).add(rule.id)
            }
            for ((key, variant) in rule.variants) {
                require(key.validId())
                validateVariant(variant)
                for (fact in variant.allOf) {
                    owners.getOrPut(fact, ::mutableSetOf).add(rule.id)
                    classes.getOrPut(fact.ownerClass(), ::mutableSetOf).add(rule.id)
                }
            }
        }
        for (rule in rules) {
            for (variant in rule.variants.values) {
                require(variant.allOf.any { (it.startsWith("class:") || it.startsWith("method:")) && owners[it]?.size == 1 })
                require(variant.entryPoints.all { owners[it]?.size == 1 && classes[it.ownerClass()]?.size == 1 })
            }
        }
        require(components.all { classes.getValue(it).size == 1 })
        facts = owners.keys.toSet()
        methods = facts.filter { it.startsWith("method:") }.mapTo(mutableSetOf()) { it.substringAfter(':') }
        needsManifest = facts.any { it.startsWith("initializer:") || it.startsWith("component:") }
    }

    private fun validateVariant(variant: SdkVariant) {
        require(variant.allOf.size in 1..64 && variant.allOf.unique() && variant.startup.unique() && variant.entryPoints.unique())
        require(variant.allOf.all { it.length <= 512 && signalPattern.matches(it) && it.ownerClass().isSdkClass() })
        require(variant.entryPoints.isEmpty() == variant.startup.isEmpty())
        if (variant.entryPoints.isEmpty()) return
        require(variant.entryPoints.all { it in variant.allOf })
        val routes = variant.startup
        require((SdkStartup.AUTOMATIC in routes) == variant.entryPoints.any { it.startsWith("initializer:") || it.startsWith("component:provider:") })
        require(routes.any { it != SdkStartup.AUTOMATIC } == variant.entryPoints.any { it.startsWith("method:") })
        for (target in variant.entryPoints) {
            if (target.startsWith("method:")) continue
            require(target.startsWith("initializer:") || target.startsWith("component:provider:"))
            require("class:" + target.ownerClass() in variant.allOf)
        }
    }

    companion object {
        fun decode(raw: ByteArray): SdkRuleIndex {
            val payload = Json.decodeFromString<Payload>(raw.decodeToString(throwOnInvalidSequence = true))
            return SdkRuleIndex(payload.rules)
        }
    }
}

private fun String.ownerClass() = if (startsWith("method:")) {
    removePrefix("method:L").substringBefore(";->").replace('/', '.')
} else {
    substringAfterLast(':')
}

private fun String.isSdkClass() = !startsWith("android.") && !startsWith("androidx.") && !startsWith("java.") && !startsWith("kotlin.")

private fun String.validId() = length <= 96 && idPattern.matches(this)

private fun List<*>.unique() = toSet().size == size
