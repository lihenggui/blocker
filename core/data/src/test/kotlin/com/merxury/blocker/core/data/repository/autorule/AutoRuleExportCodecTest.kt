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

package com.merxury.blocker.core.data.repository.autorule

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.autorule.AutoBlockRule
import org.junit.Test

class AutoRuleExportCodecTest {
    @Test
    fun givenActiveAndInactiveRules_whenEncodedAndDecoded_thenOnlyNormalizedActiveRulesRoundTrip() {
        val input = listOf(
            AutoBlockRule("com.bytedance.pangle", blockComponents = true, blockInit = true, updatedAt = 10L),
            AutoBlockRule("46", blockComponents = true, blockInit = false, updatedAt = 20L),
            AutoBlockRule("com.inactive.sdk", blockComponents = false, blockInit = false, updatedAt = 30L),
        )

        val encoded = AutoRuleExportCodec.encode(input, exportedAtEpochMillis = 1_700_000_000_000L)
        val decoded = AutoRuleExportCodec.decode(encoded, importedAtEpochMillis = 500L)

        assertThat(decoded.isSuccess).isTrue()
        assertThat(decoded.getOrThrow()).containsExactly(
            AutoBlockRule("com.bytedance.pangle", blockComponents = true, blockInit = true, updatedAt = 500L),
            AutoBlockRule("rule-46", blockComponents = true, blockInit = false, updatedAt = 500L),
        )
    }

    @Test
    fun givenUnsupportedSchemaVersion_whenDecoded_thenReturnsFailure() {
        val raw = """{"schemaVersion": 99, "rules": []}"""
        val decoded = AutoRuleExportCodec.decode(raw)
        assertThat(decoded.isFailure).isTrue()
    }

    @Test
    fun givenMalformedJson_whenDecoded_thenReturnsFailure() {
        val decoded = AutoRuleExportCodec.decode("{not-json")
        assertThat(decoded.isFailure).isTrue()
    }

    @Test
    fun givenMissingRulesField_whenDecoded_thenReturnsFailure() {
        val decoded = AutoRuleExportCodec.decode("""{"schemaVersion": 1}""")
        assertThat(decoded.isFailure).isTrue()
    }

    @Test
    fun givenEntryWithBothFlagsFalse_whenDecoded_thenReturnsFailure() {
        val raw = """{"schemaVersion": 1, "rules": [{"ruleId": "com.example.sdk", "blockComponents": false, "blockInit": false}]}"""
        val decoded = AutoRuleExportCodec.decode(raw)
        assertThat(decoded.isFailure).isTrue()
    }
}
