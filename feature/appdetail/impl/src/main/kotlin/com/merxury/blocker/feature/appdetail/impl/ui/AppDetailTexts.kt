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

package com.merxury.blocker.feature.appdetail.impl.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.ui.control.withAccessHint
import com.merxury.blocker.core.ui.profile.ProfileLabel
import com.merxury.blocker.feature.appdetail.api.R.string
import com.merxury.blocker.feature.appdetail.impl.ActionFailure
import com.merxury.blocker.feature.appdetail.impl.ListMessage
import com.merxury.blocker.core.ui.R.string as uiString

/** What a snackbar says about [this] message: one line, and how to get access when its lack was the cause. */
@Composable
internal fun ListMessage.text(): String = when (this) {
    is ListMessage.RefreshFailed -> withAccessHint(stringResource(string.feature_appdetail_api_refresh_failed), needsAccess)
    is ListMessage.LaunchFailed -> withAccessHint(stringResource(uiString.core_ui_launch_failed, name), needsAccess)
    is ListMessage.StopFailed -> withAccessHint(stringResource(uiString.core_ui_stop_failed, name), needsAccess)
    ListMessage.GrantFailed -> stringResource(uiString.core_ui_grant_failed)
    ListMessage.AccessCheckFailed -> stringResource(string.feature_appdetail_api_access_not_checked)
    is ListMessage.SdkHookRestartRequired -> stringResource(uiString.core_ui_sdk_hook_restart_required)
    is ListMessage.SdkHookAppliesOnNextStart -> stringResource(uiString.core_ui_sdk_hook_next_start)
    ListMessage.SdkHookFailed -> stringResource(uiString.core_ui_sdk_hook_failed)
    ListMessage.SdkHookForceStopped -> stringResource(uiString.core_ui_sdk_hook_force_stopped)
    ListMessage.SdkHookForceStopFailed -> stringResource(uiString.core_ui_sdk_hook_force_stop_failed)
}

/** Whether granting root or Shizuku access would let [this] work, which the message offers. */
internal val ListMessage.needsAccess: Boolean
    get() = when (this) {
        is ListMessage.RefreshFailed -> reason == ReadFailure.ChannelUnavailable || reason is ReadFailure.UserNotReachable

        is ListMessage.LaunchFailed -> reason == ActionFailure.NoAccess

        is ListMessage.StopFailed -> reason == ActionFailure.NoAccess

        ListMessage.GrantFailed,
        ListMessage.AccessCheckFailed,
        is ListMessage.SdkHookRestartRequired,
        is ListMessage.SdkHookAppliesOnNextStart,
        ListMessage.SdkHookFailed,
        ListMessage.SdkHookForceStopped,
        ListMessage.SdkHookForceStopFailed,
        -> false
    }

/** Why the app could not be read, as the user is told. */
@Composable
internal fun ReadFailure.text(): String = when (this) {
    is ReadFailure.PackageNotFound -> stringResource(string.feature_appdetail_api_not_installed)
    is ReadFailure.UserNotReachable -> stringResource(string.feature_appdetail_api_read_user_not_reachable)
    is ReadFailure.ManifestUnreadable -> stringResource(string.feature_appdetail_api_read_manifest_unreadable)
    ReadFailure.ChannelUnavailable -> stringResource(string.feature_appdetail_api_read_no_answer)
    is ReadFailure.RulesUnreadable -> stringResource(string.feature_appdetail_api_read_rules_unreadable)
}

/** The profile an app belongs to, as the header names it. */
@Composable
internal fun ProfileLabel.headerText(): String = when (this) {
    ProfileLabel.Personal -> stringResource(string.feature_appdetail_api_profile_personal)
    ProfileLabel.Work -> stringResource(string.feature_appdetail_api_profile_work)
    is ProfileLabel.Named -> name
    is ProfileLabel.Numbered -> stringResource(string.feature_appdetail_api_profile_user, id)
}
