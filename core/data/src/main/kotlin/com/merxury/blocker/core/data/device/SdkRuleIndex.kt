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
    val classFacts: Map<String, String>
    val methods: Set<String>

    init {
        require(rules.size <= 4096 && rules.distinctBy { it.id }.size == rules.size)
        val owners = mutableMapOf<String, MutableSet<String>>()
        val classes = mutableMapOf<String, MutableSet<String>>()
        val components = mutableSetOf<String>()
        for (rule in rules) {
            require(rule.id.validId() && rule.category.validId() && rule.name.length in 1..256 && rule.name == rule.name.trim())
            require(rule.variants.size in 1..32 && (rule.v2RuleId ?: 1) > 0)
            require(rule.components.size <= 1024)
            for (component in rule.components) {
                require(component.startsWith("component:") && component.validSignal())
                require(components.add(component.substringAfterLast(':')))
                owners.getOrPut(component, ::mutableSetOf).add(rule.id)
                classes.getOrPut(component.ownerClass(), ::mutableSetOf).add(rule.id)
            }
            for ((key, variant) in rule.variants) {
                require(key.validId())
                for (fact in declarations(variant)) {
                    owners.getOrPut(fact, ::mutableSetOf).add(rule.id)
                    classes.getOrPut(fact.ownerClass(), ::mutableSetOf).add(rule.id)
                }
            }
        }
        for (rule in rules) {
            for (variant in rule.variants.values) {
                require(variant.allOf.any { owners.getValue(it).size == 1 })
                require(variant.initialization.all { classes.getValue(it.entryPoint.ownerClass()).size == 1 })
            }
        }
        require(components.all { classes.getValue(it).size == 1 })
        classFacts = owners.keys.filter { it.startsWith("class:") }
            .associateBy { "L" + it.substringAfter(':').replace('.', '/') + ";" }
        methods = owners.keys.filter { it.startsWith("method:") }.mapTo(mutableSetOf()) { it.substringAfter(':') }
    }

    /** Index both identity and potential startup evidence for the same DEX pass. */
    private fun declarations(variant: SdkVariant): Set<String> = buildSet {
        require(variant.allOf.size in 1..64 && variant.allOf.unique())
        for (fact in variant.allOf) {
            require(fact.startsWith("class:") || fact.startsWith("method:"))
            require(fact.validSignal())
            add(fact)
        }
        val entries = variant.initialization
        require(entries.size <= 64 && entries.map { it.entryPoint }.unique())
        for ((route, target) in entries) {
            require(target.validSignal())
            when (route) {
                SdkStartup.AUTOMATIC -> {
                    require(target.startsWith("initializer:") || target.startsWith("component:provider:"))
                    add("class:" + target.ownerClass())
                }

                SdkStartup.EXPLICIT, SdkStartup.DEFERRED -> require(target.startsWith("method:"))
            }
            add(target)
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

private fun String.validSignal() = length <= 512 && signalPattern.matches(this) && ownerClass().isSdkClass()

private fun String.isSdkClass() = !startsWith("android.") && !startsWith("androidx.") && !startsWith("java.") && !startsWith("kotlin.")

private fun String.validId() = length <= 96 && idPattern.matches(this)

private fun List<*>.unique() = toSet().size == size
