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

package com.merxury.core.ifw.xml

import com.merxury.core.ifw.model.IfwExtraValue
import com.merxury.core.ifw.model.IfwIntentExtras
import com.merxury.core.ifw.xml.IfwXmlConstants.ATTR_NAME
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_INTENT_EXTRAS
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlSerializer

private const val MAX_EXTRAS_DEPTH = 32
private const val MAX_ARRAY_LENGTH = 65_536
private const val ATTR_VALUE = "value"
private const val ATTR_NUM = "num"
private const val TAG_NULL = "null"
private const val TAG_BOOLEAN = "boolean"
private const val TAG_INT = "int"
private const val TAG_LONG = "long"
private const val TAG_DOUBLE = "double"
private const val TAG_STRING = "string"
private const val TAG_BOOLEAN_ARRAY = "boolean-array"
private const val TAG_INT_ARRAY = "int-array"
private const val TAG_LONG_ARRAY = "long-array"
private const val TAG_DOUBLE_ARRAY = "double-array"
private const val TAG_STRING_ARRAY = "string-array"
private const val TAG_ITEM = "item"
private const val TAG_MAP = "map"
private const val TAG_PBUNDLE_MAP = "pbundle_as_map"

/**
 * Parses an Android `PersistableBundle` `<extras>` XML subtree in pure Kotlin, validating every
 * entry against the types accepted by `PersistableBundle.restoreFromXml()`.
 */
internal fun parseIntentExtras(parser: XmlPullParser, depth: Int = 0): IfwIntentExtras {
    if (depth > MAX_EXTRAS_DEPTH) {
        throw IfwXmlParseException("Extras nesting exceeds maximum depth at line ${parser.lineNumber}")
    }
    val values = linkedMapOf<String?, IfwExtraValue>()
    val outerDepth = parser.depth
    while (true) {
        when (parser.next()) {
            XmlPullParser.START_TAG -> {
                // PersistableBundle allows a null key, serialized as an absent name attribute.
                val key = parser.getAttributeValue(null, ATTR_NAME)
                values[key] = parseExtraValue(parser, depth)
            }

            XmlPullParser.END_TAG -> if (parser.depth == outerDepth) break

            XmlPullParser.END_DOCUMENT -> throw unexpectedEndOfDocument(parser)
        }
    }
    return IfwIntentExtras(values)
}

private fun parseExtraValue(parser: XmlPullParser, depth: Int): IfwExtraValue = when (parser.name) {
    TAG_NULL -> {
        requireEmptyElement(parser)
        IfwExtraValue.Null
    }

    TAG_BOOLEAN -> {
        val raw = requireExtraAttr(parser, ATTR_VALUE)
        requireEmptyElement(parser)
        IfwExtraValue.BooleanValue(parseBooleanStrict(raw, parser))
    }

    TAG_INT -> {
        val raw = requireExtraAttr(parser, ATTR_VALUE)
        requireEmptyElement(parser)
        IfwExtraValue.IntValue(parseNumber(parser, "int", raw) { it.toInt() })
    }

    TAG_LONG -> {
        val raw = requireExtraAttr(parser, ATTR_VALUE)
        requireEmptyElement(parser)
        IfwExtraValue.LongValue(parseNumber(parser, "long", raw) { it.toLong() })
    }

    TAG_DOUBLE -> {
        val raw = requireExtraAttr(parser, ATTR_VALUE)
        requireEmptyElement(parser)
        IfwExtraValue.DoubleValue(parseNumber(parser, "double", raw) { it.toDouble() })
    }

    TAG_STRING -> IfwExtraValue.StringValue(readTextContent(parser))

    TAG_BOOLEAN_ARRAY -> IfwExtraValue.BooleanArrayValue(
        parseArray(parser, defaultValue = false) { raw -> parseBooleanStrict(raw, parser) },
    )

    TAG_INT_ARRAY -> IfwExtraValue.IntArrayValue(
        parseArray(parser, defaultValue = 0) { raw -> parseNumber(parser, "int", raw) { it.toInt() } },
    )

    TAG_LONG_ARRAY -> IfwExtraValue.LongArrayValue(
        parseArray(parser, defaultValue = 0L) { raw -> parseNumber(parser, "long", raw) { it.toLong() } },
    )

    TAG_DOUBLE_ARRAY -> IfwExtraValue.DoubleArrayValue(
        parseArray(parser, defaultValue = 0.0) { raw -> parseNumber(parser, "double", raw) { it.toDouble() } },
    )

    TAG_STRING_ARRAY -> IfwExtraValue.StringArrayValue(parseStringArray(parser))

    TAG_PBUNDLE_MAP, TAG_MAP -> IfwExtraValue.BundleValue(parseIntentExtras(parser, depth + 1))

    else -> throw IfwXmlParseException(
        "Unsupported extras element <${parser.name}> at line ${parser.lineNumber}",
    )
}

