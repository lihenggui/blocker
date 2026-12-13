// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.merxury.blocker.core.designsystem.component.BlockerWarningAlertDialog
import com.merxury.blocker.core.ui.R

/** Confirm before starting a restore that can change system components. */
@Composable
fun confirmSystemRuleImport(includesSystemApps: Boolean, onImport: () -> Unit): () -> Unit {
    var confirming by rememberSaveable(includesSystemApps) { mutableStateOf(false) }
    if (confirming) {
        BlockerWarningAlertDialog(
            title = stringResource(R.string.core_ui_system_import_title),
            text = stringResource(R.string.core_ui_system_import_message),
            onDismissRequest = { confirming = false },
            onConfirmRequest = onImport,
        )
    }
    return { if (includesSystemApps) confirming = true else onImport() }
}
