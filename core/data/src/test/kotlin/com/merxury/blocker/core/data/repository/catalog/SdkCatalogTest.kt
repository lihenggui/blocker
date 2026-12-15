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
import com.merxury.blocker.core.model.sdk.SdkCapabilityKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.security.MessageDigest
import kotlin.coroutines.EmptyCoroutineContext

class SdkCatalogTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private val requests = mutableListOf<String>()
    private val provider = RuleServerProvider.GITHUB
    private var payload = """{"rules":[]}""".encodeToByteArray()
    private var sequence = 4
    private var format = 3
    private var cancel = false
    private var oversize = false
    private var streamBody: ((ByteArray) -> InputStream)? = null

    private fun digest() = MessageDigest.getInstance("SHA-256").digest(payload).toHexString()

    private fun catalog(heapBytes: Long = Runtime.getRuntime().maxMemory()) = SdkCatalog(temporary.root, { heapBytes }) { url, consume ->
        if (cancel) throw CancellationException("Cancelled")
        requests.add(url)
        val body = if (url.endsWith("manifest.json")) {
            """{"format":$format,"sequence":$sequence,"size":${payload.size},"sha256":"${digest()}"}""".encodeToByteArray()
        } else {
            assertThat(url).endsWith("/sdk-v3/rules/${digest()}.json")
            streamBody?.let { stream ->
                stream(payload).use { consume(it, -1L) }
                return@SdkCatalog
            }
            payload
        }
        consume(body.inputStream(), if (oversize) Long.MAX_VALUE else body.size.toLong())
    }

    private fun writeLegacyCache(legacyFormat: Int, legacySequence: Long, body: ByteArray = payload) {
        val digest = MessageDigest.getInstance("SHA-256").digest(body).toHexString()
        val header = """{"format":$legacyFormat,"sequence":$legacySequence,"size":${body.size},"sha256":"$digest"}""".encodeToByteArray()
        DataOutputStream(temporary.root.resolve("sdk-catalog-v$legacyFormat").outputStream()).use {
            it.writeInt(header.size)
            it.write(header)
            it.write(body)
        }
    }

    @Test
    fun givenOfflineLegacyCache_whenUpdating_thenUsesIndependentSequenceAndRejectsOlderFormats() = runTest {
        writeLegacyCache(legacyFormat = 1, legacySequence = 52)
        val store = catalog()
        val offline = checkNotNull(store.current())
        assertThat(offline.sequence).isEqualTo(52L)
        assertThat(offline.recognitionRevision).isNull()
        assertThat(store.refresh(provider)).isNull()
        assertThat(store.current()?.sequence).isEqualTo(sequence.toLong())
        assertThat(store.current()?.recognitionRevision).isEqualTo("sdk-scanner/3:$sequence:${digest()}")
        for (olderFormat in listOf(1, 2)) {
            format = olderFormat
            sequence = 53
            assertThat(store.refresh(provider)?.reason).isEqualTo(CatalogUpdateResult.Reason.INVALID_DATA)
            assertThat(catalog().current()?.sequence).isEqualTo(4L)
        }
    }

    @Test
    fun givenOfflineV2AndV1Caches_whenOpeningWithoutV3_thenPrefersV2AndMigratesToV3() = runTest {
        val v1Body = """{"rules":[{"id":"v1.sdk","name":"V1","category":"analytics","variants":{"main":{"allOf":["class:v1.Sdk"]}}}]}""".encodeToByteArray()
        val v2Body = checkNotNull(javaClass.getResourceAsStream("/sdk/v2/rules.json")).use { it.readBytes() }
        writeLegacyCache(legacyFormat = 1, legacySequence = 90, body = v1Body)
        writeLegacyCache(legacyFormat = 2, legacySequence = 42, body = v2Body)

        val store = catalog()
        val offline = checkNotNull(store.current())
        assertThat(offline.sequence).isEqualTo(42L)
        assertThat(offline.fresh).isFalse()
        assertThat(offline.recognitionRevision).isNull()
        assertThat(offline.index.rules.single().id).isEqualTo("example.metrics")
        assertThat(offline.index.rules.single().capabilities).isEmpty()

        payload = checkNotNull(javaClass.getResourceAsStream("/sdk/v3/rules.json")).use { it.readBytes() }
        sequence = 1
        assertThat(store.refresh(provider)).isNull()
        val migrated = checkNotNull(store.current())
        assertThat(migrated.sequence).isEqualTo(1L)
        assertThat(migrated.fresh).isTrue()
        assertThat(migrated.recognitionRevision).isEqualTo("sdk-scanner/3:1:${digest()}")
        assertThat(migrated.index.rules.single().capabilities.map { it.kind })
            .containsExactly(SdkCapabilityKind.ADS, SdkCapabilityKind.TRACKING)
        assertThat(catalog().current()?.sequence).isEqualTo(1L)
    }

    @Test
    fun givenCapabilityInjectionInLegacyCaches_whenOpeningOffline_thenRejectsAndRecoversOnV3Refresh() = runTest {
        val injectedNonEmpty = """
            {"rules":[{"id":"sdk.one","name":"One","category":"ads","variants":{"main":{"allOf":["class:one.Core"]}},
              "capabilities":[{"kind":"ads","allOf":["class:one.Ad"]}]}]}
        """.trimIndent().encodeToByteArray()
        val injectedEmpty = """
            {"rules":[{"id":"sdk.one","name":"One","category":"ads","variants":{"main":{"allOf":["class:one.Core"]}},
              "capabilities":[]}]}
        """.trimIndent().encodeToByteArray()

        for (legacyFormat in listOf(1, 2)) {
            for (injected in listOf(injectedNonEmpty, injectedEmpty)) {
                temporary.root.listFiles()?.forEach { it.delete() }
                writeLegacyCache(legacyFormat = legacyFormat, legacySequence = 10, body = injected)
                val store = catalog()
                assertThat(store.current()).isNull()
                assertThat(store.refresh(provider)).isNull()
                assertThat(store.current()?.sequence).isEqualTo(sequence.toLong())
            }
        }
    }

    @Test
    fun givenOfflineV2Cache_whenV3RefreshFails_thenRetainsVerifiedV2Snapshot() = runTest {
        val v2Body = checkNotNull(javaClass.getResourceAsStream("/sdk/v2/rules.json")).use { it.readBytes() }
        writeLegacyCache(legacyFormat = 2, legacySequence = 12, body = v2Body)
        val store = catalog()
        val baseline = checkNotNull(store.current())
        assertThat(baseline.sequence).isEqualTo(12L)

        // Invalid capabilities in v3 update (non-class marker, duplicate condition, shared owner).
        val invalidV3Payloads = listOf(
            """{"rules":[{"id":"a","name":"A","category":"ads","variants":{"v":{"allOf":["class:a.Core"]}},"capabilities":[{"kind":"ads","allOf":["method:La/Ad;->show()V"]}]}]}""",
            """{"rules":[{"id":"a","name":"A","category":"ads","variants":{"v":{"allOf":["class:a.Core"]}},"capabilities":[{"kind":"ads","allOf":["class:a.Ad"]},{"kind":"ads","allOf":["class:a.Ad"]}]}]}""",
            """{"rules":[{"id":"a","name":"A","category":"ads","variants":{"v":{"allOf":["class:a.Core"]}},"capabilities":[{"kind":"ads","allOf":["class:b.Core"]}]},{"id":"b","name":"B","category":"ads","variants":{"v":{"allOf":["class:b.Core"]}}}]}""",
        )
        for (raw in invalidV3Payloads) {
            payload = raw.encodeToByteArray()
            assertThat(store.refresh(provider)?.reason).isEqualTo(CatalogUpdateResult.Reason.INVALID_DATA)
            assertThat(store.current()).isEqualTo(baseline.copy(fresh = false))
            assertThat(temporary.root.resolve("sdk-catalog-v3").exists()).isFalse()
            assertThat(catalog().current()?.sequence).isEqualTo(12L)
        }
    }

    @Test
    fun givenInstalledV3Snapshot_whenUpdateHasBadCapabilities_thenRetainsLastGoodSnapshotStale() = runTest {
        payload = checkNotNull(javaClass.getResourceAsStream("/sdk/v3/rules.json")).use { it.readBytes() }
        val store = catalog()
        assertThat(store.refresh(provider)).isNull()
        val good = checkNotNull(store.current())
        assertThat(good.fresh).isTrue()

        sequence++
        payload = """{"rules":[{"id":"a","name":"A","category":"ads","variants":{"v":{"allOf":["class:a.Core"]}},"capabilities":[{"kind":"unknown","allOf":["class:a.Ad"]}]}]}""".encodeToByteArray()
        assertThat(store.refresh(provider)?.reason).isEqualTo(CatalogUpdateResult.Reason.INVALID_DATA)
        assertThat(store.current()).isEqualTo(good.copy(fresh = false))
        assertThat(store.current()?.recognitionRevision).isNull()
        assertThat(catalog().current()?.digest).isEqualTo(good.digest)
    }

    @Test
    fun givenCorruptedV3CacheWithLegacyV2Present_whenOpeningAndRefreshing_thenDoesNotRollBackToV2() = runTest {
        val v2Body = checkNotNull(javaClass.getResourceAsStream("/sdk/v2/rules.json")).use { it.readBytes() }
        writeLegacyCache(legacyFormat = 2, legacySequence = 20, body = v2Body)
        assertThat(catalog().refresh(provider)).isNull()
        temporary.root.resolve("sdk-catalog-v3").appendBytes(byteArrayOf(1))

        val restarted = catalog()
        assertThat(restarted.current()).isNull()
        sequence--
        assertThat(restarted.refresh(provider)?.reason).isEqualTo(CatalogUpdateResult.Reason.INVALID_DATA)
        sequence++
        assertThat(restarted.refresh(provider)).isNull()
        assertThat(restarted.current()?.sequence).isEqualTo(4L)
    }

    @Test
    fun givenLargeChunkedCatalog_whenUpdatedAndReopened_thenMatchesTheLastRule() = runTest {
        payload = buildString {
            append("""{"rules":[""")
            repeat(5_000) { i ->
                if (i > 0) append(',')
                append("""{"id":"sdk$i","name":"SDK","category":"sample","variants":{"v":{"allOf":["class:sdk.C$i"]}}}""")
            }
            append("]}")
            append(" ".repeat(4 * 1024 * 1024))
        }.encodeToByteArray()
        streamBody = { it.inputStream() }
        val store = catalog()
        assertThat(store.refresh(provider)).isNull()
        val reopened = checkNotNull(catalog().current())
        assertThat(reopened.size).isEqualTo(payload.size.toLong())
        assertThat(reopened.index.candidates(setOf("class:sdk.C4999")).single().id).isEqualTo("sdk4999")
        assertThat(temporary.root.list()?.asList()).containsExactly("sdk-catalog-v3")
    }

    @Test
    fun givenBadChunkedBody_whenInstalling_thenRetainsVerifiedFileAndRemovesStage() = runTest {
        val store = catalog()
        assertThat(store.refresh(provider)).isNull()
        val previous = checkNotNull(store.current())
        sequence++
        val badBodies = listOf(payload.copyOf(payload.size - 1), payload + 32.toByte(), payload.reversedArray())
        for (body in badBodies) {
            streamBody = { body.inputStream() }
            assertThat(store.refresh(provider)?.reason).isEqualTo(CatalogUpdateResult.Reason.INVALID_DATA)
            assertThat(store.current()).isEqualTo(previous.copy(fresh = false))
            assertThat(catalog().current()?.sequence).isEqualTo(previous.sequence)
            assertThat(temporary.root.list()?.asList()).containsExactly("sdk-catalog-v3")
        }
    }

    @Test
    fun givenMalformedUtf8InsideName_whenDigestMatches_thenRejectsReplacementCharacters() = runTest {
        val raw = """{"rules":[{"id":"x","name":"!","category":"c","variants":{"v":{"allOf":["class:x.X"]}}}]}"""
        payload = raw.encodeToByteArray().apply { this[raw.indexOf('!')] = -1 }
        assertThat(catalog().refresh(provider)?.reason).isEqualTo(CatalogUpdateResult.Reason.INVALID_DATA)
        assertThat(temporary.root.list()?.asList()).isEmpty()
    }

    @Test
    fun givenCancellationWhileWriting_whenUpdating_thenDeletesStageAndKeepsSnapshotFresh() = runTest {
        val store = catalog()
        assertThat(store.refresh(provider)).isNull()
        val previous = store.current()
        sequence++
        streamBody = {
            object : ByteArrayInputStream(it) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (pos > 0) throw CancellationException("Cancelled")
                    return super.read(buffer, offset, 1)
                }
            }
        }
        assertThat(runCatching { store.refresh(provider) }.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        assertThat(store.current()).isSameInstanceAs(previous)
        assertThat(temporary.root.list()?.asList()).containsExactly("sdk-catalog-v3")
    }

    @Test
    fun givenRoomForOnlyOneIndex_whenRefreshing_thenKeepsOldRulesUntilAColdUpdate() = runTest {
        val heap = 2_200L
        val store = catalog(heap)
        val name = "A".repeat(128)
        payload = """{"rules":[{"id":"x","name":"$name","category":"c","variants":{"v":{"allOf":["class:x.X"]}}}]}""".encodeToByteArray()
        assertThat(store.refresh(provider)).isNull()
        val previous = checkNotNull(store.current())
        sequence++
        payload = payload.decodeToString().replace("class:x.X", "class:x.Y").encodeToByteArray()
        assertThat(store.refresh(provider)?.reason).isEqualTo(CatalogUpdateResult.Reason.INSUFFICIENT_MEMORY)
        assertThat(store.current()).isEqualTo(previous.copy(fresh = false))
        assertThat(catalog(heap).current()?.digest).isEqualTo(previous.digest)
        val cold = catalog(heap)
        assertThat(cold.refresh(provider)).isNull()
        assertThat(cold.current()?.digest).isEqualTo(digest())
    }

    @Test
    fun givenInsufficientMemoryForCachedIndex_whenRefreshingSameVersion_thenSkipsBodyDownload() = runTest {
        assertThat(catalog().refresh(provider)).isNull()
        requests.clear()
        val limited = catalog(heapBytes = payload.size.toLong())
        assertThat(limited.current()).isNull()
        assertThat(limited.refresh(provider)?.reason).isEqualTo(CatalogUpdateResult.Reason.INSUFFICIENT_MEMORY)
        assertThat(requests.single()).endsWith("/manifest.json")
        assertThat(catalog().current()?.digest).isEqualTo(digest())
    }

    @Test
    fun givenEscapedCharacters_whenEstimatingTokenStorage_thenCountsDecodedCharacters() {
        val text = "\"" + "\\\"".repeat(100) + "\""
        assertThrows(InsufficientIndexMemory::class.java) {
            checkSdkIndexCapacity(text.byteInputStream(), EmptyCoroutineContext, available = 1_000)
        }
    }

    @Test
    fun givenLimitedHeadroom_whenCheckingDenseInput_thenRejectsBeforeIndexConstruction() {
        val data = """["a","b","c"]"""
        assertThrows(InsufficientIndexMemory::class.java) {
            checkSdkIndexCapacity(data.byteInputStream(), EmptyCoroutineContext, available = 100)
        }
        checkSdkIndexCapacity(data.byteInputStream(), EmptyCoroutineContext, available = 100_000)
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
        assertThat(requests.single()).startsWith("https://raw.githubusercontent.com/lihenggui/blocker-catalog/sdk-v3/")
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
        temporary.root.resolve("sdk-catalog-v3").appendBytes(byteArrayOf(1))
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
