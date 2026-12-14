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

package com.merxury.blocker.core.data.device

import android.content.ComponentName
import android.content.IntentFilter
import android.os.Bundle
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.testing.controller.FakeIfwFileSystem
import com.merxury.blocker.core.testing.repository.device.FakeComponentStatusRepository
import com.merxury.core.ifw.IntentFirewallStore
import com.merxury.core.ifw.xml.IfwXmlDeserializer
import com.merxury.core.ifw.xml.IfwXmlSerializer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35, 36], manifest = Config.NONE)
class SyncBlockRepositoryTest {
    private val adapter = ComponentId("example.app", "example.app.Backup")
    private val files = FakeIfwFileSystem()
    private val store = IntentFirewallStore(files, IfwXmlSerializer(), IfwXmlDeserializer(), "test.blocker")
    private val statuses = FakeComponentStatusRepository()
    private val repository = LocalSyncBlockRepository(store, { setOf(adapter) }, statuses, Dispatchers.Unconfined)
    private val rule = """<service block="true"><component-filter name="example.app/.Backup"/></service>"""

    @Test
    fun givenMatchesForSyncAction_whenReading_thenRequireSyncMetadataEvenIfServiceNameLooksRight() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val manager = shadowOf(context.packageManager)
        fun service(name: String, metadata: String, action: String = SYNC_ADAPTER_ACTION) {
            val component = ComponentName(adapter.packageName, name)
            manager.addServiceIfNotPresent(component).apply {
                enabled = false
                metaData = Bundle().apply { putInt(metadata, 1) }
            }
            manager.addIntentFilterForService(component, IntentFilter(action))
        }
        service(adapter.className, SYNC_ADAPTER_ACTION)
        service("example.app.SyncAdapter", "android.accounts.AccountAuthenticator")
        service("example.app.NotSync", SYNC_ADAPTER_ACTION, "example.app.Other")
        val source = LocalSyncAdapterRepository(context, StandardTestDispatcher(testScheduler))

        assertThat(source.syncAdapters()).containsExactly(adapter)
    }

    @Test
    fun givenNoAccess_whenObserving_thenNoFileReadsUntilAccessIsReady() = runTest {
        files.putFile("custom", "<rules>$rule</rules>")
        statuses.setFirewallReadable(false)
        repository.blocked.test {
            assertThat(awaitItem()).isEmpty()
            assertThat(files.operations).isEmpty()
            statuses.setFirewallReadable(true)
            val found = awaitItem()
            assertThat(found.getValue("custom").components).containsExactly(adapter)
            assertThat(repository.unblock(found)).isTrue()
            assertThat(awaitItem()).isEmpty()
            assertThat(files.fileContent("custom")).isNull()
        }
    }

    @Test
    fun givenCustomFileChangedAfterReview_whenRemoving_thenNewAndConditionalRulesSurvive() = runTest {
        files.putFile("custom", "<rules>$rule</rules>")
        val reviewed = repository.blocked.first()
        val unrelated = """<service block="true"><component-filter name="example.app/.Other"/></service>"""
        val conditional = """<service block="true"><component-filter name="example.app/.Backup"/><sender type="userId"/></service>"""
        files.putFile("custom", "<rules>$rule$unrelated$conditional</rules>")
        assertThat(repository.unblock(reviewed)).isTrue()
        val parsed = IfwXmlDeserializer().deserialize(checkNotNull(files.fileContent("custom")))
        assertThat(parsed).isEqualTo(IfwXmlDeserializer().deserialize("<rules>$unrelated$conditional</rules>"))
        assertThat(repository.blocked.first()).isEmpty()
    }

    @Test
    fun givenSyncActionWithAndWithoutData_whenRemoving_thenOnlyPlainActionIsRemoved() = runTest {
        val action = """<action name="$SYNC_ADAPTER_ACTION"/>"""
        val plain = """<intent-filter>$action</intent-filter>"""
        val constrained = """<intent-filter>$action<scheme name="https"/></intent-filter>"""
        fun rules(filters: String) = """<rules><service block="true">$filters</service></rules>"""
        files.putFile("custom", rules(plain + constrained))
        val reviewed = repository.blocked.first()
        assertThat(reviewed.getValue("custom").allAdapters).isTrue()
        assertThat(repository.unblock(reviewed)).isTrue()
        val parsed = IfwXmlDeserializer().deserialize(checkNotNull(files.fileContent("custom")))
        assertThat(parsed).isEqualTo(IfwXmlDeserializer().deserialize(rules(constrained)))
        assertThat(repository.blocked.first()).isEmpty()
    }

    @Test
    fun givenWriteFailure_whenRemoving_thenReportFailureAndLeaveRuleInPlace() = runTest {
        files.putFile("custom", "<rules>$rule</rules>")
        files.writeFailure = IOException("read only")
        assertThat(repository.unblock(repository.blocked.first())).isFalse()
        assertThat(files.fileContent("custom")).isEqualTo("<rules>$rule</rules>")
    }
}
