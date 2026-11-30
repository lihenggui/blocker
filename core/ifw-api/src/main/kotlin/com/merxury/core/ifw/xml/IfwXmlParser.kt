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

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader

private val parserFactory = ThreadLocal.withInitial {
    XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
}

/** Creates a fresh namespace-aware [XmlPullParser] backed by a per-thread cached factory. */
internal fun newIfwPullParser(xml: String): XmlPullParser = requireNotNull(parserFactory.get())
    .newPullParser()
    .apply { setInput(StringReader(xml)) }
