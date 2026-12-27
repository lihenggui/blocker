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

package com.merxury.blocker.feature.history.impl.navigation

import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffoldRole
import androidx.compose.material3.adaptive.layout.PaneAdaptedValue
import androidx.compose.material3.adaptive.navigation3.ListDetailSceneStrategy
import androidx.compose.material3.adaptive.navigation3.LocalListDetailSceneScope
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavKey
import com.merxury.blocker.core.navigation.Navigator
import com.merxury.blocker.feature.history.api.navigation.HistoryNavKey
import com.merxury.blocker.feature.history.api.navigation.HistoryOperationNavKey
import com.merxury.blocker.feature.history.api.navigation.navigateToHistoryOperation
import com.merxury.blocker.feature.history.impl.HistoryOperationRoute
import com.merxury.blocker.feature.history.impl.HistoryOperationViewModel
import com.merxury.blocker.feature.history.impl.HistoryRoute

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
fun EntryProviderScope<NavKey>.historyEntry(navigator: Navigator) {
    entry<HistoryNavKey>(metadata = ListDetailSceneStrategy.listPane()) { key ->
        val selected = navigator.state.currentKey as? HistoryOperationNavKey
        HistoryRoute(
            selectedOperationId = selected?.id,
            // The selected operation is current while the list is shown beside it.
            navigateBack = { navigator.goBackFrom(selected ?: key) },
            onOperationClick = { id ->
                if (id != selected?.id) {
                    if (selected != null) navigator.goBack()
                    navigator.navigateToHistoryOperation(id)
                }
            },
        )
    }
    entry<HistoryOperationNavKey>(metadata = ListDetailSceneStrategy.detailPane()) { key ->
        // The operation is only reached from the history list, so an expanded list pane is that list.
        val scaffoldValue = LocalListDetailSceneScope.current?.scaffoldTransitionScope?.scaffoldStateTransition?.targetState
        val listIsVisible = scaffoldValue?.get(ListDetailPaneScaffoldRole.List) == PaneAdaptedValue.Expanded
        HistoryOperationRoute(
            viewModel = hiltViewModel<HistoryOperationViewModel, HistoryOperationViewModel.Factory> { it.create(key.id) },
            navigateBack = { navigator.goBackFrom(key) },
            showBackButton = !listIsVisible,
        )
    }
}
