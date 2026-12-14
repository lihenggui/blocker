// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.merxury.blocker.BlockDialogState
import com.merxury.blocker.R
import com.merxury.blocker.core.designsystem.component.BlockerTextButton

@Composable
internal fun ComponentBlockDialog(state: BlockDialogState?, onDecision: (BlockDialogState, Boolean) -> Unit) {
    if (state == null) return
    key(state) {
        BlockWarningDialog(state) { onDecision(state, it) }
    }
}

@Composable
private fun BlockWarningDialog(warning: BlockDialogState, answer: (Boolean) -> Unit) {
    val sync = warning.services.isNotEmpty()
    val title = when {
        warning.lookupFailed -> R.string.sync_check_failed_title
        !warning.batch -> R.string.block_sync_title
        sync -> R.string.skip_sync_title
        else -> R.string.block_system_title
    }
    val confirm = when {
        !warning.batch -> R.string.block_anyway
        sync -> R.string.skip_sync_continue
        else -> R.string.block_system_confirm
    }
    AlertDialog(
        onDismissRequest = { answer(false) },
        title = { Text(stringResource(title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (warning.lookupFailed) Text(stringResource(R.string.sync_check_failed_message))
                if (sync) {
                    Text(stringResource(R.string.block_sync_explanation))
                    if (warning.batch) {
                        Text(pluralStringResource(R.plurals.skip_sync_count, warning.total, warning.total, warning.services.size))
                    }
                    warning.services.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                if (warning.systemPackages.isNotEmpty()) {
                    Text(stringResource(R.string.block_system_explanation))
                    warning.systemPackages.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        },
        confirmButton = {
            if (warning.canContinue) {
                BlockerTextButton(onClick = { answer(true) }) { Text(stringResource(confirm)) }
            }
        },
        dismissButton = {
            BlockerTextButton(onClick = { answer(false) }) {
                Text(stringResource(if (warning.canContinue) android.R.string.cancel else android.R.string.ok))
            }
        },
    )
}
