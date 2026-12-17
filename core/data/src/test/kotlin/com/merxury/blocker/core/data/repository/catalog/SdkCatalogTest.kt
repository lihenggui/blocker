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

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.preference.RuleServerProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.DataOutputStream
import java.io.File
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
    private var format = 2
    private var cancel = false
    private var oversize = false
    private var streamBody: ((ByteArray) -> InputStream)? = null

    private fun digest() = MessageDigest.getInstance("SHA-256").digest(payload).toHexString()

    private fun catalog(
        heapBytes: Long = Runtime.getRuntime().maxMemory(),
        bundled: BundledSdkCatalogSource? = null,
    ) = SdkCatalog(temporary.root, { heapBytes }, bundled) { url, consume ->
        if (cancel) throw CancellationException("Cancelled")
        requests.add(url)
        val body = if (url.endsWith("manifest.json")) {
            """{"format":$format,"sequence":$sequence,"size":${payload.size},"sha256":"${digest()}"}""".encodeToByteArray()
        } else {
            assertThat(url).endsWith("/sdk-v2/rules/${digest()}.json")
            streamBody?.let { stream ->
                stream(payload).use { consume(it, -1L) }
                return@SdkCatalog
            }
            payload
        }
        consume(body.inputStream(), if (oversize) Long.MAX_VALUE else body.size.toLong())
    }

    @Test
    fun givenOfflineLegacyCache_whenUpdating_thenUsesIndependentSequenceAndRejectsOlderFormats() = runTest {
        val header = """{"format":1,"sequence":52,"size":${payload.size},"sha256":"${digest()}"}""".encodeToByteArray()
        DataOutputStream(temporary.root.resolve("sdk-catalog-v1").outputStream()).use {
            it.writeInt(header.size)
            it.write(header)
            it.write(payload)
        }
        val store = catalog()
        val offline = checkNotNull(store.current())
        assertThat(offline.sequence).isEqualTo(52L)
        assertThat(offline.format).isEqualTo(1)
        assertThat(offline.catalogRevision).isEqualTo("sdk-scanner/1:52:${digest()}")
        assertThat(offline.recognitionRevision).isNull()
        assertThat(store.refresh(provider)).isNull()
        assertThat(store.current()?.sequence).isEqualTo(sequence.toLong())
        format = 1
        sequence = 53
        assertThat(store.refresh(provider)?.reason).isEqualTo(CatalogUpdateResult.Reason.INVALID_DATA)
        assertThat(catalog().current()?.sequence).isEqualTo(4L)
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
        assertThat(temporary.root.list()?.asList()).containsExactly("sdk-catalog-v2")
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
            assertThat(temporary.root.list()?.asList()).containsExactly("sdk-catalog-v2")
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
        assertThat(temporary.root.list()?.asList()).containsExactly("sdk-catalog-v2")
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
        assertThat(requests.single()).startsWith("https://raw.githubusercontent.com/lihenggui/blocker-catalog/sdk-v2/")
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
        temporary.root.resolve("sdk-catalog-v2").appendBytes(byteArrayOf(1))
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

    @Test
    fun givenSameCatalog_whenFreshnessAndSequenceChange_thenVersionFlowEmitsEveryTransition() = runTest {
        assertThat(catalog().refresh(provider)).isNull()
        val revision4 = "sdk-scanner/2:4:${digest()}"
        val reopened = catalog()

        reopened.version.test {
            assertThat(awaitItem()).isNull()
            checkNotNull(reopened.current())
            assertThat(awaitItem()).isEqualTo(SdkCatalogVersion(revision4, fresh = false))

            // Refresh confirming the same catalog flips fresh to true.
            assertThat(reopened.refresh(provider)).isNull()
            assertThat(awaitItem()).isEqualTo(SdkCatalogVersion(revision4, fresh = true))

            // A failed refresh marks the same catalog stale again.
            oversize = true
            assertThat(reopened.refresh(provider)?.reason).isEqualTo(CatalogUpdateResult.Reason.INVALID_DATA)
            assertThat(awaitItem()).isEqualTo(SdkCatalogVersion(revision4, fresh = false))
            oversize = false

            // Installing a newer sequence emits the new revision with fresh = true.
            sequence++
            assertThat(reopened.refresh(provider)).isNull()
            assertThat(awaitItem()).isEqualTo(SdkCatalogVersion("sdk-scanner/2:5:${digest()}", fresh = true))
        }
    }

    @Test
    fun givenBundledSdkSeed_whenInstalledOffline_thenPublishesSnapshotAndSkipsDowngrade() = runTest {
        payload = """{"rules":[{"id":"example.ad","name":"Example Ad","category":"advertising","variants":{"v":{"allOf":["class:example.ad.Sdk"]}}}]}"""
            .encodeToByteArray()
        val manifest = """{"format":2,"sequence":4,"size":${payload.size},"sha256":"${digest()}"}""".encodeToByteArray()
        val bundled = object : BundledSdkCatalogSource {
            override fun openManifest(): InputStream = manifest.inputStream()
            override fun openRules(): InputStream = payload.inputStream()
        }

        val store = catalog(bundled = bundled)
        store.version.test {
            assertThat(awaitItem()).isNull()
            assertThat(store.installBundled()).isTrue()
            val expectedRevision = "sdk-scanner/2:4:${digest()}"
            assertThat(awaitItem()).isEqualTo(SdkCatalogVersion(expectedRevision, fresh = false))
            assertThat(store.current()?.index?.candidates(setOf("class:example.ad.Sdk"))?.single()?.id).isEqualTo("example.ad")

            // Re-running installBundled at the same sequence is a no-op.
            assertThat(store.installBundled()).isFalse()

            // Online refresh confirming the same sequence marks it fresh without re-downloading rules.
            assertThat(store.refresh(provider)).isNull()
            assertThat(awaitItem()).isEqualTo(SdkCatalogVersion(expectedRevision, fresh = true))
            assertThat(requests).containsExactly("https://raw.githubusercontent.com/lihenggui/blocker-catalog/sdk-v2/manifest.json")

            // Upgrading to a newer remote sequence prevents an older bundled seed from downgrading it.
            sequence = 5
            assertThat(store.refresh(provider)).isNull()
            assertThat(awaitItem()).isEqualTo(SdkCatalogVersion("sdk-scanner/2:5:${digest()}", fresh = true))
            assertThat(store.installBundled()).isFalse()
            assertThat(store.current()?.sequence).isEqualTo(5L)
        }
    }

    @Test
    fun givenCorruptBundledSdkSeed_whenInstalling_thenIgnoresSeedAndPreservesExistingCatalog() = runTest {
        val store = catalog()
        assertThat(store.refresh(provider)).isNull()
        val existing = checkNotNull(store.current())
        val badBundled = object : BundledSdkCatalogSource {
            override fun openManifest(): InputStream = """{"format":2,"sequence":99,"size":${payload.size},"sha256":"${digest()}"}""".byteInputStream()

            override fun openRules(): InputStream = "corrupt-rules".byteInputStream()
        }

        val restarted = catalog(bundled = badBundled)
        assertThat(restarted.installBundled()).isFalse()
        assertThat(restarted.current()?.sequence).isEqualTo(existing.sequence)
        assertThat(temporary.root.list()?.asList()).containsExactly("sdk-catalog-v2")
    }

    @Test
    fun givenUnreadableLocalV2File_whenInstallingBundled_thenFailsClosedWithoutDowngrade() = runTest {
        val localFile = temporary.root.resolve("sdk-catalog-v2").apply { writeText("corrupt-header") }
        val manifest = """{"format":2,"sequence":4,"size":${payload.size},"sha256":"${digest()}"}""".encodeToByteArray()
        val bundled = object : BundledSdkCatalogSource {
            override fun openManifest(): InputStream = manifest.inputStream()
            override fun openRules(): InputStream = payload.inputStream()
        }

        assertThat(catalog(bundled = bundled).installBundled()).isFalse()
        assertThat(localFile.readText()).isEqualTo("corrupt-header")
    }

    @Test
    fun givenInsufficientHeapForBundledSeed_whenInstalling_thenClosesRulesStream() = runTest {
        val manifest = """{"format":2,"sequence":4,"size":${payload.size},"sha256":"${digest()}"}""".encodeToByteArray()
        var closed = false
        val bundled = object : BundledSdkCatalogSource {
            override fun openManifest(): InputStream = manifest.inputStream()
            override fun openRules(): InputStream = object : ByteArrayInputStream(payload) {
                override fun close() {
                    closed = true
                    super.close()
                }
            }
        }

        assertThat(catalog(heapBytes = 1L, bundled = bundled).installBundled()).isFalse()
        assertThat(closed).isTrue()
    }

    @Test
    fun givenShippedBundledSdkAssets_whenInstalled_thenDecodesValidSdkRuleIndex() = runTest {
        val sdkAssets = File("src/main/assets/sdk")
        val bundled = object : BundledSdkCatalogSource {
            override fun openManifest(): InputStream = sdkAssets.resolve("manifest.json").inputStream()
            override fun openRules(): InputStream = sdkAssets.resolve("rules.json").inputStream()
        }

        val store = catalog(bundled = bundled)
        assertThat(store.installBundled()).isTrue()
        val installed = checkNotNull(store.current())
        assertThat(installed.format).isEqualTo(2)
        assertThat(installed.sequence).isGreaterThan(0L)
        assertThat(installed.fresh).isFalse()
        assertThat(installed.index.rules.size).isGreaterThan(2_000)
        assertThat(installed.index.hasExclusiveComponents).isTrue()
    }
}
