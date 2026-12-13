// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.testing.repository.device

import com.merxury.blocker.core.data.device.SyncAdapterBlocks
import com.merxury.blocker.core.data.device.SyncBlockRepository
import kotlinx.coroutines.flow.MutableStateFlow

class FakeSyncBlockRepository : SyncBlockRepository {
    override val blocked = MutableStateFlow<Map<String, SyncAdapterBlocks>>(emptyMap())
    var canWrite = true

    override suspend fun unblock(reviewed: Map<String, SyncAdapterBlocks>): Boolean {
        if (canWrite) blocked.value -= reviewed.keys
        return canWrite
    }
}
