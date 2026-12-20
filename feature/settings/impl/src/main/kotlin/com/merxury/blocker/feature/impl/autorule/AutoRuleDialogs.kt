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

package com.merxury.blocker.feature.impl.autorule

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.merxury.blocker.core.designsystem.component.BlockerTextButton
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.feature.settings.api.R.plurals
import com.merxury.blocker.feature.settings.api.R.string

@Composable
internal fun AutoRuleDialogHost(
    dialog: AutoRuleDialog?,
    onDismiss: () -> Unit,
    onConfirmRisky: () -> Unit,
    onConfirmApplyNow: () -> Unit,
    onRecheckExtension: () -> Unit,
) {
    when (dialog) {
        null -> Unit

        is AutoRuleDialog.RiskConfirmation -> {
            val body = dialog.sideEffect?.takeIf { it.isNotBlank() }
                ?: stringResource(string.feature_settings_api_auto_rule_risk_default_body)
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(stringResource(string.feature_settings_api_auto_rule_risk_title, dialog.ruleName)) },
                text = { Text(body) },
                confirmButton = {
                    BlockerTextButton(onClick = onConfirmRisky) {
                        Text(stringResource(string.feature_settings_api_auto_rule_risk_confirm))
                    }
                },
                dismissButton = {
                    BlockerTextButton(onClick = onDismiss) {
                        Text(stringResource(android.R.string.cancel))
                    }
                },
            )
        }

        is AutoRuleDialog.ApplyNowConfirmation -> {
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(stringResource(string.feature_settings_api_auto_rule_apply_dialog_title)) },
                text = {
                    Text(
                        pluralStringResource(
                            plurals.feature_settings_api_auto_rule_apply_dialog_body,
                            dialog.selectedRuleCount,
                            dialog.selectedRuleCount,
                        ),
                    )
                },
                confirmButton = {
                    BlockerTextButton(onClick = onConfirmApplyNow) {
                        Text(stringResource(string.feature_settings_api_auto_rule_apply_confirm))
                    }
                },
                dismissButton = {
                    BlockerTextButton(onClick = onDismiss) {
                        Text(stringResource(android.R.string.cancel))
                    }
                },
            )
        }

        is AutoRuleDialog.ExtensionRequired -> {
            val bodyRes = if (dialog.status == SdkHookExtensionStatus.NotActive) {
                string.feature_settings_api_auto_rule_ext_dialog_not_active
            } else {
                string.feature_settings_api_auto_rule_ext_dialog_not_installed
            }
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(stringResource(string.feature_settings_api_auto_rule_ext_dialog_title)) },
                text = { Text(stringResource(bodyRes)) },
                confirmButton = {
                    BlockerTextButton(onClick = onRecheckExtension) {
                        Text(stringResource(string.feature_settings_api_auto_rule_ext_dialog_recheck))
                    }
                },
                dismissButton = {
                    BlockerTextButton(onClick = onDismiss) {
                        Text(stringResource(android.R.string.ok))
                    }
                },
            )
        }
    }
}
