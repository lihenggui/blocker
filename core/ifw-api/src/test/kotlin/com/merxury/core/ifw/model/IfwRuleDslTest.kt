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

package com.merxury.core.ifw.model

import com.google.common.truth.Truth.assertThat
import com.merxury.core.ifw.xml.IfwXmlDeserializer
import com.merxury.core.ifw.xml.IfwXmlSerializer
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class IfwRuleDslTest {

    @Test
    fun givenDslBuiltRules_whenRoundTrippingXml_thenMatchesEquivalentModel() {
        val rules = ifwRules {
            activity {
                componentFilter("com.example/.MainActivity")
            }
            broadcast(log = true) {
                intentFilter(IfwIntentFilter(actions = listOf("android.intent.action.BOOT_COMPLETED")))
                and {
                    actionEquals("android.intent.action.BOOT_COMPLETED")
                    not(IfwFilter.Sender(SenderType.SYSTEM))
                }
            }
            service {
                componentFilter("com.example/.WorkerService")
                or {
                    senderPackage("com.peer.a")
                    senderPermission("android.permission.INTERNET")
                }
            }
        }

        val xml = IfwXmlSerializer().serialize(rules)
        val parsed = IfwXmlDeserializer().deserialize(xml)

        assertThat(parsed).isEqualTo(rules)
        assertThat(rules.validate()).isEmpty()
    }
}
