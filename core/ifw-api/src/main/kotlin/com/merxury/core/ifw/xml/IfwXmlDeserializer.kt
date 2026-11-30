/*
 * Copyright 2025 Blocker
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

package com.merxury.core.ifw.xml

import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.core.ifw.model.IfwComponentType
import com.merxury.core.ifw.model.IfwFilter
import com.merxury.core.ifw.model.IfwIntentFilter
import com.merxury.core.ifw.model.IfwRule
import com.merxury.core.ifw.model.IfwRules
import com.merxury.core.ifw.model.SenderType
import com.merxury.core.ifw.model.StringMatcher
import com.merxury.core.ifw.xml.IfwXmlConstants.ATTR_BLOCK
import com.merxury.core.ifw.xml.IfwXmlConstants.ATTR_CONTAINS
import com.merxury.core.ifw.xml.IfwXmlConstants.ATTR_EQUALS
import com.merxury.core.ifw.xml.IfwXmlConstants.ATTR_IS_NULL
import com.merxury.core.ifw.xml.IfwXmlConstants.ATTR_LOG
import com.merxury.core.ifw.xml.IfwXmlConstants.ATTR_MAX
import com.merxury.core.ifw.xml.IfwXmlConstants.ATTR_MIN
import com.merxury.core.ifw.xml.IfwXmlConstants.ATTR_NAME
import com.merxury.core.ifw.xml.IfwXmlConstants.ATTR_PATTERN
import com.merxury.core.ifw.xml.IfwXmlConstants.ATTR_REGEX
import com.merxury.core.ifw.xml.IfwXmlConstants.ATTR_STARTS_WITH
import com.merxury.core.ifw.xml.IfwXmlConstants.ATTR_TYPE
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_ACTION
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_AND
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_CATEGORY
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_COMPONENT
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_COMPONENT_FILTER
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_COMPONENT_NAME
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_COMPONENT_PACKAGE
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_DATA
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_HOST
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_INTENT_FILTER
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_MIME_TYPE
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_NOT
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_OR
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_PATH
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_PORT
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_RULES
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_SCHEME
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_SCHEME_SPECIFIC_PART
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_SENDER
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_SENDER_PACKAGE
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_SENDER_PERMISSION
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

/**
 * Deserializes Android Intent Firewall XML into the [IfwRules] domain model.
 *
 * Supports the complete set of AOSP IFW filter types including composite
 * filters (`<and>`, `<or>`, `<not>`), string-based filters with all matching
 * modes, and special filters (`<sender>`, `<port>`, `<category>`, etc.).
 *
 * Thread-safe: each call to [deserialize] creates its own parser instance.
 *
 * @see IfwXmlSerializer for the reverse operation
 */
class IfwXmlDeserializer {

