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

package com.merxury.blocker.core.ui.sdkhook

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import com.merxury.blocker.core.designsystem.component.BlockerListItemDefaults
import com.merxury.blocker.core.designsystem.component.BlockerSwitch
import com.merxury.blocker.core.designsystem.component.BlockerTextButton
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.ui.R.string
import timber.log.Timber

private const val BLOCKER_RELEASES_URL = "https://github.com/lihenggui/blocker/releases/latest"

/** On-demand guidance dialog shown when toggling an SDK initialization switch cannot apply yet. */
enum class SdkHookDialog {
    NotInstalled,
    NotActive,
    OutOfScope,
    Untrusted,
    Incompatible,
    RemotePrefsUnavailable,
    UnsupportedProfile,
    ;

    companion object {
        fun fromStatus(status: SdkHookExtensionStatus): SdkHookDialog? = when (status) {
            SdkHookExtensionStatus.NotInstalled -> NotInstalled

            SdkHookExtensionStatus.NotActive -> NotActive

            SdkHookExtensionStatus.OutOfScope -> OutOfScope

            SdkHookExtensionStatus.Untrusted -> Untrusted

            SdkHookExtensionStatus.Incompatible -> Incompatible

            SdkHookExtensionStatus.RemotePrefsUnavailable -> RemotePrefsUnavailable

            SdkHookExtensionStatus.UnsupportedProfile -> UnsupportedProfile

            SdkHookExtensionStatus.Ready,
            SdkHookExtensionStatus.StorageFailed,
            SdkHookExtensionStatus.Unknown,
            -> null
        }
    }
}

/**
 * Builds a single-line styled subtitle for SDK / matched app rows, highlighting an active
 * blocked-initialization state in the primary theme color.
 */
@Composable
fun buildSdkControlSubtitle(
    componentCount: Int,
    blockedCount: Int,
    hasHook: Boolean,
    initBlocked: Boolean,
    extraParts: List<String> = emptyList(),
    fallbackText: String? = null,
): AnnotatedString {
    val blockedRatio = if (componentCount > 0) {
        stringResource(string.core_ui_sdk_blocked_ratio, blockedCount, componentCount)
    } else {
        null
    }
    val initLabel = if (hasHook) {
        stringResource(
            if (initBlocked) {
                string.core_ui_sdk_hook_init_blocked
            } else {
                string.core_ui_sdk_hook_init_control
            },
        )
    } else {
        null
    }
    val highlightColor = MaterialTheme.colorScheme.primary
    return buildAnnotatedString {
        var hasContent = false
        fun appendSeparator() {
            if (hasContent) append(" · ")
            hasContent = true
        }
        if (blockedRatio != null) {
            appendSeparator()
            append(blockedRatio)
        }
        extraParts.forEach { part ->
            if (part.isNotEmpty()) {
                appendSeparator()
                append(part)
            }
        }
        if (initLabel != null) {
            appendSeparator()
            if (initBlocked) {
                withStyle(SpanStyle(color = highlightColor, fontWeight = FontWeight.SemiBold)) {
                    append(initLabel)
                }
            } else {
                append(initLabel)
            }
        }
        if (!hasContent && !fallbackText.isNullOrEmpty()) {
            append(fallbackText)
        }
    }
}

/** Switch row controlling whether an SDK is allowed to initialize via Blocker Extension Pack. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SdkInitToggleItem(
    sdkTitle: String,
    checked: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(string.core_ui_sdk_hook_allow_init)
    val switchDescription = stringResource(string.core_ui_sdk_hook_switch_desc, sdkTitle)
    SegmentedListItem(
        onClick = { onToggle(!checked) },
        enabled = enabled,
        shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
        colors = BlockerListItemDefaults.segmentedColors(),
        modifier = modifier
            .testTag(testTag)
            .semantics(mergeDescendants = true) {
                role = Role.Switch
                toggleableState = ToggleableState(checked)
                contentDescription = switchDescription
            },
        trailingContent = {
            BlockerSwitch(
                checked = checked,
                enabled = enabled,
                onCheckedChange = null,
            )
        },
    ) {
        Text(text = label)
    }
}

/** On-demand guidance dialog shown when toggling an SDK initialization switch cannot proceed. */
@Composable
fun SdkHookStatusDialog(
    dialog: SdkHookDialog,
    appLabel: String,
    onDismiss: () -> Unit,
    onOpenDownload: () -> Unit,
    onRecheck: () -> Unit,
) {
    val title = when (dialog) {
        SdkHookDialog.NotInstalled -> stringResource(string.core_ui_sdk_hook_install_title)
        SdkHookDialog.NotActive -> stringResource(string.core_ui_sdk_hook_not_active_title)
        SdkHookDialog.OutOfScope -> stringResource(string.core_ui_sdk_hook_out_of_scope_title)
        SdkHookDialog.Untrusted -> stringResource(string.core_ui_sdk_hook_untrusted_title)
        SdkHookDialog.Incompatible -> stringResource(string.core_ui_sdk_hook_incompatible_title)
        SdkHookDialog.RemotePrefsUnavailable -> stringResource(string.core_ui_sdk_hook_remote_prefs_title)
        SdkHookDialog.UnsupportedProfile -> stringResource(string.core_ui_sdk_hook_unsupported_profile_title)
    }
    val body = when (dialog) {
        SdkHookDialog.NotInstalled -> stringResource(string.core_ui_sdk_hook_install_message)
        SdkHookDialog.NotActive -> stringResource(string.core_ui_sdk_hook_not_active_message, appLabel)
        SdkHookDialog.OutOfScope -> stringResource(string.core_ui_sdk_hook_out_of_scope_message, appLabel)
        SdkHookDialog.Untrusted -> stringResource(string.core_ui_sdk_hook_untrusted_message)
        SdkHookDialog.Incompatible -> stringResource(string.core_ui_sdk_hook_incompatible_message)
        SdkHookDialog.RemotePrefsUnavailable -> stringResource(string.core_ui_sdk_hook_remote_prefs_message)
        SdkHookDialog.UnsupportedProfile -> stringResource(string.core_ui_sdk_hook_unsupported_profile_message)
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
                    Text(text = stringResource(string.core_ui_sdk_hook_download))
                }

                dialog == SdkHookDialog.OutOfScope -> BlockerTextButton(
                    onClick = {
                        onDismiss()
                        onRecheck()
                    },
                ) {
                    Text(text = stringResource(string.core_ui_sdk_hook_recheck))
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

/** Opens the official Blocker Extension Pack releases page in the user's browser. */
fun Context.openSdkHookReleases() {
    try {
        startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(BLOCKER_RELEASES_URL))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    } catch (e: ActivityNotFoundException) {
        Timber.w(e, "No browser available to open %s", BLOCKER_RELEASES_URL)
    }
}
