/*
 * Copyright 2025 Blocker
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

package com.merxury.blocker.feature.ruledetail.impl.navigation

import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.navigation3.ListDetailSceneStrategy
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavKey
import com.merxury.blocker.core.designsystem.theme.IconThemingState
import com.merxury.blocker.core.navigation.Navigator
import com.merxury.blocker.core.ui.LocalSnackbarHostState
import com.merxury.blocker.feature.appdetail.api.navigation.navigateToAppDetail
import com.merxury.blocker.feature.ruledetail.api.navigation.RuleDetailNavKey
import com.merxury.blocker.feature.ruledetail.impl.OpenAppDetail
import com.merxury.blocker.feature.ruledetail.impl.RuleDetailScreen
import com.merxury.blocker.feature.ruledetail.impl.RuleDetailViewModel

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
fun EntryProviderScope<NavKey>.ruleDetailEntry(
    navigator: Navigator,
    updateIconThemingState: (IconThemingState) -> Unit = {},
) {
    entry<RuleDetailNavKey>(
        metadata = ListDetailSceneStrategy.detailPane(),
    ) { key ->
        val ruleId = key.ruleId
        val tab = key.tab
        RuleDetailScreen(
            snackbarHostState = LocalSnackbarHostState.current,
            onBackClick = { navigator.goBackFrom(key) },
            navigateToAppDetail = navigator.openAppDetail(),
            updateIconThemingState = updateIconThemingState,
            viewModel = hiltViewModel<RuleDetailViewModel, RuleDetailViewModel.Factory>(
                key = ruleId,
            ) { factory ->
                factory.create(ruleId, tab)
            },
        )
    }
}

/** Opens the detail screen of an app for its user. */
internal fun Navigator.openAppDetail(): OpenAppDetail = { packageName, userId ->
    navigateToAppDetail(packageName, userId = userId)
}
