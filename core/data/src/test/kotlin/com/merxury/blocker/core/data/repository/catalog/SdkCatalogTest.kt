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

package com.merxury.blocker.core.data.repository.catalog

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.preference.RuleServerProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest

class SdkCatalogTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private val requests = mutableListOf<String>()
    private val provider = RuleServerProvider.GITHUB
    private var payload = """{"rules":[]}""".encodeToByteArray()
    private var sequence = 4
    private var format = 1
    private var cancel = false
    private var oversize = false

    private fun digest() = MessageDigest.getInstance("SHA-256").digest(payload).toHexString()

    private fun catalog() = SdkCatalog(temporary.root) { url, consume ->
        if (cancel) throw CancellationException("Cancelled")
        requests.add(url)
        val body = if (url.endsWith("manifest.json")) {
            """{"format":$format,"sequence":$sequence,"size":${payload.size},"sha256":"${digest()}"}""".encodeToByteArray()
        } else {
            assertThat(url).endsWith("/sdk-v1/rules/${digest()}.json")
            payload
        }
        consume(body.inputStream(), if (oversize) Long.MAX_VALUE else body.size.toLong())
    }

    @Test
    fun givenInstalledSnapshot_whenMirrorRollsBackOrReusesASequence_thenRetainsStaleInventory() = runTest {
        val store = catalog()
        assertThat(store.refresh(provider)).isNull()
        val before = checkNotNull(store.current())
        assertThat(before.fresh).isTrue()
        requests.clear()
        assertThat(store.refresh(provider)).isNull()
        assertThat(requests).hasSize(1)
        assertThat(requests.single()).startsWith("https://raw.githubusercontent.com/lihenggui/blocker-catalog/sdk-v1/")
        sequence--
        assertThat(store.refresh(RuleServerProvider.GITLAB)?.reason).isEqualTo(CatalogUpdateResult.Reason.INVALID_DATA)
        assertThat(store.current()).isEqualTo(before.copy(fresh = false))
        sequence++
        payload += byteArrayOf(32)
        assertThat(catalog().refresh(provider)?.reason).isEqualTo(CatalogUpdateResult.Reason.INVALID_DATA)
        assertThat(catalog().current()?.digest).isEqualTo(before.digest)
    }

    @Test
    fun givenMalformedUpdate_whenValidating_thenBadBytesNeverReplaceTheWorkingSnapshot() = runTest {
        val store = catalog()
        assertThat(store.refresh(provider)).isNull()
        val digest = digest()
        sequence++
        format++
        assertThat(store.refresh(provider)?.reason).isEqualTo(CatalogUpdateResult.Reason.INVALID_DATA)
        format--
        oversize = true
        assertThat(store.refresh(provider)?.reason).isEqualTo(CatalogUpdateResult.Reason.INVALID_DATA)
        oversize = false
        for (malformed in listOf(byteArrayOf(-1), """{"rules":[],"run":"command"}""".encodeToByteArray())) {
            payload = malformed
            assertThat(store.refresh(provider)?.reason).isEqualTo(CatalogUpdateResult.Reason.INVALID_DATA)
            assertThat(catalog().current()?.digest).isEqualTo(digest)
        }
    }

    @Test
    fun givenBrokenLocalPayload_whenRefreshing_thenEnforcesKnownSequenceAndRepairsFromVerifiedBytes() = runTest {
        assertThat(catalog().refresh(provider)).isNull()
        temporary.root.resolve("sdk-catalog-v1").appendBytes(byteArrayOf(1))
        val restarted = catalog()
        assertThat(restarted.current()).isNull()
        sequence--
        assertThat(restarted.refresh(provider)?.reason).isEqualTo(CatalogUpdateResult.Reason.INVALID_DATA)
        sequence++
        assertThat(restarted.refresh(provider)).isNull()
        assertThat(catalog().current()?.sequence).isEqualTo(4L)
    }

    @Test
    fun givenCancelledRefresh_whenAlreadyInstalled_thenPropagatesWithoutMutatingFreshness() = runTest {
        val store = catalog()
        assertThat(store.refresh(provider)).isNull()
        val before = store.current()
        cancel = true
        val failed = runCatching { store.refresh(provider) }
        assertThat(failed.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        assertThat(store.current()).isSameInstanceAs(before)
    }
}
