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

package com.merxury.blocker.core.privileged

import com.merxury.blocker.core.di.ApplicationScope
import com.merxury.blocker.core.model.privileged.CallFailure
import com.merxury.blocker.core.model.privileged.CallResult
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.UnavailableReason
import com.merxury.blocker.core.privileged.root.RootTransport
import com.merxury.blocker.core.privileged.shizuku.ShizukuApi
import com.merxury.blocker.core.privileged.shizuku.ShizukuTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A root-capable transport that tries direct [root] (`su`) first and, when direct root is not
 * available, falls back to [shizuku] whenever Shizuku/Sui provides root or system-uid access
 * (including `su` elevation inside the Shizuku shell on `userdebug` builds).
 *
 * Plain ADB shell Shizuku without root (`PrivilegedIdentity.SHELL`) is never accepted as a root
 * fallback, so callers only report root missing when neither direct root nor Shizuku/Sui can
 * provide root-level access.
 */
@Singleton
internal class RootWithShizukuFallbackTransport(
    private val root: PrivilegedTransport,
    private val shizuku: PrivilegedTransport,
    scope: CoroutineScope,
    private val isShizukuBinderAlive: () -> Boolean = { true },
) : PrivilegedTransport {

    @Inject constructor(
        root: RootTransport,
        shizuku: ShizukuTransport,
        shizukuApi: ShizukuApi,
        @ApplicationScope scope: CoroutineScope,
    ) : this(
        root = root as PrivilegedTransport,
        shizuku = shizuku as PrivilegedTransport,
        scope = scope,
        isShizukuBinderAlive = { runCatching { shizukuApi.pingBinder() }.getOrDefault(false) },
    )

    private enum class Backend { ROOT, SHIZUKU }

    private val connectLock = Mutex()
    private val quietLock = Mutex()
    private val publishLock = Any()
    private var connectsPublished = 0L
    private var quietAttemptsPublished = 0L
    private var initialized = root.state.value is ChannelState.Ready

    private val activeBackend = MutableStateFlow(Backend.ROOT)
    private val mutableState = MutableStateFlow(
        if (root.state.value is ChannelState.Ready) root.state.value else NOT_CHECKED,
    )
    override val state: StateFlow<ChannelState> = mutableState.asStateFlow()

    init {
        scope.launch {
            combine(activeBackend, root.state, shizuku.state) { backend, rootState, shizukuState ->
                Triple(backend, rootState, shizukuState)
            }.collect { (backend, rootState, shizukuState) ->
                synchronized(publishLock) {
                    if (!initialized || activeBackend.value != backend) return@collect
                    when (backend) {
                        Backend.ROOT -> if (rootState !is ChannelState.Ready && shizukuState.isRootCapable()) {
                            activeBackend.value = Backend.SHIZUKU
                            mutableState.value = shizukuState
                        } else {
                            mutableState.value = rootState
                        }

                        Backend.SHIZUKU -> mutableState.value = shizukuState.asFallbackRootState()
                    }
                }
            }
        }
    }

    override suspend fun isConnectionCurrent(): Boolean = when (activeBackend.value) {
        Backend.ROOT -> root.state.value is ChannelState.Ready && root.isConnectionCurrent()
        Backend.SHIZUKU -> shizuku.state.value.isRootCapable() && shizuku.isConnectionCurrent()
    }

    override suspend fun connect(): ChannelState {
        if (!permissionPromptsAllowed()) return connectIfGranted()
        return connectLock.withLock {
            quietLock.withLock { }
            val (backend, result) = acquire(quiet = false)
            synchronized(publishLock) {
                connectsPublished++
                publishLocked(backend, result)
            }
            result
        }
    }

    override suspend fun connectIfGranted(): ChannelState {
        val attemptsBefore = synchronized(publishLock) { connectsPublished + quietAttemptsPublished }
        if (!connectLock.isLocked && !quietLock.isLocked) readyConnection()?.let { return it }
        connectLock.withLock { }
        return quietLock.withLock {
            val completed = synchronized(publishLock) { connectsPublished + quietAttemptsPublished != attemptsBefore }
            if (completed) state.value else readyConnection() ?: attemptQuietly()
        }
    }

    override suspend fun checkedState(): ChannelState {
        state.value.let { if (it != NOT_CHECKED) return it }
        quietLock.withLock { if (state.value == NOT_CHECKED) attemptQuietly() }
        return state.value
    }

    override suspend fun <R> execute(call: PrivilegedCall<R>): CallResult<R> {
        if (!permissionPromptsAllowed()) return executeIfReady(call)
        if (!state.value.isRootCapable()) connect()
        return executeOnActive(call)
    }

    override suspend fun <R> executeIfReady(call: PrivilegedCall<R>): CallResult<R> = withoutPermissionPrompts {
        executeOnActive(call)
    }

    private suspend fun <R> executeOnActive(call: PrivilegedCall<R>): CallResult<R> {
        if (!checkedState().isRootCapable()) return CallResult.Failure(CallFailure.ChannelUnavailable)
        return when (activeBackend.value) {
            Backend.ROOT -> root.executeIfReady(call)
            Backend.SHIZUKU -> shizuku.executeIfReady(call)
        }
    }

    private suspend fun readyConnection(): ChannelState.Ready? = (state.value as? ChannelState.Ready)?.takeIf { it.isRootCapable() && isConnectionCurrent() }

    private suspend fun attemptQuietly(): ChannelState {
        val connectsBefore = synchronized(publishLock) { connectsPublished }
        val (backend, result) = withoutPermissionPrompts { acquire(quiet = true) }
        synchronized(publishLock) {
            quietAttemptsPublished++
            if (connectsPublished == connectsBefore) publishLocked(backend, result)
        }
        return state.value
    }

    private suspend fun acquire(quiet: Boolean): Pair<Backend, ChannelState> {
        if (activeBackend.value == Backend.SHIZUKU) {
            val currentShizuku = shizuku.state.value
            if (currentShizuku.isRootCapable() && shizuku.isConnectionCurrent()) {
                return Backend.SHIZUKU to currentShizuku
            }
        }
        val rootState = if (quiet) root.connectIfGranted() else root.connect()
        if (rootState is ChannelState.Ready) {
            return Backend.ROOT to rootState
        }
        val shizukuKnownStopped = shizuku.state.value == NOT_RUNNING && !isShizukuBinderAlive()
        val shizukuState = when {
            shizukuKnownStopped -> NOT_RUNNING
            quiet -> shizuku.connectIfGranted()
            else -> shizuku.connect()
        }
        if (shizukuState.isRootCapable()) {
            Timber.i(
                "Traditional root unavailable (%s); using Shizuku/Sui (%s)",
                rootState,
                (shizukuState as ChannelState.Ready).identity,
            )
            return Backend.SHIZUKU to shizukuState
        }
        return Backend.ROOT to rootState
    }

    private fun publishLocked(backend: Backend, resolved: ChannelState) {
        activeBackend.value = backend
        initialized = true
        mutableState.value = resolved
    }

    private companion object {
        val NOT_CHECKED = ChannelState.Unavailable(UnavailableReason.NOT_CHECKED)
        val NOT_RUNNING = ChannelState.Unavailable(UnavailableReason.NOT_RUNNING)

        fun ChannelState.isRootCapable(): Boolean = this is ChannelState.Ready && identity.canWriteSystemFiles

        fun ChannelState.asFallbackRootState(): ChannelState = when (this) {
            is ChannelState.Ready -> if (identity.canWriteSystemFiles) this else ChannelState.Unavailable(UnavailableReason.DENIED)
            is ChannelState.Unavailable -> this
        }
    }
}
