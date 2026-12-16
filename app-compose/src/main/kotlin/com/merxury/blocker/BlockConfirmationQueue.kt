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

package com.merxury.blocker

import com.merxury.blocker.core.domain.control.BlockConfirmationProvider
import com.merxury.blocker.core.domain.control.BlockWarning
import com.merxury.blocker.core.domain.control.ConfirmBlock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** Serializes confirmations from different screens without retaining their ViewModels. */
@Singleton
internal class BlockConfirmationQueue @Inject constructor() : BlockConfirmationProvider {
    private class Request(warning: BlockWarning) {
        val dialog = BlockDialogState(warning)
        val decision = CompletableDeferred<Boolean>()
    }

    private val lock = Mutex()
    private val hosts = mutableSetOf<Any>()
    private var session = Any()
    private val current = MutableStateFlow<Request?>(null)
    val pending = current.map { it?.dialog }

    @Synchronized
    fun attachHost(): AutoCloseable {
        val host = Any()
        hosts += host
        return AutoCloseable { detachHost(host) }
    }

    /** Retire queued and still-preparing requests only after the last activity ViewModel closes. */
    @Synchronized
    private fun detachHost(host: Any) {
        if (!hosts.remove(host) || hosts.isNotEmpty()) return
        session = Any()
        val request = current.value
        current.value = null
        request?.decision?.complete(false)
    }

    @Synchronized
    override fun forRequest(): ConfirmBlock {
        if (hosts.isEmpty()) return { false }
        val owner = session
        return { warning -> ask(owner, warning) }
    }

    @Synchronized
    fun answer(dialog: BlockDialogState, proceed: Boolean) {
        val request = current.value ?: return
        if (request.dialog === dialog) request.decision.complete(proceed && dialog.canContinue)
    }

    private suspend fun ask(owner: Any, warning: BlockWarning): Boolean = lock.withLock {
        val request = Request(warning)
        synchronized(this) {
            if (owner !== session || hosts.isEmpty()) return false
            current.value = request
        }
        try {
            request.decision.await()
        } finally {
            current.value = null
        }
    }
}
