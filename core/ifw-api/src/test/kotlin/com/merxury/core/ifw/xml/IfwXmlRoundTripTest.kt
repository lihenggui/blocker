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

import android.os.PersistableBundle
import android.util.Xml
import com.merxury.core.ifw.model.IfwComponentType
import com.merxury.core.ifw.model.IfwExtraValue
import com.merxury.core.ifw.model.IfwFilter
import com.merxury.core.ifw.model.IfwIntentExtras
import com.merxury.core.ifw.model.IfwIntentFilter
import com.merxury.core.ifw.model.IfwMimeTypeEntry
import com.merxury.core.ifw.model.IfwMimeTypeKind
import com.merxury.core.ifw.model.IfwPatternMatcher
import com.merxury.core.ifw.model.IfwPatternMatcherType
import com.merxury.core.ifw.model.IfwRule
import com.merxury.core.ifw.model.IfwRules
import com.merxury.core.ifw.model.IfwUriRelativeFilter
import com.merxury.core.ifw.model.IfwUriRelativeFilterGroup
import com.merxury.core.ifw.model.SenderType
import com.merxury.core.ifw.model.StringMatcher
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlSerializer
import java.io.StringReader
import java.io.StringWriter
import kotlin.test.assertEquals

/**
 * Verifies that serialize → deserialize produces the original domain model.
 */
@RunWith(RobolectricTestRunner::class)
class IfwXmlRoundTripTest {

    private lateinit var serializer: IfwXmlSerializer
    private lateinit var deserializer: IfwXmlDeserializer

    @Before
    fun setUp() {
        serializer = IfwXmlSerializer()
        deserializer = IfwXmlDeserializer()
    }

    private fun roundTrip(rules: IfwRules): IfwRules {
        val xml = serializer.serialize(rules)
        return deserializer.deserialize(xml)
    }

    @Test
    fun givenEmptyRules_whenRoundTripping_thenProducesEqualResult() {
        val original = IfwRules.empty()
        val result = roundTrip(original)
        assertEquals(original, result)
    }

    @Test
    fun givenComponentFilters_whenRoundTripping_thenProducesEqualResult() {
        val original = IfwRules(
            listOf(
                IfwRule(
                    componentType = IfwComponentType.ACTIVITY,
                    filters = listOf(IfwFilter.ComponentFilter("com.example/com.example.Main")),
                ),
                IfwRule(
                    componentType = IfwComponentType.BROADCAST,
                    filters = listOf(
                        IfwFilter.ComponentFilter("com.example/com.example.R1"),
                        IfwFilter.ComponentFilter("com.example/com.example.R2"),
                    ),
                ),
                IfwRule(
                    componentType = IfwComponentType.SERVICE,
                    filters = listOf(IfwFilter.ComponentFilter("com.example/com.example.S1")),
                ),
            ),
        )
        assertEquals(original, roundTrip(original))
    }

    @Test
    fun givenAllStringMatcherModes_whenRoundTripping_thenProducesEqualResult() {
        val original = IfwRules(
            listOf(
                IfwRule(
                    componentType = IfwComponentType.BROADCAST,
                    filters = listOf(
                        IfwFilter.Action(StringMatcher.Equals("a")),
                        IfwFilter.Action(StringMatcher.StartsWith("b")),
                        IfwFilter.Action(StringMatcher.Contains("c")),
                        IfwFilter.Action(StringMatcher.Pattern("d")),
                        IfwFilter.Action(StringMatcher.Regex("e")),
                        IfwFilter.Data(StringMatcher.IsNull(true)),
                        IfwFilter.Action(StringMatcher.Exists),
                    ),
                ),
            ),
        )
        assertEquals(original, roundTrip(original))
    }

    @Test
    fun givenAllStringFilterTypes_whenRoundTripping_thenProducesEqualResult() {
        val eq = StringMatcher.Equals("test")
        val original = IfwRules(
            listOf(
                IfwRule(
                    componentType = IfwComponentType.BROADCAST,
                    filters = listOf(
                        IfwFilter.Action(eq),
                        IfwFilter.Component(eq),
                        IfwFilter.ComponentName(eq),
                        IfwFilter.ComponentPackage(eq),
                        IfwFilter.Data(eq),
                        IfwFilter.Host(eq),
                        IfwFilter.MimeType(eq),
                        IfwFilter.Scheme(eq),
                        IfwFilter.SchemeSpecificPart(eq),
                        IfwFilter.Path(eq),
                    ),
                ),
            ),
        )
        assertEquals(original, roundTrip(original))
    }

    @Test
    fun givenNonStringFilters_whenRoundTripping_thenProducesEqualResult() {
        val original = IfwRules(
            listOf(
                IfwRule(
                    componentType = IfwComponentType.BROADCAST,
                    filters = listOf(
                        IfwFilter.Category("android.intent.category.DEFAULT"),
                        IfwFilter.Port(equals = 443),
                        IfwFilter.Port(min = 1, max = 1024),
                        IfwFilter.Sender(SenderType.SYSTEM),
                        IfwFilter.Sender(SenderType.SIGNATURE),
                        IfwFilter.Sender(SenderType.SYSTEM_OR_SIGNATURE),
                        IfwFilter.Sender(SenderType.USER_ID),
                        IfwFilter.SenderPackage("com.android.systemui"),
                        IfwFilter.SenderPermission("android.permission.INTERNET"),
                    ),
                ),
            ),
        )
        assertEquals(original, roundTrip(original))
    }

