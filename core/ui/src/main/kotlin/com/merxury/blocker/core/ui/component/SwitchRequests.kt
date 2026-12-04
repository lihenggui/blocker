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

package com.merxury.blocker.core.ui.component

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * A switch the user turned, which a row shows in place of the cached state. While the change
 * runs it shows [target], so the switch moves at once. Once the change has [ended], [target] is
 * the state read back from the system, which bridges the moment until the row's cached state
 * shows the same.
 */
data class SwitchRequest(
    val target: Boolean,
    val ended: Boolean = false,
)

/**
 * The switches the user turned, by component [K], for a screen that changes one component at a
 * time. Rows and requests reach the screen through different flows, so an ended request stays
 * until its row has seen the cache catch up, see [settle], or until the cache shows a newer state
 * of the component, which is watched in [scope].
 *
 * Use it from the main thread only.
 */
class SwitchRequests<K>(private val scope: CoroutineScope) {
    private val state = MutableStateFlow<Map<K, SwitchRequest>>(emptyMap())
    private val watches = mutableMapOf<K, Job>()

    val requests: StateFlow<Map<K, SwitchRequest>> = state.asStateFlow()

    /** Whether a change of [key] runs. */
    fun isRunning(key: K): Boolean = state.value[key]?.ended == false

    /**
     * Turns the switch of [key] to [target] and runs [change] towards it in [scope]. The switch
     * shows [target] meanwhile, then the state read back from [cached], the switch state the cache
     * holds for [key] (null once the component is gone). When the state read back is the state
     * before the change, or cannot be read, the row shows the cache at once.
     */
    fun turn(key: K, target: Boolean, cached: Flow<Boolean?>, change: suspend () -> Unit) {
        watches.remove(key)?.cancel()
        state.update { it + (key to SwitchRequest(target)) }
        scope.launch {
            var before: Boolean? = null
            var readBack: Boolean? = null
            try {
                before = cached.readOrNull()
                change()
                readBack = cached.readOrNull()
            } finally {
                end(key, before, readBack, cached)
            }
        }
    }

    /**
     * The row of [key] has seen its cached state reach what [request] read back, so the request
     * has nothing left to bridge. A newer or running request of [key] stays.
     */
    fun settle(key: K, request: SwitchRequest) {
        if (request.ended && state.value[key] == request) {
            watches.remove(key)?.cancel()
            forget(key, request)
        }
    }

    private fun end(key: K, before: Boolean?, readBack: Boolean?, cached: Flow<Boolean?>) {
        if (readBack == null || readBack == before) {
            state.update { it - key }
            return
        }
        val request = SwitchRequest(readBack, ended = true)
        state.update { it + (key to request) }
        // Registered before it starts, so a watch that ends at once also leaves the map.
        val watch = scope.launch(start = CoroutineStart.LAZY) {
            cached.catch { failure ->
                Timber.w(failure, "Cannot watch the cached state of a turned switch, show the cache")
                emit(null)
            }.first { it != readBack }
            if (watches[key] === coroutineContext.job) watches.remove(key)
            forget(key, request)
        }
        watches[key] = watch
        watch.start()
    }

    private fun forget(key: K, request: SwitchRequest) = state.update { requests ->
        if (requests[key] == request) requests - key else requests
    }

    private suspend fun Flow<Boolean?>.readOrNull(): Boolean? = catch { failure ->
        Timber.w(failure, "Cannot read the cached state of a turned switch")
        emit(null)
    }.first()
}
