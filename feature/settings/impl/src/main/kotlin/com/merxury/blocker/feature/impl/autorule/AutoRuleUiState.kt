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

import com.merxury.blocker.core.model.autorule.AutoBlockApplyProgress
import com.merxury.blocker.core.model.autorule.AutoBlockApplySummary
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus

/** Category filter sentinel for showing only currently selected auto-block rules. */
internal const val AUTO_RULE_FILTER_SELECTED = "_selected"

enum class AutoRuleCapability {
    COMPONENTS,
    INIT,
}

data class AutoRuleRowItem(
    val ruleId: String,
    val name: String,
    val iconUrl: String? = null,
    val company: String? = null,
    val category: String? = null,
    val capabilities: List<String> = emptyList(),
    val declaredComponentCount: Int = 0,
    val hasComponents: Boolean = false,
    val hasInitControl: Boolean = false,
    val safeToBlock: Boolean? = null,
    val sideEffect: String? = null,
    val blockComponents: Boolean = false,
    val blockInit: Boolean = false,
) {
    val isSelected: Boolean
        get() = blockComponents || blockInit
}

sealed interface AutoRuleDialog {
    data class RiskConfirmation(
        val ruleId: String,
        val ruleName: String,
        val sideEffect: String?,
        val capability: AutoRuleCapability,
    ) : AutoRuleDialog

    data class ExtensionRequired(
        val status: SdkHookExtensionStatus,
    ) : AutoRuleDialog

    data class ApplyNowConfirmation(
        val selectedRuleCount: Int,
    ) : AutoRuleDialog
}

sealed interface AutoRuleMessage {
    data class ApplyDone(val summary: AutoBlockApplySummary) : AutoRuleMessage
    data object ApplyNoneSelected : AutoRuleMessage
    data object BaselineFailed : AutoRuleMessage
    data object ExportSuccess : AutoRuleMessage
    data object ExportFailed : AutoRuleMessage
    data class ImportSuccess(val count: Int) : AutoRuleMessage
    data object ImportFailed : AutoRuleMessage
}

data class QueuedAutoRuleMessage(
    val id: Long,
    val message: AutoRuleMessage,
)

data class AutoRuleUiState(
    val isLoading: Boolean = true,
    val autoBlockEnabled: Boolean = false,
    val extensionStatus: SdkHookExtensionStatus = SdkHookExtensionStatus.Unknown,
    val searchQuery: String = "",
    val selectedCategory: String? = null,
    val availableCategories: List<String> = emptyList(),
    val rules: List<AutoRuleRowItem> = emptyList(),
    val selectedCount: Int = 0,
    val applying: AutoBlockApplyProgress? = null,
    val dialog: AutoRuleDialog? = null,
    val message: QueuedAutoRuleMessage? = null,
) {
    val isExtensionActive: Boolean
        get() = extensionStatus == SdkHookExtensionStatus.Ready ||
            extensionStatus == SdkHookExtensionStatus.OutOfScope
}
