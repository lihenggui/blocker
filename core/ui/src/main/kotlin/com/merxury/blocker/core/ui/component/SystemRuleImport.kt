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
