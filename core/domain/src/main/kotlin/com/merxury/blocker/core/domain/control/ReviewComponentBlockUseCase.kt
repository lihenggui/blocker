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
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/** The risks found before a change. A batch always excludes sync adapters, even after approval. */
class BlockWarning internal constructor(
    val batch: Boolean,
    val total: Int,
    val syncAdapters: Set<ComponentId>,
    val systemPackages: Set<String>,
    val lookupFailed: Boolean = false,
) {
    val canContinue: Boolean get() = !lookupFailed && (!batch || total > syncAdapters.size)
}

typealias ConfirmBlock = suspend (BlockWarning) -> Boolean

/** Capture the confirmation for this operation before its components are loaded. */
fun interface BlockConfirmationProvider {
    fun forRequest(): ConfirmBlock
}

/** Apply the blocking policy to the entire selection before recording or writing any change. */
class ReviewComponentBlockUseCase @Inject constructor(
    private val adapters: SyncAdapterRepository,
    private val apps: InstalledAppRepository,
    private val confirmations: BlockConfirmationProvider,
) {
    internal fun confirmationForRequest(): ConfirmBlock = confirmations.forRequest()

    internal suspend operator fun invoke(request: ControlRequest, batch: Boolean, confirm: ConfirmBlock): ControlRequest {
        if (request.goal != ControlGoal.BLOCK || request.components.isEmpty()) return request
        val syncServices = request.syncAdapterBlocks(adapters) ?: run {
            confirm(BlockWarning(batch, request.components.size, emptySet(), emptySet(), lookupFailed = true))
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
        val warning = BlockWarning(batch, selected.size, syncServices, system)
        if (!confirm(warning) || !warning.canContinue) throw CancellationException("Component block cancelled")
        return request.copy(components = remaining)
    }
}
