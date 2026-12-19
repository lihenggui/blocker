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

package com.merxury.blocker.feature.appdetail.impl

import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.sdk.SdkHookAppState
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.ui.TabState
import com.merxury.blocker.core.ui.component.ComponentRow
import com.merxury.blocker.feature.appdetail.api.navigation.AppDetailTabs
import java.io.File

/**
 * The component lists of one app for one user, with the tabs and selection around them.
 *
 * @property refreshFailure why the last refresh failed; null while one runs, after one succeeded and
 * before the first. [ReadFailure.PackageNotFound] means the app is not installed for the user.
 * @property accessCheckFailed whether nothing could be read because the privileged channel's first
 * access check did not settle
 * @property message something to tell once; see [ComponentListViewModel.onMessageShown]
 */
data class ComponentListUiState(
    val tabs: TabState<AppDetailTabs>,
    val components: ComponentsUiState = ComponentsUiState.Loading,
    val matchedRules: MatchedRulesUiState = MatchedRulesUiState.Loading,
    val isSelectionMode: Boolean = false,
    val selected: Set<ComponentId> = emptySet(),
    val isRefreshing: Boolean = false,
    val refreshFailure: ReadFailure? = null,
    val accessCheckFailed: Boolean = false,
    val message: ListMessage? = null,
    val sdkHook: SdkHookAppState = SdkHookAppState(),
    val sdkHookDialog: SdkHookDialog? = null,
)

/**
 * The components the batch actions of the selected tab act on: the rows it shows, or on the
 * matched rules tab every component the rules match, each once. None on the app info tab.
 */
internal fun ComponentListUiState.componentsOfSelectedPage(): List<ComponentId> = when (val tab = tabs.selectedItem) {
    AppDetailTabs.Sdk -> (matchedRules as? MatchedRulesUiState.Loaded)?.rules.orEmpty()
        .filter { it.metadataReadable }
        .flatMap { rule -> rule.rows.map { it.id } }
        .distinct()

    else -> (components as? ComponentsUiState.Loaded)?.components?.of(tab)?.map { it.id }.orEmpty()
}

sealed interface ComponentsUiState {
    /** Nothing is cached for the app yet and the first refresh has not finished. */
    data object Loading : ComponentsUiState

    /** The cached components, filtered by the search and sorted as the user chose. */
    data class Loaded(val components: AppComponents) : ComponentsUiState
}

/** The rows of one app by type, each list in the order shown. */
data class AppComponents(
    val receivers: List<ComponentRow> = emptyList(),
    val services: List<ComponentRow> = emptyList(),
    val activities: List<ComponentRow> = emptyList(),
    val providers: List<ComponentRow> = emptyList(),
) {
    /** The rows of [tab], or none for a tab that does not list components. */
    fun of(tab: AppDetailTabs): List<ComponentRow> = when (tab) {
        AppDetailTabs.Receiver -> receivers
        AppDetailTabs.Service -> services
        AppDetailTabs.Activity -> activities
        AppDetailTabs.Provider -> providers
        else -> emptyList()
    }
}

sealed interface MatchedRulesUiState {
    data object Loading : MatchedRulesUiState

    data class Loaded(val rules: List<MatchedRule>) : MatchedRulesUiState
}

/**
 * An identified SDK or matched general rule with the app's declared components.
 *
 * [rows] are components attributed exclusively to this entry and are acted on by batch controls.
 * [sharedRows] are components shared across multiple SDKs; users can inspect or toggle them
 * individually without including them in per-SDK or page-level batch actions.
 * [metadataReadable] is false when manifest declarations for this SDK could not be read.
 */
data class MatchedRule(
    val key: String,
    val ruleId: String?,
    val title: String,
    val icon: File?,
    val rows: List<ComponentRow>,
    val sharedRows: List<ComponentRow> = emptyList(),
    val metadataReadable: Boolean = true,
    val sdkId: String? = null,
    val hookSupported: Boolean = false,
    val category: String? = null,
) {
    /** True when the user can toggle at least one component or block SDK initialization. */
    val isControllable: Boolean
        get() = rows.isNotEmpty() || sharedRows.isNotEmpty() || hookSupported
}

/** On-demand guidance dialog shown when toggling an SDK switch cannot apply yet. */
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

sealed interface ListMessage {
    /** A refresh failed; the rows shown are the ones cached before. */
    data class RefreshFailed(val reason: ReadFailure) : ListMessage

    data class LaunchFailed(val name: String, val reason: ActionFailure) : ListMessage

    data class StopFailed(val name: String, val reason: ActionFailure) : ListMessage

    /** Asked for root or Shizuku, but the channel is still not ready. */
    data object GrantFailed : ListMessage

    /** The privileged channel's first access check did not settle, so nothing could be read. */
    data object AccessCheckFailed : ListMessage

    /** An SDK initialization switch change was saved; restarting the target app applies it. */
    data class SdkHookRestartRequired(val id: Long, val canForceStop: Boolean) : ListMessage

    /** Updating an SDK initialization switch failed. */
    data object SdkHookFailed : ListMessage

    /** Target app was force-stopped from the SDK hook snackbar. */
    data object SdkHookForceStopped : ListMessage

    /** Force-stopping the target app from the SDK hook snackbar failed. */
    data object SdkHookForceStopFailed : ListMessage
}

/** Why launching an activity, stopping a service or granting access failed, as the user is told. */
sealed interface ActionFailure {
    data object NoAccess : ActionFailure

    data object NotPermitted : ActionFailure

    data object NotFound : ActionFailure

    data class SystemError(val message: String?) : ActionFailure
}
