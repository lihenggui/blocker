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

import com.merxury.blocker.core.model.sdk.SdkInitSpec
import com.merxury.blocker.core.model.sdk.SdkLocalizedText
import com.merxury.blocker.core.model.sdk.SdkMatchClause
import com.merxury.blocker.core.model.sdk.SdkRule
import com.merxury.blocker.core.model.sdk.SdkStartup
import com.merxury.blocker.core.sdkhook.contract.parseHookableEntryPoint
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import kotlinx.serialization.json.intOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream

private val idPattern = Regex("[a-z][a-z0-9]*(?:[.-][a-z0-9]+)*+")
private val reservedProductIdPattern = Regex("rule-[1-9][0-9]*")
private const val NAME = "[A-Za-z_$][A-Za-z0-9_$]*"
private const val TYPE = "\\[{0,255}(?:[BCDFIJSZ]|L$NAME(?:/$NAME)*+;)"
private val signalPattern = Regex(
    "(?:class:|initializer:|component:(?:activity|service|receiver|provider):)$NAME(?:\\.$NAME)++" +
        "|(?:method|instance):L$NAME(?:/$NAME)++;->$NAME\\((?:$TYPE)*+\\)(?:V|$TYPE)",
)

/** Lightweight metadata of an indexed [SdkRule], kept in memory for catalog listing and lookup. */
internal data class SdkRuleSummary(
    val id: String,
    val ruleId: Int?,
    val name: String?,
    val category: String? = null,
    val capabilities: List<String> = emptyList(),
    val icon: String? = null,
    val website: String? = null,
    val i18n: Map<String, SdkLocalizedText> = emptyMap(),
    val hasInitControl: Boolean = false,
    val declaredComponentCount: Int = 0,
)

