// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.sync.workers

import androidx.datastore.core.DataStore
import com.google.common.truth.Truth.assertThat
import com.google.protobuf.CodedOutputStream
import com.merxury.blocker.core.datastore.BlockerPreferencesDataSource
import com.merxury.blocker.core.datastore.UserPreferences
import com.merxury.blocker.core.datastore.test.InMemoryDataStore
import com.merxury.blocker.core.datastore.userPreferences
import com.merxury.blocker.core.testing.repository.TestCatalogRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class LegacyRuleCacheCleanupTest {
    @get:Rule val filesDir = TemporaryFolder()

    private val catalog = TestCatalogRepository()
    private val store = InMemoryDataStore(oldPreferences())
    private val checkout: File get() = filesDir.root.resolve("blocker-general-rules")

    @Test
    fun givenLegacyRuleDirsAndAnInstalledCatalog_whenCleaningUp_thenBothLegacyDirsAndCursorAreRemoved() = runTest {
        val cleanup = cleanup()
        checkout.resolve(".git").mkdirs()
        checkout.resolve(".git/HEAD").writeText("old-cursor")
        val userRulesDir = filesDir.newFolder("user-generated-rules")
        userRulesDir.resolve("en").apply { mkdirs() }.resolve("rule.json").writeText("user rule")
        val unrelated = filesDir.newFolder("catalog").resolve("keep.txt").apply { writeText("keep") }

        assertThat(cleanup.run()).isTrue()

        assertThat(checkout.exists()).isFalse()
        assertThat(userRulesDir.exists()).isFalse()
        assertThat(unrelated.readText()).isEqualTo("keep")
        assertThat(store.data.first()).isEqualTo(oldPreferences(withCursor = false))

        assertThat(cleanup.run()).isTrue()
        assertThat(store.data.first()).isEqualTo(oldPreferences(withCursor = false))
    }

    @Test
    fun givenACheckoutAndNoCatalog_whenCleaningUp_thenTheCheckoutAndCursorAreRetained() = runTest {
        catalog.clear()
        checkout.mkdir()

        assertThat(cleanup().run()).isTrue()

        assertThat(checkout.isDirectory).isTrue()
        assertThat(store.data.first()).isEqualTo(oldPreferences())
    }

    @Test
    fun givenAnAlreadyMissingCheckout_whenCleaningUp_thenTheStaleCursorIsStillRemoved() = runTest {
        assertThat(cleanup().run()).isTrue()
        assertThat(store.data.first()).isEqualTo(oldPreferences(withCursor = false))
    }

    @Test
    fun givenCursorClearingFails_whenCleaningUp_thenTheCheckoutIsRetainedForRetry() = runTest {
        checkout.mkdir()
        val unwritable = object : DataStore<UserPreferences> by store {
            override suspend fun updateData(transform: suspend (UserPreferences) -> UserPreferences): UserPreferences = throw IOException("Injected preferences write failure")
        }

        assertThat(cleanup(unwritable).run()).isFalse()
        assertThat(checkout.isDirectory).isTrue()
        assertThat(store.data.first()).isEqualTo(oldPreferences())
    }

    @Test
    fun givenACheckoutSymlink_whenCleaningUp_thenTheTargetIsRetained() = runTest {
        assumeFalse(System.getProperty("os.name", "").orEmpty().startsWith("Windows"))
        val keptDir = filesDir.newFolder("catalog")
        val keptFile = keptDir.resolve("data.json").apply { writeText("keep") }
        checkout.mkdir()
        val link = ProcessBuilder("ln", "-s", keptDir.path, checkout.resolve("link").path).start()
        assertThat(link.waitFor()).isEqualTo(0)

        assertThat(cleanup().run()).isTrue()
        assertThat(checkout.exists()).isFalse()
        assertThat(keptFile.readText()).isEqualTo("keep")
    }

    private fun cleanup(dataStore: DataStore<UserPreferences> = store) = LegacyRuleCacheCleanup(
        filesDir.root,
        catalog,
        BlockerPreferencesDataSource(dataStore),
        Dispatchers.IO,
    )

    private fun oldPreferences(withCursor: Boolean = true): UserPreferences {
        val output = ByteArrayOutputStream()
        userPreferences { appDisplayLanguage = "en" }.writeTo(output)
        CodedOutputStream.newInstance(output).apply {
            if (withCursor) writeString(17, "old-cursor")
            writeString(200, "unknown preference")
            flush()
        }
        return UserPreferences.parseFrom(output.toByteArray())
    }
}
