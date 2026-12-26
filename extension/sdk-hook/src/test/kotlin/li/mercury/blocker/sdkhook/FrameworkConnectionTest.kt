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

package li.mercury.blocker.sdkhook

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Test

class FrameworkConnectionTest {
    @Test
    fun givenNoServiceBound_whenAwaitingServices_thenTimesOutCleanly() = runTest {
        val connection = FrameworkConnection(registerListener = { _, _ -> })
        assertThat(connection.awaitServices(timeoutMs = 50L)).isEmpty()
    }

    @Test
    fun givenDelayedColdStartBindViaListener_whenAwaitingServices_thenReturnsBoundWithoutLockIpc() = runTest {
        var onBindCallback: ((Any, FrameworkService) -> Unit)? = null
        val connection = FrameworkConnection(
            registerListener = { onBind, _ -> onBindCallback = onBind },
        )
        connection.ensureStarted()

        val key = Any()
        var infoQueried = false
        val service = object : FrameworkService {
            override fun readInfo(): FrameworkInfo? {
                infoQueried = true
                return FrameworkInfo("Vector", 102, true)
            }

            override fun readScope(): Set<String>? = emptySet()
            override fun readRemoteString(group: String, key: String): RemotePrefReadResult = RemotePrefReadResult.Absent
            override fun writeRemoteString(group: String, key: String, value: String?): Boolean = true
            override fun requestScope(targetPackage: String, onAnswer: (approved: Boolean) -> Unit): Boolean = false
        }

        val deferred = async { connection.awaitServices(timeoutMs = 500L) }
        delay(20L)
        checkNotNull(onBindCallback).invoke(key, service)

        val bound = deferred.await()
        assertThat(bound).containsExactly(service)
        assertThat(infoQueried).isFalse()
    }

    @Test
    fun givenDeathBeforeBindRace_whenBindArrivesLate_thenDoesNotLeaveStaleService() = runTest {
        var onBindCallback: ((Any, FrameworkService) -> Unit)? = null
        var onDiedCallback: ((Any) -> Unit)? = null
        val connection = FrameworkConnection(
            registerListener = { onBind, onDied ->
                onBindCallback = onBind
                onDiedCallback = onDied
            },
        )
        connection.ensureStarted()

        val staleKey = Any()
        checkNotNull(onDiedCallback).invoke(staleKey)
        checkNotNull(onBindCallback).invoke(staleKey, FakeFrameworkService())

        assertThat(connection.currentServices()).isEmpty()
    }

    @Test
    fun givenServiceDeathAndRebind_whenQuerying_thenRecoversWithoutRestart() = runTest {
        val connection = FrameworkConnection(registerListener = { _, _ -> })
        val firstKey = Any()
        val secondKey = Any()
        val first = FakeFrameworkService(frameworkName = "LSPosed", supportsRemotePrefs = true)
        val second = FakeFrameworkService(frameworkName = "Vector", supportsRemotePrefs = true)

        connection.recordServiceBound(firstKey, first)
        assertThat(connection.currentServices()).containsExactly(first)

        connection.recordServiceDied(firstKey)
        assertThat(connection.currentServices()).isEmpty()

        connection.recordServiceBound(secondKey, second)
        assertThat(connection.awaitServices(timeoutMs = 50L)).containsExactly(second)
    }
}

/**
 * Test double reproducing libxposed's real `RemotePreferences.Editor.commit()` semantics:
 * local cached [storage] mutates even when [commitResult] is `false`, so [uncertainGroups] must
 * prevent advertising uncommitted state until a subsequent commit succeeds or a fresh service binds.
 */
internal class FakeFrameworkService(
    var frameworkName: String = "Vector",
    var apiVersion: Int = 102,
    var supportsRemotePrefs: Boolean = true,
    var infoAvailable: Boolean = true,
    var scope: Set<String>? = emptySet(),
    var commitResult: Boolean = true,
    var readFailure: Boolean = false,
    var acceptsScopeRequests: Boolean = true,
) : FrameworkService {
    val storage = linkedMapOf<Pair<String, String>, String>()

    /** The answers to the scope requests received, in order. */
    val scopeAnswers = mutableListOf<(approved: Boolean) -> Unit>()
    private val uncertainGroups = linkedSetOf<String>()

    override fun readInfo(): FrameworkInfo? = if (infoAvailable) {
        FrameworkInfo(
            frameworkName = frameworkName,
            apiVersion = apiVersion,
            supportsRemotePrefs = supportsRemotePrefs,
        )
    } else {
        null
    }

    override fun readScope(): Set<String>? = scope

    override fun readRemoteString(group: String, key: String): RemotePrefReadResult {
        if (group in uncertainGroups) return RemotePrefReadResult.Uncertain
        if (readFailure) return RemotePrefReadResult.Failed
        val value = storage[group to key] ?: return RemotePrefReadResult.Absent
        return RemotePrefReadResult.Found(value)
    }

    override fun writeRemoteString(group: String, key: String, value: String?): Boolean {
        // Mirror libxposed RemotePreferences: local cache mutates before remote commit confirmation.
        if (value == null) storage.remove(group to key) else storage[group to key] = value
        if (!commitResult) {
            uncertainGroups.add(group)
            return false
        }
        uncertainGroups.remove(group)
        return true
    }

    override fun requestScope(targetPackage: String, onAnswer: (approved: Boolean) -> Unit): Boolean {
        if (!acceptsScopeRequests) return false
        scopeAnswers += { approved ->
            if (approved) scope = scope.orEmpty() + targetPackage
            onAnswer(approved)
        }
        return true
    }
}
