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

package com.merxury.blocker.core.model.sdk

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.junit.Assert.assertThrows
import org.junit.Test

class SdkRuleTest {
    @Test
    fun givenSdkRuleWithCapabilities_whenRoundTrippingJson_thenPreservesKindsAndMarkers() {
        val raw = """
            {
              "id": "example.ads",
              "name": "Example Ads",
              "category": "ads",
              "variants": {"main": {"allOf": ["class:example.sdk.Core"]}},
              "capabilities": [
                {"kind": "ads", "allOf": ["class:example.sdk.Banner"]},
                {"kind": "tracking", "allOf": ["class:example.sdk.Tracker", "class:example.sdk.Session"]}
              ]
            }
        """.trimIndent()

        val decoded = Json.decodeFromString<SdkRule>(raw)

        assertThat(decoded.capabilities).containsExactly(
            SdkCapabilityCondition(SdkCapabilityKind.ADS, listOf("class:example.sdk.Banner")),
            SdkCapabilityCondition(SdkCapabilityKind.TRACKING, listOf("class:example.sdk.Tracker", "class:example.sdk.Session")),
        ).inOrder()
        assertThat(Json.decodeFromString<SdkRule>(Json.encodeToString(decoded))).isEqualTo(decoded)
    }

    @Test
    fun givenSdkRuleWithoutCapabilities_whenDecoded_thenDefaultsToEmptyList() {
        val raw = """{"id":"example.core","name":"Core","category":"analytics","variants":{"main":{"allOf":["class:example.sdk.Core"]}}}"""

        val decoded = Json.decodeFromString<SdkRule>(raw)

        assertThat(decoded.capabilities).isEmpty()
    }

    @Test
    fun givenUnknownCapabilityKind_whenDecoded_thenThrowsSerializationException() {
        val raw = """{"kind":"location","allOf":["class:example.sdk.Geo"]}"""

        assertThrows(SerializationException::class.java) {
            Json.decodeFromString<SdkCapabilityCondition>(raw)
        }
    }
}
