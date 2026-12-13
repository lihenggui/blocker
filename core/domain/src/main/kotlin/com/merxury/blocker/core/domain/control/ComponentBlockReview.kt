// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.domain.control

import com.merxury.blocker.core.data.device.InstalledAppRepository
import com.merxury.blocker.core.data.device.SyncAdapterRepository
import com.merxury.blocker.core.data.device.syncAdapterBlocks
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.control.ControlRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** A decision applies only to this request, including its user and chosen control layers. */
class BlockWarning internal constructor(
    val batch: Boolean,
    val total: Int,
    val syncAdapters: Set<ComponentId>,
    val systemPackages: Set<String>,
    val lookupFailed: Boolean = false,
) {
    val canContinue: Boolean get() = !lookupFailed && (!batch || total > syncAdapters.size)
    internal val decision = CompletableDeferred<Boolean>()
}

/** Review the entire selection before splitting it into writes or opening an operation record. */
@Singleton
class ComponentBlockReview @Inject constructor(
    private val adapters: SyncAdapterRepository,
    private val apps: InstalledAppRepository,
) {
    private val lock = Mutex()
    private val current = MutableStateFlow<BlockWarning?>(null)
    val pending = current.asStateFlow()

    @Volatile
    internal var sessionId = 0L
        private set

    private val hosts = mutableSetOf<Any>()

    /** Activity ViewModels can overlap during relaunch or multi-window use. */
    @Synchronized
    fun attachHost(): AutoCloseable {
        val host = Any()
        hosts += host
        return AutoCloseable { detachHost(host) }
    }

    /** Retire visible, queued and still-preparing prompts when the last host goes away. */
    @Synchronized
    private fun detachHost(host: Any) {
        if (!hosts.remove(host) || hosts.isNotEmpty()) return
        sessionId++
        current.value?.decision?.complete(false)
    }

    fun answer(warning: BlockWarning, proceed: Boolean) {
        if (current.value === warning) warning.decision.complete(proceed && warning.canContinue)
    }

    suspend fun review(request: ControlRequest, batch: Boolean): ControlRequest = review(request, batch, sessionId)

    internal suspend fun review(request: ControlRequest, batch: Boolean, session: Long): ControlRequest {
        if (request.goal != ControlGoal.BLOCK || request.components.isEmpty()) return request
        val syncServices = request.syncAdapterBlocks(adapters) ?: run {
            ask(session, BlockWarning(batch, request.components.size, emptySet(), emptySet(), lookupFailed = true))
            throw CancellationException("Could not check sync services")
        }
        val selected = if (batch) request.components.distinctBy { it.id } else request.components
        val remaining = if (syncServices.isEmpty() || !batch) selected else selected.filterNot { it.id in syncServices }
        val system = if (batch && remaining.isNotEmpty()) {
            val packages = remaining.mapTo(hashSetOf()) { it.id.packageName }
            apps.apps(request.user).first().filter { it.isSystem && it.key.packageName in packages }
                .mapTo(sortedSetOf()) { it.key.packageName }
        } else {
            emptySet()
        }
        if (syncServices.isEmpty() && system.isEmpty()) return request.copy(components = selected)
        val accepted = ask(session, BlockWarning(batch, selected.size, syncServices, system))
        if (!accepted) throw CancellationException("Component block cancelled")
        return request.copy(components = remaining)
    }

    private suspend fun ask(session: Long, warning: BlockWarning): Boolean = lock.withLock {
        synchronized(this) {
            if (session != sessionId) return false
            current.value = warning
        }
        try {
            warning.decision.await()
        } finally {
            current.value = null
        }
    }
}
