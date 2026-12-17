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
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

private val idPattern = Regex("[a-z][a-z0-9]*(?:[.-][a-z0-9]+)*+")
private const val NAME = "[A-Za-z_$][A-Za-z0-9_$]*"
private const val TYPE = "\\[{0,255}(?:[BCDFIJSZ]|L$NAME(?:/$NAME)*+;)"
private val signalPattern = Regex(
    "(?:class:|initializer:|component:(?:activity|service|receiver|provider):)$NAME(?:\\.$NAME)++" +
        "|(?:method|instance):L$NAME(?:/$NAME)++;->$NAME\\((?:$TYPE)*+\\)(?:V|$TYPE)",
)

/** Keeps the DEX lookup keys in memory and decodes only rules that could match the app. */
@OptIn(ExperimentalSerializationApi::class)
internal class SdkRuleIndex private constructor(
    records: List<ByteArray>,
    private val declarations: Map<String, Int>,
    val methodOwners: Set<String>,
    private val exclusiveComponents: Map<String, Int>,
) {
    val rules: List<SdkRule> = EncodedRules(records)

    val hasExclusiveComponents: Boolean get() = exclusiveComponents.isNotEmpty()

    // Account for the packed rules, UTF-16 descriptor text and the string/table
    // entries that stay reachable while the next snapshot is being built.
    val estimatedRetainedBytes: Long = records.sumOf { it.size.toLong() } +
        declarations.keys.estimatedKeyBytes() + methodOwners.estimatedKeyBytes() +
        exclusiveComponents.keys.estimatedKeyBytes()

    operator fun contains(descriptor: String): Boolean = descriptor in declarations

    fun candidates(present: Set<String>): List<SdkRule> = candidatesIndexed(present).map { it.value }

    fun candidatesIndexed(present: Set<String>): List<IndexedValue<SdkRule>> = present.mapNotNull { declarations[it.dexDescriptor()] }
        .filter { it != SHARED }
        .distinct()
        .sorted()
        .map { IndexedValue(it, rules[it]) }

    fun manifestCandidatesIndexed(declaredComponents: Set<String>): List<IndexedValue<SdkRule>> = declaredComponents
        .mapNotNull(exclusiveComponents::get)
        .distinct()
        .sorted()
        .map { IndexedValue(it, rules[it]) }

    companion object {
        fun decode(input: InputStream): SdkRuleIndex = Json.decodeFromStream(PayloadDecoder, input)

        operator fun invoke(rules: List<SdkRule>): SdkRuleIndex = Builder().apply {
            rules.forEach(::add)
        }.build()
    }

    private class Builder {
        private val ids = hashSetOf<String>()
        private val declarations = HashMap<String, Int>()
        private val exclusiveClasses = HashMap<String, Int>()
        private val exclusiveComponents = HashMap<String, Int>()
        private val sharedComponents = HashMap<String, String>()
        private val unconfirmed = hashSetOf<String>()
        private val identities = mutableListOf<List<String>>()
        private val records = mutableListOf<ByteArray>()
        private val buffer = ByteArrayOutputStream()

        fun add(rule: SdkRule) {
            require(idPattern.matches(rule.id) && ids.add(rule.id) && idPattern.matches(rule.category))
            require(rule.name.isNotEmpty() && rule.name == rule.name.trim())
            require(rule.variants.isNotEmpty() && (rule.v2RuleId ?: 1) > 0)
            for (component in rule.components) {
                require(component.startsWith("component:") && component.validSignal())
                require(exclusiveClasses.put(component.ownerDescriptor(), records.size) == null)
                exclusiveComponents[component] = records.size
            }
            require(rule.sharedComponents.distinct().size == rule.sharedComponents.size)
            for (component in rule.sharedComponents) {
                require(component.startsWith("component:") && component.validSignal())
                val owner = component.ownerDescriptor()
                val previous = sharedComponents.put(owner, component)
                require(previous == null || previous == component)
                if (previous == null) unconfirmed.add(owner) else unconfirmed.remove(owner)
            }
            for ((key, variant) in rule.variants) {
                require(idPattern.matches(key))
                addVariant(variant)
            }
            buffer.reset()
            Json.encodeToStream(rule, buffer)
            records.add(buffer.toByteArray())
        }

        private fun addVariant(variant: SdkVariant) {
            require(variant.allOf.isNotEmpty() && variant.allOf.toSet().size == variant.allOf.size)
            identities.add(
                variant.allOf.map { fact ->
                    require(fact.startsWith("class:") || fact.startsWith("method:"))
                    require(fact.validSignal())
                    fact.dexDescriptor().also(::claim)
                },
            )
            val targets = hashSetOf<String>()
            for ((route, target) in variant.initialization) {
                require(target.validSignal() && targets.add(target))
                val owner = target.ownerDescriptor()
                val previous = exclusiveClasses.put(owner, records.size)
                require(previous == null || previous == records.size)
                when (route) {
                    SdkStartup.AUTOMATIC -> {
                        require(target.startsWith("initializer:") || target.startsWith("component:provider:"))
                        claim(owner)
                    }

                    SdkStartup.EXPLICIT, SdkStartup.DEFERRED -> {
                        require(target.isMethodSignal())
                        claim(target.dexDescriptor())
                    }
                }
            }
        }

        // A descriptor belongs to one rule or is shared. Keep a single lookup for DEX
        // scanning and matching, including declarations reused across variants.
        private fun claim(descriptor: String) {
            val position = records.size
            val previous = declarations[descriptor]
            if (previous == null) {
                declarations[descriptor] = position
            } else if (previous != position) {
                declarations[descriptor] = SHARED
            }
        }

        fun build(): SdkRuleIndex {
            // Every matching variant has a unique declaration. The scanner rechecks
            // its complete allOf list after selecting the corresponding rules.
            require(identities.all { required -> required.any { declarations.getValue(it) != SHARED } })
            require(unconfirmed.isEmpty() && sharedComponents.keys.none(exclusiveClasses::containsKey))
            val methodOwners = hashSetOf<String>()
            for ((descriptor, position) in declarations) {
                val owner = descriptor.substringBefore("->")
                require(owner !in sharedComponents)
                if (owner != descriptor) methodOwners.add(owner)
                exclusiveClasses[owner]?.let { require(it == position) }
            }
            return SdkRuleIndex(records, declarations, methodOwners, exclusiveComponents)
        }
    }

    private object RulesDecoder : DeserializationStrategy<SdkRuleIndex> {
        override val descriptor = ListSerializer(SdkRule.serializer()).descriptor

        override fun deserialize(decoder: Decoder) = decoder.decodeStructure(descriptor) {
            val builder = Builder()
            while (true) {
                val position = decodeElementIndex(descriptor)
                if (position == CompositeDecoder.DECODE_DONE) break
                builder.add(decodeSerializableElement(descriptor, position, SdkRule.serializer()))
            }
            builder.build()
        }
    }

    private object PayloadDecoder : DeserializationStrategy<SdkRuleIndex> {
        override val descriptor = buildClassSerialDescriptor("SdkCatalog") {
            element("rules", RulesDecoder.descriptor)
        }

        override fun deserialize(decoder: Decoder) = decoder.decodeStructure(descriptor) {
            require(decodeElementIndex(descriptor) == 0)
            val index = decodeSerializableElement(descriptor, 0, RulesDecoder)
            require(decodeElementIndex(descriptor) == CompositeDecoder.DECODE_DONE)
            index
        }
    }
}

private const val SHARED = -1
private const val KEY_OVERHEAD_BYTES = 64L

private fun Set<String>.estimatedKeyBytes(): Long = sumOf { KEY_OVERHEAD_BYTES + it.length.toLong() * Char.SIZE_BYTES }

@OptIn(ExperimentalSerializationApi::class)
private class EncodedRules(private val records: List<ByteArray>) : AbstractList<SdkRule>() {
    override val size get() = records.size

    override fun get(index: Int): SdkRule = Json.decodeFromStream(records[index].inputStream())
}

internal fun String.isMethodSignal() = startsWith("method:") || startsWith("instance:")

private fun String.dexDescriptor() = if (isMethodSignal()) substringAfter(':') else ownerDescriptor()

private fun String.ownerDescriptor() = if (isMethodSignal()) {
    substringAfter(':').substringBefore("->")
} else {
    "L" + substringAfterLast(':').replace('.', '/') + ";"
}

private fun String.validSignal(): Boolean {
    if (!signalPattern.matches(this)) return false
    val owner = ownerDescriptor()
    return !owner.startsWith("Landroid/") && !owner.startsWith("Landroidx/") &&
        !owner.startsWith("Ljava/") && !owner.startsWith("Lkotlin/")
}
