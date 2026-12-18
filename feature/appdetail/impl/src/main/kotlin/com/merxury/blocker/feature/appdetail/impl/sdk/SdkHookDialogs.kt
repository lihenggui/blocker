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

package com.merxury.blocker.feature.appdetail.impl.sdk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.merxury.blocker.core.designsystem.component.BlockerTextButton
import com.merxury.blocker.core.designsystem.icon.BlockerIcons
import com.merxury.blocker.feature.appdetail.api.R.string
import com.merxury.blocker.feature.appdetail.impl.SdkHookDialog

/**
 * Tonal banner shown at the top of the SDK tab only when the Extension Pack is active but the
 * current target app has not yet been selected in Vector/LSPosed scope.
 */
@Composable
internal fun SdkHookOutOfScopeBanner(
    appLabel: String,
    onRecheck: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("app:sdkScopeBanner"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = BlockerIcons.Info,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = stringResource(string.feature_appdetail_api_sdk_hook_out_of_scope_title),
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stringResource(string.feature_appdetail_api_sdk_hook_out_of_scope_message, appLabel),
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                BlockerTextButton(onClick = onRecheck) {
                    Text(text = stringResource(string.feature_appdetail_api_sdk_hook_recheck))
                }
            }
        }
    }
}

/** On-demand guidance dialog shown when toggling an SDK initialization switch cannot proceed. */
@Composable
internal fun SdkHookStatusDialog(
    dialog: SdkHookDialog,
    appLabel: String,
    onDismiss: () -> Unit,
    onOpenDownload: () -> Unit,
    onRecheck: () -> Unit,
) {
    val title = when (dialog) {
        SdkHookDialog.NotInstalled -> stringResource(string.feature_appdetail_api_sdk_hook_install_title)
        SdkHookDialog.NotActive -> stringResource(string.feature_appdetail_api_sdk_hook_not_active_title)
        SdkHookDialog.OutOfScope -> stringResource(string.feature_appdetail_api_sdk_hook_out_of_scope_title)
        SdkHookDialog.Untrusted -> stringResource(string.feature_appdetail_api_sdk_hook_untrusted_title)
        SdkHookDialog.Incompatible -> stringResource(string.feature_appdetail_api_sdk_hook_incompatible_title)
        SdkHookDialog.RemotePrefsUnavailable -> stringResource(string.feature_appdetail_api_sdk_hook_remote_prefs_title)
        SdkHookDialog.UnsupportedProfile -> stringResource(string.feature_appdetail_api_sdk_hook_unsupported_profile_title)
    }
    val body = when (dialog) {
        SdkHookDialog.NotInstalled -> stringResource(string.feature_appdetail_api_sdk_hook_install_message)
        SdkHookDialog.NotActive -> stringResource(string.feature_appdetail_api_sdk_hook_not_active_message, appLabel)
        SdkHookDialog.OutOfScope -> stringResource(string.feature_appdetail_api_sdk_hook_out_of_scope_message, appLabel)
        SdkHookDialog.Untrusted -> stringResource(string.feature_appdetail_api_sdk_hook_untrusted_message)
        SdkHookDialog.Incompatible -> stringResource(string.feature_appdetail_api_sdk_hook_incompatible_message)
        SdkHookDialog.RemotePrefsUnavailable -> stringResource(string.feature_appdetail_api_sdk_hook_remote_prefs_message)
        SdkHookDialog.UnsupportedProfile -> stringResource(string.feature_appdetail_api_sdk_hook_unsupported_profile_message)
    }
    val scrollState = rememberScrollState()
    val offersDownload = dialog == SdkHookDialog.NotInstalled ||
        dialog == SdkHookDialog.Untrusted ||
        dialog == SdkHookDialog.Incompatible

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = title) },
        text = {
            Text(
                text = body,
                modifier = Modifier.verticalScroll(scrollState),
            )
        },
        confirmButton = {
            when {
                offersDownload -> BlockerTextButton(
                    onClick = {
                        onDismiss()
                        onOpenDownload()
                    },
                ) {
                    Text(text = stringResource(string.feature_appdetail_api_sdk_hook_download))
                }

                dialog == SdkHookDialog.OutOfScope -> BlockerTextButton(
                    onClick = {
                        onDismiss()
                        onRecheck()
                    },
                ) {
                    Text(text = stringResource(string.feature_appdetail_api_sdk_hook_recheck))
                }

                else -> BlockerTextButton(onClick = onDismiss) {
                    Text(text = stringResource(id = android.R.string.ok))
                }
            }
        },
        dismissButton = if (offersDownload || dialog == SdkHookDialog.OutOfScope) {
            {
                BlockerTextButton(onClick = onDismiss) {
                    Text(
                        text = stringResource(
                            id = if (offersDownload) android.R.string.cancel else android.R.string.ok,
                        ),
                    )
                }
            }
        } else {
            null
        },
    )
}