private fun requireEmptyElement(parser: XmlPullParser) {
    val tagName = parser.name
    val outerDepth = parser.depth
    while (true) {
        when (parser.next()) {
            XmlPullParser.END_TAG -> if (parser.depth == outerDepth) return

            XmlPullParser.START_TAG -> throw IfwXmlParseException(
                "Unexpected child element <${parser.name}> inside <$tagName> at line ${parser.lineNumber}",
            )

            XmlPullParser.TEXT, XmlPullParser.CDSECT -> throw IfwXmlParseException(
                "Unexpected text inside <$tagName> at line ${parser.lineNumber}",
            )

            XmlPullParser.END_DOCUMENT -> throw unexpectedEndOfDocument(parser)
        }
    }
}

private fun readTextContent(parser: XmlPullParser): String {
    val text = StringBuilder()
    val outerDepth = parser.depth
    while (true) {
        when (parser.next()) {
            XmlPullParser.TEXT, XmlPullParser.CDSECT -> text.append(parser.text)

            XmlPullParser.START_TAG -> throw IfwXmlParseException(
                "Unexpected child element <${parser.name}> inside <$TAG_STRING> at line ${parser.lineNumber}",
            )

            XmlPullParser.END_TAG -> if (parser.depth == outerDepth) break

            XmlPullParser.END_DOCUMENT -> throw unexpectedEndOfDocument(parser)
        }
    }
    return text.toString()
}

private inline fun <T> parseArray(parser: XmlPullParser, defaultValue: T, convert: (String) -> T): List<T> {
    val tagName = parser.name
    val expected = parseArrayLength(parser)
    val items = mutableListOf<T>()
    val outerDepth = parser.depth
    while (true) {
        when (parser.next()) {
            XmlPullParser.START_TAG -> {
                if (parser.name != TAG_ITEM) {
                    throw IfwXmlParseException(
                        "Expected <$TAG_ITEM> inside <$tagName>, found <${parser.name}> at line ${parser.lineNumber}",
                    )
                }
                if (items.size >= expected) {
                    throw IfwXmlParseException(
                        "Too many items in <$tagName> (expected $expected) at line ${parser.lineNumber}",
                    )
                }
                val raw = requireExtraAttr(parser, ATTR_VALUE)
                requireEmptyElement(parser)
                items += convert(raw)
            }

            XmlPullParser.END_TAG -> if (parser.depth == outerDepth) break

            XmlPullParser.END_DOCUMENT -> throw unexpectedEndOfDocument(parser)
        }
    }
    // Mirror Android's XmlUtils array readers: omitted trailing entries default to the zero/false value.
    while (items.size < expected) {
        items += defaultValue
    }
    return items
}

private fun parseStringArray(parser: XmlPullParser): List<String?> {
    val expected = parseArrayLength(parser)
    val items = mutableListOf<String?>()
    val outerDepth = parser.depth
    while (true) {
        when (parser.next()) {
            XmlPullParser.START_TAG -> {
                if (parser.name != TAG_ITEM) {
                    throw IfwXmlParseException(
                        "Expected <$TAG_ITEM> inside <$TAG_STRING_ARRAY>, found <${parser.name}> at line ${parser.lineNumber}",
                    )
                }
                if (items.size >= expected) {
                    throw IfwXmlParseException(
                        "Too many items in <$TAG_STRING_ARRAY> (expected $expected) at line ${parser.lineNumber}",
                    )
                }
                val value = parser.getAttributeValue(null, ATTR_VALUE)
                requireEmptyElement(parser)
                items += value
            }

            XmlPullParser.END_TAG -> if (parser.depth == outerDepth) break

            XmlPullParser.END_DOCUMENT -> throw unexpectedEndOfDocument(parser)
        }
    }
    while (items.size < expected) {
        items += null
    }
    return items
}

private fun parseArrayLength(parser: XmlPullParser): Int {
    val raw = requireExtraAttr(parser, ATTR_NUM)
    val length = parseNumber(parser, "array length", raw) { it.toInt() }
    if (length < 0 || length > MAX_ARRAY_LENGTH) {
        throw IfwXmlParseException("Invalid array length '$raw' at line ${parser.lineNumber}")
    }
    return length
}

private fun parseBooleanStrict(raw: String, parser: XmlPullParser): Boolean = when {
    raw.equals("true", ignoreCase = true) -> true
    raw.equals("false", ignoreCase = true) -> false
    else -> throw IfwXmlParseException("Invalid boolean value '$raw' in extras at line ${parser.lineNumber}")
}

