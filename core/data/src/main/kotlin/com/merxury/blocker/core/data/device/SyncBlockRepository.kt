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

import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.model.ifw.IfwResult
import com.merxury.blocker.core.privileged.withoutPermissionPrompts
import com.merxury.core.ifw.IfwStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onSubscription
import timber.log.Timber
import javax.inject.Inject

interface SyncBlockRepository {
    /** Unconditional blocks by file, including rules stored under a different package name. */
    val blocked: Flow<Map<String, SyncAdapterBlocks>>

    /** Remove just the displayed selectors from the latest rules. PM settings are independent. */
    suspend fun unblock(reviewed: Map<String, SyncAdapterBlocks>): Boolean
}

internal class LocalSyncBlockRepository @Inject constructor(
    private val store: IfwStore,
    private val adapters: SyncAdapterRepository,
    components: ComponentStatusRepository,
    @Dispatcher(IO) io: CoroutineDispatcher,
) : SyncBlockRepository {
    @OptIn(ExperimentalCoroutinesApi::class)
    override val blocked = components.firewallReadable.flatMapLatest { readable ->
        if (!readable) return@flatMapLatest flowOf(emptyMap())
        store.changes.onSubscription { emit("") }.mapLatest { changed ->
            // Coalesce the per-package writes of a batch before reading the directory again.
            if (changed.isNotEmpty()) delay(300)
            withoutPermissionPrompts { scan() }
        }
    }.distinctUntilChanged().flowOn(io)

    private suspend fun scan(): Map<String, SyncAdapterBlocks> {
        val files = when (val read = store.allRules()) {
            is IfwResult.Success -> read.value

            is IfwResult.Failure -> {
                Timber.w("Cannot check sync service blocks: %s", read.reason)
                return emptyMap()
            }
        }
        if (files.isEmpty()) return emptyMap()
        // A failed lookup still lets us show explicit sync action blocks. Never infer component names here.
        val sync = adapters.syncAdapters().orEmpty()
        return buildMap {
            for ((name, file) in files) {
                when (file) {
                    is IfwResult.Success -> {
                        val blocks = file.value.syncAdapterBlocks(sync)
                        if (!blocks.isEmpty) put(name, blocks)
                    }

                    is IfwResult.Failure -> Timber.w("Cannot check sync services in %s: %s", name, file.reason)
                }
            }
        }
    }

    override suspend fun unblock(reviewed: Map<String, SyncAdapterBlocks>): Boolean {
        var success = true
        for ((name, blocks) in reviewed) {
            val result = store.update(name, blocks::removeFrom)
            if (result is IfwResult.Failure) {
                Timber.w("Cannot remove sync service blocks in %s: %s", name, result.reason)
                success = false
            }
        }
        return success
    }
}
