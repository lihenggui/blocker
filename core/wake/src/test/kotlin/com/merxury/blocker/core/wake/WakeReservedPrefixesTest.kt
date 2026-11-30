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

package com.merxury.blocker.core.wake

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.ifw.IfwResult
import com.merxury.core.ifw.IfwFileSystem
import com.merxury.core.ifw.IntentFirewallStore
import com.merxury.core.ifw.xml.IfwXmlDeserializer
import com.merxury.core.ifw.xml.IfwXmlSerializer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WakeReservedPrefixesTest {

    @Test
    fun givenWakeReservedPrefixes_whenListingOrOpeningThroughIfwStore_thenWakeFilesAreExcluded() = runTest {
        val files = linkedMapOf(
            "com.example" to "<rules />",
            "blocker-managed-wake" to "<rules />",
            "blocker-user-wake" to "<rules />",
            "blocker-wake-capability-probe" to "<rules />",
            "blocker-managed-wake-com.merxury.blocker.debug" to "<rules />",
        )
        val fileSystem = object : IfwFileSystem {
            override suspend fun readRules(packageName: String): String? = files[packageName]
            override suspend fun writeRules(packageName: String, content: String) {
                files[packageName] = content
            }

            override suspend fun deleteRules(packageName: String): Boolean = files.remove(packageName) != null
            override suspend fun listRuleFiles(): List<String> = files.keys.toList()
        }
        val store = IntentFirewallStore(
            fileSystem = fileSystem,
            serializer = IfwXmlSerializer(),
            deserializer = IfwXmlDeserializer(),
            appPackageName = "com.merxury.blocker.test",
            reservedFilePrefixes = WAKE_MANAGED_FILE_PREFIXES,
        )

        assertThat(store.ruleFileNames()).isEqualTo(IfwResult.Success(listOf("com.example")))
        assertThat(store.isRuleFileName("com.example")).isTrue()
        WakeRuleFileKind.entries.forEach { kind ->
            val fileName = wakeRuleFileName("com.merxury.blocker.debug", kind)
            assertThat(store.isRuleFileName(fileName)).isFalse()
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { store.rules(fileName) }
            }
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { store.clear(fileName) }
            }
        }
    }
}