private inline fun <T> parseNumber(parser: XmlPullParser, label: String, raw: String, convert: (String) -> T): T = try {
    convert(raw)
} catch (e: NumberFormatException) {
    throw IfwXmlParseException("Invalid $label value '$raw' in extras at line ${parser.lineNumber}", e)
}

private fun requireExtraAttr(parser: XmlPullParser, attr: String): String = parser.getAttributeValue(null, attr)
    ?: throw IfwXmlParseException(
        "Missing required attribute '$attr' on <${parser.name}> in extras at line ${parser.lineNumber}",
    )

internal fun serializeIntentExtras(serializer: XmlSerializer, extras: IfwIntentExtras) {
    serializer.startTag(null, TAG_INTENT_EXTRAS)
    serializeExtrasEntries(serializer, extras)
    serializer.endTag(null, TAG_INTENT_EXTRAS)
}

private fun serializeExtrasEntries(serializer: XmlSerializer, extras: IfwIntentExtras) {
    extras.values.forEach { (key, value) ->
        when (value) {
            IfwExtraValue.Null -> {
                serializer.startTag(null, TAG_NULL)
                key?.let { serializer.attribute(null, ATTR_NAME, it) }
                serializer.endTag(null, TAG_NULL)
            }

            is IfwExtraValue.BooleanValue -> serializePrimitive(serializer, TAG_BOOLEAN, key, value.value.toString())

            is IfwExtraValue.IntValue -> serializePrimitive(serializer, TAG_INT, key, value.value.toString())

            is IfwExtraValue.LongValue -> serializePrimitive(serializer, TAG_LONG, key, value.value.toString())

            is IfwExtraValue.DoubleValue -> serializePrimitive(serializer, TAG_DOUBLE, key, value.value.toString())

            is IfwExtraValue.StringValue -> {
                serializer.startTag(null, TAG_STRING)
                key?.let { serializer.attribute(null, ATTR_NAME, it) }
                serializer.text(value.value)
                serializer.endTag(null, TAG_STRING)
            }

            is IfwExtraValue.BooleanArrayValue -> serializeArray(serializer, TAG_BOOLEAN_ARRAY, key, value.values) { it.toString() }

            is IfwExtraValue.IntArrayValue -> serializeArray(serializer, TAG_INT_ARRAY, key, value.values) { it.toString() }

            is IfwExtraValue.LongArrayValue -> serializeArray(serializer, TAG_LONG_ARRAY, key, value.values) { it.toString() }

            is IfwExtraValue.DoubleArrayValue -> serializeArray(serializer, TAG_DOUBLE_ARRAY, key, value.values) { it.toString() }

            is IfwExtraValue.StringArrayValue -> {
                serializer.startTag(null, TAG_STRING_ARRAY)
                key?.let { serializer.attribute(null, ATTR_NAME, it) }
                serializer.attribute(null, ATTR_NUM, value.values.size.toString())
                value.values.forEach { item ->
                    serializer.startTag(null, TAG_ITEM)
                    // Android encodes null entries in string-array as <item /> with no value attribute.
                    item?.let { serializer.attribute(null, ATTR_VALUE, it) }
                    serializer.endTag(null, TAG_ITEM)
                }
                serializer.endTag(null, TAG_STRING_ARRAY)
            }

            is IfwExtraValue.BundleValue -> {
                serializer.startTag(null, TAG_PBUNDLE_MAP)
                key?.let { serializer.attribute(null, ATTR_NAME, it) }
                serializeExtrasEntries(serializer, value.value)
                serializer.endTag(null, TAG_PBUNDLE_MAP)
            }
        }
    }
}

private fun serializePrimitive(serializer: XmlSerializer, tag: String, key: String?, value: String) {
    serializer.startTag(null, tag)
    key?.let { serializer.attribute(null, ATTR_NAME, it) }
    serializer.attribute(null, ATTR_VALUE, value)
    serializer.endTag(null, tag)
}

private inline fun <T> serializeArray(
    serializer: XmlSerializer,
    tag: String,
    key: String?,
    values: List<T>,
    format: (T) -> String,
) {
    serializer.startTag(null, tag)
    key?.let { serializer.attribute(null, ATTR_NAME, it) }
    serializer.attribute(null, ATTR_NUM, values.size.toString())
    values.forEach { item ->
        serializer.startTag(null, TAG_ITEM)
        serializer.attribute(null, ATTR_VALUE, format(item))
        serializer.endTag(null, TAG_ITEM)
    }
    serializer.endTag(null, tag)
}
