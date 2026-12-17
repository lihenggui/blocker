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

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.database.catalog.CatalogDao
import com.merxury.blocker.core.database.catalog.CatalogDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InstalledSdkCatalogTest {
    @get:Rule val temp = TemporaryFolder()

    private lateinit var database: CatalogDatabase
    private lateinit var dao: CatalogDao
    private lateinit var icons: CatalogStorage

    @Before
    fun openDatabase() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, CatalogDatabase::class.java).build()
        dao = database.catalogDao()
        icons = CatalogStorage(temp.root)
    }

    @After
    fun closeDatabase() = database.close()

    @Test
    fun givenInstalledCatalog_whenRestarted_thenLoadsLazilyAndPreservesRevisionAcrossNonSdkReleases() = runTest {
        val firstSdk = InstalledSdkCatalog(dao, icons, temp.root, Dispatchers.IO)
        val installer = CatalogInstaller(dao, icons, firstSdk, Dispatchers.IO)
        assertThat(installer.install(fixtureCatalog(1))).isInstanceOf(CatalogInstallResult.Installed::class.java)
        val firstRevision = checkNotNull(firstSdk.current()).catalogRevision

        // Reopen without prior in-memory state: current() decodes lazily from files/catalog/icon-1/sdks.json.
        val restarted = InstalledSdkCatalog(dao, icons, temp.root, Dispatchers.IO)
        val loaded = checkNotNull(restarted.current())
        assertThat(loaded.sequence).isEqualTo(1L)
        assertThat(loaded.fresh).isFalse()
        assertThat(loaded.catalogRevision).isEqualTo(firstRevision)
        assertThat(loaded.recognitionRevision).isNull()
        assertThat(loaded.index.rules.map { it.id }).containsExactly("rule-1")

        // A newer release that only changes icons/text keeps the exact same sdks.json SHA-256 and DEX cache revision.
        val restartedInstaller = CatalogInstaller(dao, icons, restarted, Dispatchers.IO)
        assertThat(restartedInstaller.install(fixtureCatalog(2, icon = "updated icon"), markFresh = true))
            .isInstanceOf(CatalogInstallResult.Installed::class.java)
        val updated = checkNotNull(restarted.current())
        assertThat(updated.sequence).isEqualTo(2L)
        assertThat(updated.fresh).isTrue()
        assertThat(updated.catalogRevision).isEqualTo(firstRevision)
        assertThat(updated.recognitionRevision).isEqualTo(firstRevision)
    }

    @Test
    fun givenOpenVersionFlow_whenFreshnessAndSdksChange_thenEmitsDistinctUpdates() = runTest {
        val sdkCatalog = InstalledSdkCatalog(dao, icons, temp.root, Dispatchers.IO)
        val installer = CatalogInstaller(dao, icons, sdkCatalog, Dispatchers.IO)
        sdkCatalog.version.test {
            assertThat(awaitItem()).isNull()

            installer.install(fixtureCatalog(1))
            val initial = checkNotNull(awaitItem())
            assertThat(initial.fresh).isFalse()

            sdkCatalog.markFresh(checkNotNull(dao.readState()))
            val fresh = checkNotNull(awaitItem())
            assertThat(fresh.revision).isEqualTo(initial.revision)
            assertThat(fresh.fresh).isTrue()

            sdkCatalog.markStale()
            val stale = checkNotNull(awaitItem())
            assertThat(stale.fresh).isFalse()

            val changedSdks = """{"sdks":[{"id":"rule-1","ruleId":1,"match":[{"allOf":["class:com.example.Updated"]}]}]}"""
            installer.install(fixtureCatalog(2, sdks = changedSdks), markFresh = true)
            val next = checkNotNull(awaitItem())
            assertThat(next.revision).isNotEqualTo(initial.revision)
            assertThat(next.fresh).isTrue()
        }
    }

    @Test
    fun givenLowHeapBudget_whenInstalling_thenRejectsWithInsufficientMemoryAndPreservesPreviousCatalog() = runTest {
        val sdkCatalog = InstalledSdkCatalog(dao, icons, temp.root, Dispatchers.IO)
        val installer = CatalogInstaller(dao, icons, sdkCatalog, Dispatchers.IO)
        assertThat(installer.install(fixtureCatalog(1), markFresh = true)).isInstanceOf(CatalogInstallResult.Installed::class.java)

        val constrained = InstalledSdkCatalog(dao, icons, temp.root, Dispatchers.IO) { 10L }
        val constrainedInstaller = CatalogInstaller(dao, icons, constrained, Dispatchers.IO)
        val result = constrainedInstaller.install(fixtureCatalog(2), markFresh = true)

        assertThat(result).isEqualTo(CatalogInstallResult.InsufficientMemory)
        assertThat(dao.readState()?.sequence).isEqualTo(1L)
        assertThat(icons.directory(2).exists()).isFalse()
    }

    @Test
    fun givenDroppingHeapPressure_whenInstallingSecondCatalog_thenAccountsForBothRetainedAndAvailableHeap() = runTest {
        var heap = 64L * 1024 * 1024
        val sdkCatalog = InstalledSdkCatalog(dao, icons, temp.root, Dispatchers.IO) { heap }
        val installer = CatalogInstaller(dao, icons, sdkCatalog, Dispatchers.IO)
        assertThat(installer.install(fixtureCatalog(1), markFresh = true)).isInstanceOf(CatalogInstallResult.Installed::class.java)

        // Memory pressure rises sharply before installing sequence 2 -> must reject with InsufficientMemory.
        heap = 64L
        assertThat(installer.install(fixtureCatalog(2), markFresh = true)).isEqualTo(CatalogInstallResult.InsufficientMemory)
        assertThat(dao.readState()?.sequence).isEqualTo(1L)
    }

    @Test
    fun givenCorruptedLocalSdksFile_whenReadingCurrent_thenReturnsNullWithoutThrowing() = runTest {
        val sdkCatalog = InstalledSdkCatalog(dao, icons, temp.root, Dispatchers.IO)
        val installer = CatalogInstaller(dao, icons, sdkCatalog, Dispatchers.IO)
        installer.install(fixtureCatalog(1))
        icons.sdksFile(1).writeText("corrupt")

        val restarted = InstalledSdkCatalog(dao, icons, temp.root, Dispatchers.IO)
        assertThat(restarted.current()).isNull()
    }

    @Test
    fun givenLegacySdkCatalogFiles_whenInstallingUnifiedCatalog_thenRemovesObsoleteFiles() = runTest {
        val legacyV1 = temp.root.resolve("sdk-catalog-v1").apply { writeText("old-v1") }
        val legacyV2 = temp.root.resolve("sdk-catalog-v2").apply { writeText("old-v2") }
        val sdkCatalog = InstalledSdkCatalog(dao, icons, temp.root, Dispatchers.IO)
        val installer = CatalogInstaller(dao, icons, sdkCatalog, Dispatchers.IO)

        installer.install(fixtureCatalog(1))

        assertThat(legacyV1.exists()).isFalse()
        assertThat(legacyV2.exists()).isFalse()
    }
}