    /**
     * Parses an IFW XML string into an [IfwRules] domain model.
     *
     * @param xml the XML string to parse
     * @return the parsed [IfwRules]
     * @throws IfwXmlParseException if the XML is malformed, truncated or contains unrecognized elements
     */
    fun deserialize(xml: String): IfwRules {
        val parser = newIfwPullParser(xml)

        val rules = mutableListOf<IfwRule>()
        try {
            var rootFound = false
            var eventType = parser.next()
            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG) {
                    if (rootFound) {
                        throw IfwXmlParseException(
                            "Unexpected element <${parser.name}> after <$TAG_RULES> at line ${parser.lineNumber}",
                        )
                    }
                    if (parser.name != TAG_RULES) {
                        throw IfwXmlParseException(
                            "Expected root element <$TAG_RULES>, found <${parser.name}> at line ${parser.lineNumber}",
                        )
                    }
                    rootFound = true
                    parseRulesChildren(parser, rules)
                }
                eventType = parser.next()
            }
            if (!rootFound) {
                throw IfwXmlParseException("Expected root element <$TAG_RULES> at line ${parser.lineNumber}")
            }
        } catch (e: XmlPullParserException) {
            throw IfwXmlParseException("Not well-formed at line ${parser.lineNumber}: ${e.message}", e)
        }
        if (parser.depth != 0) throw unexpectedEndOfDocument(parser)
        return IfwRules(rules)
    }

    private fun parseRulesChildren(parser: XmlPullParser, rules: MutableList<IfwRule>) {
        val outerDepth = parser.depth
        while (true) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> {
                    val componentType = IfwComponentType.fromXmlTag(parser.name)
                    if (componentType != null) {
                        rules.add(parseRule(parser, componentType))
                    } else {
                        skipCurrentTag(parser)
                    }
                }

                XmlPullParser.END_TAG -> if (parser.depth == outerDepth) break

                XmlPullParser.END_DOCUMENT -> throw unexpectedEndOfDocument(parser)
            }
        }
    }

    private fun parseRule(parser: XmlPullParser, componentType: IfwComponentType): IfwRule {
        val block = parser.getAttributeValue(null, ATTR_BLOCK)?.toBoolean() ?: false
        val log = parser.getAttributeValue(null, ATTR_LOG)?.toBoolean() ?: false
        val componentFilters = mutableListOf<String>()
        val intentFilters = mutableListOf<IfwIntentFilter>()
        val filters = parseRuleChildren(parser, componentFilters, intentFilters)
        return IfwRule(
            componentType = componentType,
            block = block,
            log = log,
            componentFilters = componentFilters,
            intentFilters = intentFilters,
            filters = filters,
        )
    }

    private fun parseRuleChildren(
        parser: XmlPullParser,
        componentFilters: MutableList<String>,
        intentFilters: MutableList<IfwIntentFilter>,
    ): List<IfwFilter> {
        val filters = mutableListOf<IfwFilter>()
        val outerDepth = parser.depth
        while (true) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        TAG_INTENT_FILTER -> intentFilters += parseIntentFilter(parser)

                        // AOSP only allows <component-filter> as a direct child of a rule, not inside <and>/<or>/<not>.
                        TAG_COMPONENT_FILTER -> {
                            componentFilters += parseComponentFilter(parser)
                            skipCurrentTag(parser)
                        }

                        else -> filters += parseFilter(parser)
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.depth == outerDepth) {
                        break
                    }
                }

                XmlPullParser.END_DOCUMENT -> throw unexpectedEndOfDocument(parser)
            }
        }
        return filters
    }

    private fun parseFilter(parser: XmlPullParser, depth: Int = 0): IfwFilter {
        if (depth > MAX_FILTER_DEPTH) {
            throw IfwXmlParseException("Filter nesting exceeds maximum depth at line ${parser.lineNumber}")
        }
        return when (parser.name) {
            TAG_AND -> IfwFilter.And(parseFilterChildren(parser, depth + 1))

            TAG_OR -> IfwFilter.Or(parseFilterChildren(parser, depth + 1))

            TAG_NOT -> {
                val children = parseFilterChildren(parser, depth + 1)
                when (children.size) {
                    0 -> throw IfwXmlParseException("<not> must contain a child filter at line ${parser.lineNumber}")

                    1 -> IfwFilter.Not(children.first())

                    else -> throw IfwXmlParseException(
                        "<not> can only contain a single child filter at line ${parser.lineNumber}",
                    )
                }
            }

            // Leaf filters — read attributes, then skip to closing tag
            TAG_ACTION -> parseLeaf(parser) { IfwFilter.Action(parseStringMatcher(parser)) }

            TAG_COMPONENT -> parseLeaf(parser) { IfwFilter.Component(parseStringMatcher(parser)) }

            TAG_COMPONENT_NAME -> parseLeaf(parser) { IfwFilter.ComponentName(parseStringMatcher(parser)) }

            TAG_COMPONENT_PACKAGE -> parseLeaf(parser) { IfwFilter.ComponentPackage(parseStringMatcher(parser)) }

            TAG_DATA -> parseLeaf(parser) { IfwFilter.Data(parseStringMatcher(parser)) }

            TAG_HOST -> parseLeaf(parser) { IfwFilter.Host(parseStringMatcher(parser)) }

            TAG_MIME_TYPE -> parseLeaf(parser) { IfwFilter.MimeType(parseStringMatcher(parser)) }

            TAG_SCHEME -> parseLeaf(parser) { IfwFilter.Scheme(parseStringMatcher(parser)) }

            TAG_SCHEME_SPECIFIC_PART -> parseLeaf(parser) { IfwFilter.SchemeSpecificPart(parseStringMatcher(parser)) }

            TAG_PATH -> parseLeaf(parser) { IfwFilter.Path(parseStringMatcher(parser)) }

            TAG_CATEGORY -> parseLeaf(parser) { IfwFilter.Category(name = requireAttr(parser, ATTR_NAME)) }

            TAG_PORT -> parseLeaf(parser) { parsePort(parser) }

            TAG_SENDER -> parseLeaf(parser) { parseSender(parser) }

            TAG_SENDER_PACKAGE -> parseLeaf(parser) { IfwFilter.SenderPackage(name = requireAttr(parser, ATTR_NAME)) }

            TAG_SENDER_PERMISSION -> parseLeaf(parser) {
                IfwFilter.SenderPermission(name = requireAttr(parser, ATTR_NAME))
            }

            else -> throw IfwXmlParseException(
                "Unknown element in filter list: ${parser.name} at line ${parser.lineNumber}",
            )
        }
    }

    private fun parseFilterChildren(parser: XmlPullParser, depth: Int): List<IfwFilter> {
        val filters = mutableListOf<IfwFilter>()
        val outerDepth = parser.depth
        while (true) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> filters += parseFilter(parser, depth)
                XmlPullParser.END_TAG -> if (parser.depth == outerDepth) break
                XmlPullParser.END_DOCUMENT -> throw unexpectedEndOfDocument(parser)
            }
        }
        return filters
    }

    /**
     * Parses a leaf (non-composite) filter element, then skips to its END_TAG.
     */
    private inline fun parseLeaf(parser: XmlPullParser, parse: () -> IfwFilter): IfwFilter {
        val filter = parse()
        skipCurrentTag(parser)
        return filter
    }

    private fun parseComponentFilter(parser: XmlPullParser): String {
        val name = requireAttr(parser, ATTR_NAME)
        if (ComponentId.unflatten(name) == null) {
            throw IfwXmlParseException("Invalid component name '$name' at line ${parser.lineNumber}")
        }
        return name
    }

    private fun parseSender(parser: XmlPullParser): IfwFilter.Sender {
        val raw = requireAttr(parser, ATTR_TYPE)
        return try {
            IfwFilter.Sender(type = SenderType.fromXmlValue(raw))
        } catch (e: IllegalArgumentException) {
            throw IfwXmlParseException("Invalid sender type '$raw' at line ${parser.lineNumber}", e)
        }
    }

    private fun parseStringMatcher(parser: XmlPullParser): StringMatcher {
        var matcher: StringMatcher? = null
        // Match Android's StringFilter: dispatch standard matcher attributes by local name
        // regardless of XML namespace, and reject multiple standard matchers on one element.
        for (index in 0 until parser.attributeCount) {
            val parsed = when (parser.getAttributeName(index)) {
                ATTR_EQUALS -> StringMatcher.Equals(parser.getAttributeValue(index))
                ATTR_STARTS_WITH -> StringMatcher.StartsWith(parser.getAttributeValue(index))
                ATTR_CONTAINS -> StringMatcher.Contains(parser.getAttributeValue(index))
                ATTR_PATTERN -> StringMatcher.Pattern(parser.getAttributeValue(index))
                ATTR_REGEX -> StringMatcher.Regex(parser.getAttributeValue(index))
                ATTR_IS_NULL -> StringMatcher.IsNull(parser.getAttributeValue(index).toBoolean())
                else -> null
            }
            if (parsed != null) {
                if (matcher != null) {
                    throw IfwXmlParseException(
                        "Multiple string matcher attributes found on <${parser.name}> at line ${parser.lineNumber}",
                    )
                }
                matcher = parsed
            }
        }
        if (matcher != null) return matcher
        // Fallback: legacy "name" attribute (used by old Blocker format) only when no standard matcher is present.
        parser.getAttributeValue(null, ATTR_NAME)?.let {
            return StringMatcher.Equals(it)
        }
        // Android's Intent Firewall treats a string filter without matcher attributes as an existence check.
        return StringMatcher.Exists
    }

    private fun parsePort(parser: XmlPullParser): IfwFilter.Port = try {
        IfwFilter.Port(
            equals = parser.getAttributeValue(null, ATTR_EQUALS)?.toInt(),
            min = parser.getAttributeValue(null, ATTR_MIN)?.toInt(),
            max = parser.getAttributeValue(null, ATTR_MAX)?.toInt(),
        )
    } catch (e: NumberFormatException) {
        throw IfwXmlParseException("Invalid port at line ${parser.lineNumber}: ${e.message}", e)
    } catch (e: IllegalArgumentException) {
        throw IfwXmlParseException("Invalid port at line ${parser.lineNumber}: ${e.message}", e)
    }

    private fun requireAttr(parser: XmlPullParser, attr: String): String = parser.getAttributeValue(null, attr)
        ?: throw IfwXmlParseException(
            "Missing required attribute '$attr' on <${parser.name}> at line ${parser.lineNumber}",
        )
}

private const val MAX_FILTER_DEPTH = 64

/**
 * Thrown when IFW XML content cannot be parsed.
 *
 * @property message a description of what went wrong, including line number when available
 */
class IfwXmlParseException @JvmOverloads constructor(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

internal fun unexpectedEndOfDocument(parser: XmlPullParser) = IfwXmlParseException("Unexpected end of document at line ${parser.lineNumber}")
