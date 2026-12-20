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

import com.merxury.blocker.core.model.autorule.AutoBlockRule
import com.merxury.blocker.core.model.data.normalizeGeneralRuleId
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.time.Instant

/** Encodes and decodes portable automatic blocking rule configurations (no local baselines). */
object AutoRuleExportCodec {
    const val CURRENT_SCHEMA_VERSION: Int = 1

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(rules: List<AutoBlockRule>, exportedAtEpochMillis: Long = System.currentTimeMillis()): String {
        val entries = rules
            .asSequence()
            .filter { it.isActive }
            .map {
                ExportedAutoRule(
                    ruleId = normalizeGeneralRuleId(it.ruleId),
                    blockComponents = it.blockComponents,
                    blockInit = it.blockInit,
                )
            }
            .filter { it.ruleId.isNotBlank() }
            .distinctBy { it.ruleId }
            .sortedBy { it.ruleId }
            .toList()
        val payload = AutoRuleExportPayload(
            schemaVersion = CURRENT_SCHEMA_VERSION,
            exportedAt = Instant.fromEpochMilliseconds(exportedAtEpochMillis).toString(),
            rules = entries,
        )
        return json.encodeToString(payload)
    }

    fun decode(raw: String, importedAtEpochMillis: Long = System.currentTimeMillis()): Result<List<AutoBlockRule>> = try {
        val payload = json.decodeFromString<AutoRuleExportPayload>(raw)
        if (payload.schemaVersion <= 0 || payload.schemaVersion > CURRENT_SCHEMA_VERSION) {
            Result.failure(IllegalArgumentException("Unsupported auto-rule schema version: ${payload.schemaVersion}"))
        } else {
            val merged = LinkedHashMap<String, AutoBlockRule>()
            for (entry in payload.rules) {
                val id = normalizeGeneralRuleId(entry.ruleId)
                if (id.isBlank() || (!entry.blockComponents && !entry.blockInit)) {
                    return Result.failure(IllegalArgumentException("Invalid auto-rule entry: ${entry.ruleId}"))
                }
                val existing = merged[id]
                merged[id] = AutoBlockRule(
                    ruleId = id,
                    blockComponents = (existing?.blockComponents == true) || entry.blockComponents,
                    blockInit = (existing?.blockInit == true) || entry.blockInit,
                    updatedAt = importedAtEpochMillis,
                )
            }
            Result.success(merged.values.toList())
        }
    } catch (e: SerializationException) {
        Result.failure(e)
    } catch (e: IllegalArgumentException) {
        Result.failure(e)
    }

    @Serializable
    private data class AutoRuleExportPayload(
        val schemaVersion: Int,
        val exportedAt: String = "",
        val rules: List<ExportedAutoRule>,
    )

    @Serializable
    private data class ExportedAutoRule(
        val ruleId: String,
        val blockComponents: Boolean = false,
        val blockInit: Boolean = false,
    )
}
