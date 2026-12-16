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

import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.core.ifw.xml.IfwXmlConstants.ATTR_BLOCK
import com.merxury.core.ifw.xml.IfwXmlConstants.ATTR_NAME
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_ACTION
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_COMPONENT_FILTER
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_INTENT_FILTER
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_RULES
import com.merxury.core.ifw.xml.IfwXmlConstants.TAG_SERVICE
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

data class ServiceBlockSelectors(val components: Set<ComponentId>, val actions: Set<String>)

/**
 * Collects service selectors that a whole-file restore could block, including those in rules
 * with conditions that cannot be evaluated during restore.
 * Checks that [xml] is a complete, well-formed XML document whose root element is `<rules>`, the
 * element Android's Intent Firewall reads a rule file from, without requiring that
 * [IfwXmlDeserializer] can express every filter in it. For a file written as it is, such as a
 * user's own rule file, whose filters Android may accept even where Blocker's model cannot.
 *
 * @throws IfwXmlParseException if [xml] is not well-formed, ends early, or has another root element
 */
fun readServiceBlocks(xml: String): ServiceBlockSelectors {
    val components = mutableSetOf<ComponentId>()
    val actions = mutableSetOf<String>()
    var blocking = false
    var intent = false
    val parser = newIfwPullParser(xml)
    var root: String? = null
    try {
        var event = parser.next()
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                if (parser.depth == 1) {
                    if (root != null) {
                        throw IfwXmlParseException("Unexpected element <${parser.name}> after <$root> at line ${parser.lineNumber}")
                    }
                    root = parser.name
                } else if (parser.depth == 2) {
                    blocking = parser.name == TAG_SERVICE && parser.getAttributeValue(null, ATTR_BLOCK).toBoolean()
                } else if (blocking && parser.depth == 3) {
                    intent = parser.name == TAG_INTENT_FILTER
                    if (parser.name == TAG_COMPONENT_FILTER) {
                        parser.getAttributeValue(null, ATTR_NAME)?.let(ComponentId::unflatten)?.let(components::add)
                    }
                } else if (blocking && intent && parser.depth == 4 && parser.name == TAG_ACTION) {
                    parser.getAttributeValue(null, ATTR_NAME)?.let(actions::add)
                }
            }
            event = parser.next()
        }
    } catch (e: XmlPullParserException) {
        throw IfwXmlParseException("Not well-formed at line ${parser.lineNumber}: ${e.message}", e)
    }
    if (parser.depth != 0) throw IfwXmlParseException("Unexpected end of document at line ${parser.lineNumber}")
    if (root != TAG_RULES) throw IfwXmlParseException("The root element is <$root>, not <$TAG_RULES>")
    return ServiceBlockSelectors(components, actions)
}