/** Keeps the DEX lookup keys in memory and decodes only rules that could match the app. */
@OptIn(ExperimentalSerializationApi::class)
internal class SdkRuleIndex private constructor(
    records: List<ByteArray>,
    val summaries: List<SdkRuleSummary>,
    private val declarations: Map<String, Int>,
    val methodOwners: Set<String>,
    val providerOwners: Set<String>,
    val exclusiveAutomaticProviders: Set<String>,
    private val exclusiveComponents: Map<String, Int>,
    val exclusiveComponentIds: Map<String, String>,
    val exclusiveComponentRuleIds: Map<String, Int?>,
    val sharedComponentClasses: Set<String>,
) {
    val rules: List<SdkRule> = EncodedRules(records)

    val summariesById: Map<String, SdkRuleSummary> = summaries.associateBy { it.id }

    val hasExclusiveComponents: Boolean get() = exclusiveComponents.isNotEmpty()

    /** Every component class name owned exclusively or jointly by any SDK in this catalog. */
    val knownComponentClasses: Set<String> = buildSet(exclusiveComponentRuleIds.size + sharedComponentClasses.size) {
        addAll(exclusiveComponentRuleIds.keys)
        addAll(sharedComponentClasses)
    }

    // Account for the packed rules, UTF-16 descriptor text and the string/table
    // entries that stay reachable while the next snapshot is being built.
    val estimatedRetainedBytes: Long = records.sumOf { it.size.toLong() } +
        summaries.sumOf { summary ->
            KEY_OVERHEAD_BYTES + (summary.id.length + (summary.name?.length ?: 0)).toLong() * Char.SIZE_BYTES
        } +
        declarations.keys.estimatedKeyBytes() +
        methodOwners.estimatedKeyBytes() +
        providerOwners.estimatedKeyBytes() +
        exclusiveAutomaticProviders.estimatedKeyBytes() +
        exclusiveComponents.keys.estimatedKeyBytes() +
        exclusiveComponentRuleIds.keys.estimatedKeyBytes() +
        sharedComponentClasses.estimatedKeyBytes()

    operator fun contains(descriptor: String): Boolean = descriptor in declarations

    fun candidates(present: Set<String>): List<SdkRule> = candidatesIndexed(present).map { it.value }

    fun candidatesIndexed(present: Set<String>): List<IndexedValue<SdkRule>> = present
        .mapNotNull { declarations[it.dexDescriptor()] }
        .filter { it != SHARED }
        .distinct()
        .sorted()
        .map { IndexedValue(it, rules[it]) }

    /** Resolves SDK product IDs whose DEX match clauses are satisfied by [present]. */
    fun matchedDexIds(present: Set<String>): Set<String> = candidatesIndexed(present)
        .mapNotNullTo(LinkedHashSet()) { (_, rule) ->
            if (rule.match.any { present.containsAll(it.allOf) }) rule.id else null
        }

    /**
     * Resolves rule positions exclusively owning any component fact in [declaredComponents],
     * letting callers skip positions already matched by DEX before decoding the packed rule.
     */
    fun manifestCandidatePositions(declaredComponents: Set<String>): List<Int> = declaredComponents
        .mapNotNull { exclusiveComponents[it] }
        .distinct()
        .sorted()

    companion object {
        fun decode(input: InputStream, allowedRuleIds: Set<Long>? = null): SdkRuleIndex = Json.decodeFromStream(PayloadDecoder(allowedRuleIds), input)

        operator fun invoke(rules: List<SdkRule>, allowedRuleIds: Set<Long>? = null): SdkRuleIndex = Builder(allowedRuleIds, enforceSortedOrder = false).apply { rules.forEach(::add) }.build()
    }

    private class Builder(
        private val allowedRuleIds: Set<Long>?,
        private val enforceSortedOrder: Boolean,
    ) {
        private val ids = hashSetOf<String>()
        private val ruleIds = hashSetOf<Int>()
        private var previousId: String? = null
        private val declarations = HashMap<String, Int>()
        private val exclusiveClasses = HashMap<String, Int>()
        private val providerOwners = hashSetOf<String>()
        private val automaticProviders = hashSetOf<String>()
        private val exclusiveComponentClasses = hashSetOf<String>()
        private val exclusiveComponents = HashMap<String, Int>()
        private val exclusiveComponentIds = HashMap<String, String>()
        private val exclusiveComponentRuleIds = HashMap<String, Int?>()
        private val sharedComponents = HashMap<String, String>()
        private val sharedComponentClassNames = hashSetOf<String>()
        private val unconfirmed = hashSetOf<String>()
        private val identities = mutableListOf<List<String>>()
        private val summaries = mutableListOf<SdkRuleSummary>()
        private val records = mutableListOf<ByteArray>()
        private val buffer = ByteArrayOutputStream()

        fun add(rule: SdkRule) {
            require(idPattern.matches(rule.id) && ids.add(rule.id)) { "Invalid or duplicate SDK ID: ${rule.id}" }
            if (enforceSortedOrder) {
                require(previousId == null || checkNotNull(previousId).precedesCodePoints(rule.id)) {
                    "SDK IDs must be sorted: ${rule.id}"
                }
            }
            previousId = rule.id
            val hasRuleId = rule.ruleId != null
            val hasName = rule.name != null
            require(hasRuleId != hasName) { "${rule.id}: expected exactly one of ruleId or name" }
            if (hasRuleId) {
                val rid = checkNotNull(rule.ruleId)
                require(rid > 0 && ruleIds.add(rid)) { "${rule.id}: invalid or duplicate ruleId $rid" }
                require(rule.id == "rule-$rid") { "${rule.id}: linked product ID must match rule-$rid" }
                require(allowedRuleIds == null || rid.toLong() in allowedRuleIds) {
                    "${rule.id}: unknown ruleId $rid"
                }
            } else {
                val name = checkNotNull(rule.name)
                require(!reservedProductIdPattern.matches(rule.id)) { "${rule.id}: reserved product ID namespace" }
                require(name.isNotEmpty() && name == name.trim()) { "${rule.id}: invalid SDK name" }
            }
            require(rule.match.isNotEmpty()) { "${rule.id}: expected at least one match clause" }
            if (enforceSortedOrder) {
                require(rule.components.isStrictlySortedCodePoints()) { "${rule.id}: components must be sorted and unique" }
                require(rule.sharedComponents.isStrictlySortedCodePoints()) {
                    "${rule.id}: sharedComponents must be sorted and unique"
                }
            }
            for (component in rule.components) {
                require(component.startsWith("component:") && component.validSignal()) {
                    "${rule.id}: invalid component $component"
                }
                val owner = component.ownerDescriptor()
                require(exclusiveComponentClasses.add(owner)) { "${rule.id}: duplicate exclusive component $component" }
                val prev = exclusiveClasses.put(owner, records.size)
                require(prev == null || prev == records.size) { "${rule.id}: shared exclusive component $component" }
                exclusiveComponents[component] = records.size
                exclusiveComponentIds[component] = rule.id
                exclusiveComponentRuleIds[component.substringAfterLast(':')] = rule.ruleId
            }
            require(rule.sharedComponents.distinct().size == rule.sharedComponents.size) {
                "${rule.id}: duplicate shared component"
            }
            for (component in rule.sharedComponents) {
                require(component.startsWith("component:") && component.validSignal()) {
                    "${rule.id}: invalid shared component $component"
                }
                val owner = component.ownerDescriptor()
                val previous = sharedComponents.put(owner, component)
                require(previous == null || previous == component) {
                    "${rule.id}: conflicting shared component $component"
                }
                sharedComponentClassNames.add(component.substringAfterLast(':'))
                if (previous == null) unconfirmed.add(owner) else unconfirmed.remove(owner)
            }
            val seenClauses = hashSetOf<List<String>>()
            var previousClause: List<String>? = null
            for (clause in rule.match) {
                if (enforceSortedOrder) {
                    require(clause.allOf.isStrictlySortedCodePoints()) { "${rule.id}: allOf must be sorted and unique" }
                    require(previousClause == null || compareCodePointLists(checkNotNull(previousClause), clause.allOf) < 0) {
                        "${rule.id}: match clauses must be sorted and unique"
                    }
                    require(clause.initialization.map { it.entryPoint }.isStrictlySortedCodePoints()) {
                        "${rule.id}: initialization must be sorted by entryPoint"
                    }
                }
                previousClause = clause.allOf
                addClause(rule.id, clause, seenClauses)
            }
            buffer.reset()
            Json.encodeToStream(rule, buffer)
            summaries.add(
                SdkRuleSummary(
                    id = rule.id,
                    ruleId = rule.ruleId,
                    name = rule.name,
                    category = rule.category,
                    capabilities = rule.capabilities,
                    icon = rule.icon,
                    website = rule.website,
                    i18n = rule.i18n,
                    hasInitControl = rule.match.any { clause ->
                        clause.initialization.any { parseHookableEntryPoint(it.entryPoint) != null }
                    },
                    declaredComponentCount = rule.components.size + rule.sharedComponents.size,
                ),
            )
            records.add(buffer.toByteArray())
        }

        private fun addClause(sdkId: String, clause: SdkMatchClause, seenClauses: MutableSet<List<String>>) {
            require(clause.allOf.isNotEmpty() && clause.allOf.toSet().size == clause.allOf.size) {
                "$sdkId: invalid allOf clause"
            }
            require(seenClauses.add(clause.allOf.sorted())) { "$sdkId: duplicate match clause" }
            identities.add(
                clause.allOf.map { fact ->
                    require(fact.startsWith("class:") || fact.startsWith("method:")) {
                        "$sdkId: invalid identity signal $fact"
                    }
                    require(fact.validSignal()) { "$sdkId: malformed identity signal $fact" }
                    fact.dexDescriptor().also(::claim)
                },
            )
            val targets = hashSetOf<String>()
            for ((route, target) in clause.initialization) {
                require(target.validSignal() && targets.add(target)) {
                    "$sdkId: invalid or duplicate initialization entry $target"
                }
                val owner = target.ownerDescriptor()
                val previous = exclusiveClasses.put(owner, records.size)
                require(previous == null || previous == records.size) {
                    "$sdkId: shared initialization owner $owner"
                }
                when (route) {
                    SdkStartup.AUTOMATIC -> {
                        require(target.startsWith("initializer:") || target.startsWith("component:provider:")) {
                            "$sdkId: unsupported automatic entry point $target"
                        }
                        if (target.startsWith("component:provider:")) {
                            providerOwners.add(owner)
                            automaticProviders.add(target)
                        }
                        claim(owner)
                    }

                    SdkStartup.EXPLICIT, SdkStartup.DEFERRED -> {
                        require(target.isMethodSignal()) { "$sdkId: unsupported $route entry point $target" }
                        claim(target.dexDescriptor())
                    }
                }
            }
        }

        // A descriptor belongs to one rule or is shared. Keep a single lookup for DEX
        // scanning and matching, including declarations reused across clauses.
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
            // Every matching clause has a unique declaration. The scanner rechecks
            // its complete allOf list after selecting the corresponding rules.
            require(identities.all { required -> required.any { declarations.getValue(it) != SHARED } }) {
                "SDK recognition clause has no distinguishing declaration"
            }
            require(unconfirmed.isEmpty() && sharedComponents.keys.none(exclusiveClasses::containsKey)) {
                "Invalid shared component ownership"
            }
            val methodOwners = hashSetOf<String>()
            for ((descriptor, position) in declarations) {
                val owner = descriptor.substringBefore("->")
                require(owner !in sharedComponents) { "Shared component used as declaration: $owner" }
                if (owner != descriptor) methodOwners.add(owner)
                exclusiveClasses[owner]?.let { require(it == position) { "Conflicting exclusive owner: $owner" } }
            }
            return SdkRuleIndex(
                records = records,
                summaries = summaries,
                declarations = declarations,
                methodOwners = methodOwners,
                providerOwners = providerOwners,
                exclusiveAutomaticProviders = automaticProviders.filterTo(hashSetOf()) { it in exclusiveComponents },
                exclusiveComponents = exclusiveComponents,
                exclusiveComponentIds = exclusiveComponentIds,
                exclusiveComponentRuleIds = exclusiveComponentRuleIds,
                sharedComponentClasses = sharedComponentClassNames,
            )
        }
    }

    /**
     * Streaming decoder for [SdkRule] that forbids explicit JSON `null` values on optional fields
     * in accordance with schema/v2.md.
     */
    private object StrictSdkRuleDecoder : KSerializer<SdkRule> {
        private val stringList = ListSerializer(String.serializer())
        private val i18nMap = MapSerializer(String.serializer(), StrictLocalizedTextDecoder)
        private val clauseList = ListSerializer(StrictClauseDecoder)

        override val descriptor: SerialDescriptor = buildClassSerialDescriptor("SdkRule") {
            element("id", String.serializer().descriptor)
            element("ruleId", Int.serializer().descriptor, isOptional = true)
            element("name", String.serializer().descriptor, isOptional = true)
            element("category", String.serializer().descriptor, isOptional = true)
            element("capabilities", stringList.descriptor, isOptional = true)
            element("icon", String.serializer().descriptor, isOptional = true)
            element("website", String.serializer().descriptor, isOptional = true)
            element("i18n", i18nMap.descriptor, isOptional = true)
            element("match", clauseList.descriptor)
            element("components", stringList.descriptor, isOptional = true)
            element("sharedComponents", stringList.descriptor, isOptional = true)
        }

        override fun serialize(encoder: Encoder, value: SdkRule): Unit = error("Decode only")

        override fun deserialize(decoder: Decoder): SdkRule = decoder.decodeStructure(descriptor) {
            var id: String? = null
            var ruleId: Int? = null
            var name: String? = null
            var category: String? = null
            var capabilities: List<String> = emptyList()
            var icon: String? = null
            var website: String? = null
            var i18n: Map<String, SdkLocalizedText> = emptyMap()
            var match: List<SdkMatchClause>? = null
            var components: List<String> = emptyList()
            var sharedComponents: List<String> = emptyList()
            var sawCapabilities = false
            var sawI18n = false
            var sawComponents = false
            var sawSharedComponents = false
            while (true) {
                when (val idx = decodeElementIndex(descriptor)) {
                    CompositeDecoder.DECODE_DONE -> break

                    0 -> {
                        if (id != null) throw SerializationException("Duplicate id")
                        id = decodeStringElement(descriptor, 0)
                    }

                    1 -> {
                        if (ruleId != null) throw SerializationException("Duplicate ruleId")
                        ruleId = if (this is JsonDecoder) {
                            val prim = decodeSerializableElement(descriptor, 1, JsonPrimitive.serializer())
                            if (prim.isString) throw SerializationException("ruleId must be an integer, not a string")
                            prim.intOrNull ?: throw SerializationException("Invalid integer ruleId: ${prim.content}")
                        } else {
                            decodeIntElement(descriptor, 1)
                        }
                    }

                    2 -> {
                        if (name != null) throw SerializationException("Duplicate name")
                        name = decodeStringElement(descriptor, 2)
                    }

                    3 -> {
                        if (category != null) throw SerializationException("Duplicate category")
                        category = decodeStringElement(descriptor, 3)
                        if (category.isBlank()) throw SerializationException("category must not be blank")
                    }

                    4 -> {
                        if (sawCapabilities) throw SerializationException("Duplicate capabilities")
                        sawCapabilities = true
                        capabilities = decodeSerializableElement(descriptor, 4, stringList)
                        if (capabilities.isEmpty()) throw SerializationException("capabilities must be omitted when empty")
                    }

                    5 -> {
                        if (icon != null) throw SerializationException("Duplicate icon")
                        icon = decodeStringElement(descriptor, 5)
                        if (icon.isBlank()) throw SerializationException("icon must not be blank")
                    }

                    6 -> {
                        if (website != null) throw SerializationException("Duplicate website")
                        website = decodeStringElement(descriptor, 6)
                        if (website.isBlank()) throw SerializationException("website must not be blank")
                    }

                    7 -> {
                        if (sawI18n) throw SerializationException("Duplicate i18n")
                        sawI18n = true
                        i18n = decodeSerializableElement(descriptor, 7, i18nMap)
                        if (i18n.isEmpty()) throw SerializationException("i18n must be omitted when empty")
                    }

                    8 -> {
                        if (match != null) throw SerializationException("Duplicate match")
                        match = decodeSerializableElement(descriptor, 8, clauseList)
                    }

                    9 -> {
                        if (sawComponents) throw SerializationException("Duplicate components")
                        sawComponents = true
                        components = decodeSerializableElement(descriptor, 9, stringList)
                        if (components.isEmpty()) throw SerializationException("components must be omitted when empty")
                    }

                    10 -> {
                        if (sawSharedComponents) throw SerializationException("Duplicate sharedComponents")
                        sawSharedComponents = true
                        sharedComponents = decodeSerializableElement(descriptor, 10, stringList)
                        if (sharedComponents.isEmpty()) {
                            throw SerializationException("sharedComponents must be omitted when empty")
                        }
                    }

                    else -> throw SerializationException("Unexpected SdkRule field index $idx")
                }
            }
            SdkRule(
                id = id ?: throw SerializationException("Missing id"),
                ruleId = ruleId,
                name = name,
                category = category,
                capabilities = capabilities,
                icon = icon,
                website = website,
                i18n = i18n,
                match = match ?: throw SerializationException("Missing match"),
                components = components,
                sharedComponents = sharedComponents,
            )
        }
    }

    private object StrictLocalizedTextDecoder : KSerializer<SdkLocalizedText> {
        override val descriptor: SerialDescriptor = buildClassSerialDescriptor("SdkLocalizedText") {
            element("name", String.serializer().descriptor, isOptional = true)
            element("company", String.serializer().descriptor, isOptional = true)
            element("description", String.serializer().descriptor, isOptional = true)
        }

        override fun serialize(encoder: Encoder, value: SdkLocalizedText): Unit = error("Decode only")

        override fun deserialize(decoder: Decoder): SdkLocalizedText = decoder.decodeStructure(descriptor) {
            var name: String? = null
            var company: String? = null
            var description: String? = null
            while (true) {
                when (val idx = decodeElementIndex(descriptor)) {
                    CompositeDecoder.DECODE_DONE -> break

                    0 -> {
                        if (name != null) throw SerializationException("Duplicate i18n.name")
                        name = decodeStringElement(descriptor, 0)
                    }

                    1 -> {
                        if (company != null) throw SerializationException("Duplicate i18n.company")
                        company = decodeStringElement(descriptor, 1)
                    }

                    2 -> {
                        if (description != null) throw SerializationException("Duplicate i18n.description")
                        description = decodeStringElement(descriptor, 2)
                    }

                    else -> throw SerializationException("Unexpected SdkLocalizedText field index $idx")
                }
            }
            SdkLocalizedText(name = name, company = company, description = description)
        }
    }

    private object StrictClauseDecoder : KSerializer<SdkMatchClause> {
        private val stringList = ListSerializer(String.serializer())
        private val initList = ListSerializer(SdkInitSpec.serializer())

        override val descriptor: SerialDescriptor = buildClassSerialDescriptor("SdkMatchClause") {
            element("allOf", stringList.descriptor)
            element("initialization", initList.descriptor, isOptional = true)
        }

        override fun serialize(encoder: Encoder, value: SdkMatchClause): Unit = error("Decode only")

        override fun deserialize(decoder: Decoder): SdkMatchClause = decoder.decodeStructure(descriptor) {
            var allOf: List<String>? = null
            var initialization: List<SdkInitSpec> = emptyList()
            var sawInit = false
            while (true) {
                when (val idx = decodeElementIndex(descriptor)) {
                    CompositeDecoder.DECODE_DONE -> break

                    0 -> {
                        if (allOf != null) throw SerializationException("Duplicate allOf")
                        allOf = decodeSerializableElement(descriptor, 0, stringList)
                    }

                    1 -> {
                        if (sawInit) throw SerializationException("Duplicate initialization")
                        sawInit = true
                        initialization = decodeSerializableElement(descriptor, 1, initList)
                        if (initialization.isEmpty()) {
                            throw SerializationException("initialization must be omitted when empty")
                        }
                    }

                    else -> throw SerializationException("Unexpected SdkMatchClause field index $idx")
                }
            }
            SdkMatchClause(
                allOf = allOf ?: throw SerializationException("Missing allOf"),
                initialization = initialization,
            )
        }
    }

    private class RulesDecoder(private val allowedRuleIds: Set<Long>?) : DeserializationStrategy<SdkRuleIndex> {
        override val descriptor = ListSerializer(StrictSdkRuleDecoder).descriptor

        override fun deserialize(decoder: Decoder) = decoder.decodeStructure(descriptor) {
            val builder = Builder(allowedRuleIds, enforceSortedOrder = true)
            while (true) {
                val position = decodeElementIndex(descriptor)
                if (position == CompositeDecoder.DECODE_DONE) break
                builder.add(decodeSerializableElement(descriptor, position, StrictSdkRuleDecoder))
            }
            builder.build()
        }
    }

    private class PayloadDecoder(private val allowedRuleIds: Set<Long>?) : DeserializationStrategy<SdkRuleIndex> {
        private val rulesDecoder = RulesDecoder(allowedRuleIds)
        override val descriptor = buildClassSerialDescriptor("SdksPayload") {
            element("sdks", rulesDecoder.descriptor)
        }

        override fun deserialize(decoder: Decoder) = decoder.decodeStructure(descriptor) {
            require(decodeElementIndex(descriptor) == 0) { "Expected sdks array" }
            val index = decodeSerializableElement(descriptor, 0, rulesDecoder)
            require(decodeElementIndex(descriptor) == CompositeDecoder.DECODE_DONE) { "Unexpected fields in sdks.json" }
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
        !owner.startsWith("Ljava/") && !owner.startsWith("Lkotlin/") &&
        !owner.startsWith("Ljavax/") && !owner.startsWith("Lkotlinx/")
}

private fun String.precedesCodePoints(other: String): Boolean = compareCodePoints(this, other) < 0

private fun List<String>.isStrictlySortedCodePoints(): Boolean = zipWithNext().all { (a, b) -> a.precedesCodePoints(b) }

private fun compareCodePoints(left: String, right: String): Int {
    var i = 0
    var j = 0
    while (i < left.length && j < right.length) {
        val cpL = left.codePointAt(i)
        val cpR = right.codePointAt(j)
        if (cpL != cpR) return cpL.compareTo(cpR)
        i += Character.charCount(cpL)
        j += Character.charCount(cpR)
    }
    return left.length.compareTo(right.length)
}

private fun compareCodePointLists(left: List<String>, right: List<String>): Int {
    val minSize = minOf(left.size, right.size)
    for (i in 0 until minSize) {
        val cmp = compareCodePoints(left[i], right[i])
        if (cmp != 0) return cmp
    }
    return left.size.compareTo(right.size)
}