    @Test
    fun givenCompositeFilters_whenRoundTripping_thenProducesEqualResult() {
        val original = IfwRules(
            listOf(
                IfwRule(
                    componentType = IfwComponentType.BROADCAST,
                    log = true,
                    filters = listOf(
                        IfwFilter.And(
                            listOf(
                                IfwFilter.Action(StringMatcher.Equals("android.intent.action.BOOT_COMPLETED")),
                                IfwFilter.Or(
                                    listOf(
                                        IfwFilter.Sender(SenderType.SYSTEM),
                                        IfwFilter.Not(
                                            IfwFilter.SenderPackage("com.evil.app"),
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(original, roundTrip(original))
    }

    @Test
    fun givenIntentFilterSelectors_whenRoundTripping_thenProducesEqualResult() {
        val original = IfwRules(
            listOf(
                IfwRule(
                    componentType = IfwComponentType.BROADCAST,
                    intentFilters = listOf(
                        IfwIntentFilter(
                            actions = listOf("android.intent.action.VIEW"),
                            categories = listOf("android.intent.category.DEFAULT"),
                            dataTypes = listOf(
                                IfwMimeTypeEntry("image/*", IfwMimeTypeKind.STATIC),
                                IfwMimeTypeEntry("text/plain", IfwMimeTypeKind.DYNAMIC),
                            ),
                            schemes = listOf("content"),
                            schemeSpecificParts = listOf(
                                IfwPatternMatcher("id:", IfwPatternMatcherType.PREFIX),
                            ),
                            authorities = listOf(),
                            paths = listOf(
                                IfwPatternMatcher("/items", IfwPatternMatcherType.LITERAL),
                            ),
                            uriRelativeFilterGroups = listOf(
                                IfwUriRelativeFilterGroup(
                                    action = IfwUriRelativeFilterGroup.ACTION_ALLOW,
                                    filters = listOf(
                                        IfwUriRelativeFilter(
                                            uriPart = IfwUriRelativeFilter.PART_PATH,
                                            patternType = IfwPatternMatcherType.PREFIX,
                                            filter = "/items/",
                                        ),
                                        IfwUriRelativeFilter(
                                            uriPart = IfwUriRelativeFilter.PART_QUERY,
                                            patternType = IfwPatternMatcherType.LITERAL,
                                            filter = "k=v",
                                        ),
                                    ),
                                ),
                            ),
                            extras = IfwIntentExtras(
                                mapOf(
                                    "nullVal" to IfwExtraValue.Null,
                                    "boolVal" to IfwExtraValue.BooleanValue(true),
                                    "intVal" to IfwExtraValue.IntValue(7),
                                    "longVal" to IfwExtraValue.LongValue(9_000_000_000L),
                                    "doubleVal" to IfwExtraValue.DoubleValue(3.5),
                                    "mode" to IfwExtraValue.StringValue("strict"),
                                    "bools" to IfwExtraValue.BooleanArrayValue(listOf(true, false)),
                                    "ints" to IfwExtraValue.IntArrayValue(listOf(1, 2)),
                                    "longs" to IfwExtraValue.LongArrayValue(listOf(3L, 4L)),
                                    "doubles" to IfwExtraValue.DoubleArrayValue(listOf(1.25, 2.5)),
                                    "tags" to IfwExtraValue.StringArrayValue(listOf("a", null, "b")),
                                    "nested" to IfwExtraValue.BundleValue(
                                        IfwIntentExtras(mapOf("inner" to IfwExtraValue.StringValue("ok"))),
                                    ),
                                ),
                            ),
                        ),
                    ),
                    filters = listOf(IfwFilter.SenderPackage("com.example.sender")),
                ),
            ),
        )

        assertEquals(original, roundTrip(original))
    }

    @Test
    fun givenBlockFalseAndLogTrue_whenRoundTripping_thenProducesEqualResult() {
        val original = IfwRules(
            listOf(
                IfwRule(
                    componentType = IfwComponentType.SERVICE,
                    block = false,
                    log = true,
                    filters = listOf(IfwFilter.ComponentFilter("a/b")),
                ),
            ),
        )
        assertEquals(original, roundTrip(original))
    }

    @Test
    fun givenComponentFilterOnlyXml_whenDeserializing_thenParsesAllComponentFiltersCorrectly() {
        val legacyXml = """
            <rules>
               <activity block="true" log="false">
                  <component-filter name="com.example/com.example.MainActivity" />
               </activity>
               <broadcast block="true" log="false">
                  <component-filter name="com.example/com.example.AlarmReceiver" />
                  <component-filter name="com.example/com.example.BootReceiver" />
               </broadcast>
               <service block="true" log="false">
                  <component-filter name="com.example/com.example.DaemonService" />
               </service>
            </rules>
        """.trimIndent()
        val result = deserializer.deserialize(legacyXml)
        assertEquals(3, result.rules.size)
        assertEquals(
            setOf("com.example/com.example.MainActivity"),
            result.componentFiltersFor(IfwComponentType.ACTIVITY),
        )
        assertEquals(
            setOf("com.example/com.example.AlarmReceiver", "com.example/com.example.BootReceiver"),
            result.componentFiltersFor(IfwComponentType.BROADCAST),
        )
        assertEquals(
            setOf("com.example/com.example.DaemonService"),
            result.componentFiltersFor(IfwComponentType.SERVICE),
        )
    }

    @Test
    fun givenHandWrittenConditionalFile_whenRoundTripping_thenNothingIsLost() {
        val xml = """
            <rules>
              <activity block="true" log="false">
                <intent-filter>
                  <action name="android.intent.action.VIEW" />
                  <scheme name="https" />
                </intent-filter>
                <component-filter name="com.example/com.example.ViewActivity" />
              </activity>
              <broadcast block="true" log="true">
                <and>
                  <action equals="android.intent.action.BOOT_COMPLETED" />
                  <not>
                    <sender type="system" />
                  </not>
                </and>
                <sender-package name="com.example.sender" />
                <component-filter name="com.example/com.example.Boot" />
              </broadcast>
              <service block="false" log="false">
                <sender-permission name="android.permission.BIND_JOB_SERVICE" />
                <component-filter name="com.example/com.example.Job" />
              </service>
            </rules>
        """.trimIndent()
        val parsed = deserializer.deserialize(xml)

        assertEquals(parsed, roundTrip(parsed))
        assertEquals(3, parsed.rules.size)
        assertEquals(listOf("android.intent.action.VIEW"), parsed.rules[0].intentFilters.single().actions)
        assertEquals(listOf("https"), parsed.rules[0].intentFilters.single().schemes)
        assertEquals(3, parsed.rules[1].filters.size)
        assertEquals(false, parsed.rules[2].block)
        assertEquals(
            setOf("com.example/com.example.Boot"),
            roundTrip(parsed).componentFiltersFor(IfwComponentType.BROADCAST),
        )
    }

    @Test
    fun givenPlatformPersistableBundleXml_whenRoundTripping_thenMatchesFrameworkFormat() {
        val bundle = PersistableBundle().apply {
            putString(null, "anon")
            putString("str", "hello")
            putInt("num", 42)
            putLong("big", 123_456_789_012L)
            putDouble("ratio", 0.75)
            putBoolean("enabled", true)
            putIntArray("ints", intArrayOf(1, 2, 3))
            putStringArray("strs", arrayOf("x", "y"))
            putPersistableBundle("child", PersistableBundle().apply { putString("k", "v") })
        }
        val extrasWriter = StringWriter()
        Xml.newSerializer().apply {
            setOutput(extrasWriter)
            startTag(null, "extras")
            PersistableBundle::class.java
                .getMethod("saveToXml", XmlSerializer::class.java)
                .invoke(bundle, this)
            endTag(null, "extras")
            flush()
        }
        val ruleXml = """<rules><broadcast block="true" log="false"><intent-filter><action name="a" />$extrasWriter</intent-filter></broadcast></rules>"""

        val parsed = deserializer.deserialize(ruleXml)
        val reserialized = serializer.serialize(parsed)
        assertEquals(parsed, deserializer.deserialize(reserialized))

        val restored = restorePlatformBundle(reserialized)
        assertEquals("anon", restored.getString(null))
        assertEquals("hello", restored.getString("str"))
        assertEquals(42, restored.getInt("num"))
        assertEquals(123_456_789_012L, restored.getLong("big"))
        assertEquals(0.75, restored.getDouble("ratio"))
        assertEquals(true, restored.getBoolean("enabled"))
        assertEquals(listOf(1, 2, 3), restored.getIntArray("ints")?.toList())
        assertEquals(listOf("x", "y"), restored.getStringArray("strs")?.toList())
        assertEquals("v", restored.getPersistableBundle("child")?.getString("k"))

        // Also verify null string-array entries serialize in the exact <item /> form Android reads.
        val withNullItem = """
            <rules><broadcast block="true" log="false"><intent-filter>
              <action name="a" />
              <extras><string-array name="s" num="3"><item value="x" /><item /><item value="y" /></string-array></extras>
            </intent-filter></broadcast></rules>
        """.trimIndent()
        val rewrittenNullItem = serializer.serialize(deserializer.deserialize(withNullItem))
        assertEquals(listOf("x", null, "y"), restorePlatformBundle(rewrittenNullItem).getStringArray("s")?.toList())
    }

    private fun restorePlatformBundle(ruleXml: String): PersistableBundle {
        val parser = Xml.newPullParser().apply { setInput(StringReader(ruleXml)) }
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "extras") break
        }
        return PersistableBundle::class.java
            .getMethod("restoreFromXml", XmlPullParser::class.java)
            .invoke(null, parser) as PersistableBundle
    }
}
