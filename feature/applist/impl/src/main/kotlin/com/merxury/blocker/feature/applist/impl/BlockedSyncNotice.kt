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

package com.merxury.blocker.feature.applist.impl

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.merxury.blocker.core.data.device.SyncAdapterBlocks
import com.merxury.blocker.core.designsystem.component.BlockerOutlinedCard
import com.merxury.blocker.core.designsystem.component.BlockerTextButton
import com.merxury.blocker.feature.applist.api.R.string

@Composable
internal fun BlockedSyncNotice(
    blocks: Map<String, SyncAdapterBlocks>,
    action: SyncAction,
    onUnblock: (Map<String, SyncAdapterBlocks>) -> Unit,
) {
    if (blocks.isEmpty()) return
    var reviewing by rememberSaveable(blocks) { mutableStateOf(false) }
    val title = stringResource(string.feature_applist_api_sync_blocked)
    BlockerOutlinedCard(
        onClick = { if (action == SyncAction.IDLE) reviewing = true },
        color = MaterialTheme.colorScheme.errorContainer,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onErrorContainer)
            Text(
                stringResource(string.feature_applist_api_review_sync_blocks),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
        }
    }
    if (reviewing) {
        AlertDialog(
            onDismissRequest = { reviewing = false },
            title = { Text(title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(string.feature_applist_api_sync_block_detail))
                    blocks.toSortedMap().forEach { (name, entries) ->
                        Text("$name.xml", style = MaterialTheme.typography.labelLarge)
                        if (entries.allAdapters) Text(stringResource(string.feature_applist_api_all_sync))
                        entries.components.forEach { Text(it.flatten(), style = MaterialTheme.typography.bodySmall) }
                    }
                }
            },
            confirmButton = {
                BlockerTextButton(onClick = {
                    reviewing = false
                    onUnblock(blocks)
                }) { Text(stringResource(string.feature_applist_api_unblock_sync)) }
            },
            dismissButton = {
                BlockerTextButton(onClick = { reviewing = false }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}
