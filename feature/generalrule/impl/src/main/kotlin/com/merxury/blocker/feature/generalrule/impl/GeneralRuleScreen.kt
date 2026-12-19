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

package com.merxury.blocker.feature.generalrule.impl

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.merxury.blocker.core.designsystem.component.BlockerAppTopBarMenu
import com.merxury.blocker.core.designsystem.component.BlockerErrorAlertDialog
import com.merxury.blocker.core.designsystem.component.BlockerFilterChip
import com.merxury.blocker.core.designsystem.component.BlockerTopAppBarWithProgress
import com.merxury.blocker.core.designsystem.component.BlockerWarningAlertDialog
import com.merxury.blocker.core.designsystem.component.DropDownMenuItem
import com.merxury.blocker.core.designsystem.component.PreviewThemes
import com.merxury.blocker.core.designsystem.icon.BlockerIcons
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.ui.LocalSnackbarHostState
import com.merxury.blocker.core.ui.ProcessingProgressSnackbar
import com.merxury.blocker.core.ui.control.ControlMessageSnackbar
import com.merxury.blocker.core.ui.data.UiMessage
import com.merxury.blocker.core.ui.previewparameter.RuleListPreviewParameterProvider
import com.merxury.blocker.core.ui.rule.GeneralRulesList
import com.merxury.blocker.core.ui.rule.SDK_CATEGORY_ORDER
import com.merxury.blocker.core.ui.rule.sdkCategoryLabelRes
import com.merxury.blocker.core.ui.screen.ErrorScreen
import com.merxury.blocker.core.ui.screen.LoadingScreen
import com.merxury.blocker.core.ui.R.string as uistring
import com.merxury.blocker.feature.generalrule.api.R.string as generalruleString

@Composable
fun GeneralRulesScreen(
    navigateToRuleDetail: (String) -> Unit,
    modifier: Modifier = Modifier,
    showTopBar: Boolean = true,
    title: String? = null,
    highlightSelectedRule: Boolean = false,
    viewModel: GeneralRulesViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.keepFresh() }
    }
    Box(modifier = modifier) {
        GeneralRulesScreen(
            showTopBar = showTopBar,
            title = title,
            highlightSelectedRule = highlightSelectedRule,
            uiState = uiState.rules,
            isProcessing = uiState.batch != null,
            navigateToRuleDetail = {
                viewModel.onRuleClick(it)
                navigateToRuleDetail(it)
            },
            onBlockAllClick = { viewModel.controlAllComponents(false) },
            onEnableAllClick = { viewModel.controlAllComponents(true) },
        )
        ProcessingProgressSnackbar(
            progress = uiState.batch,
            onDismiss = {},
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
    ControlMessageSnackbar(
        messages = uiState.messages,
        snackbarHostState = LocalSnackbarHostState.current,
        onShow = viewModel::onMessageShown,
        onGrantAccess = viewModel::grantAccess,
    )
    uiState.alert?.let { alert ->
        BlockerErrorAlertDialog(
            title = alert.title,
            text = alert.content.orEmpty(),
            onDismissRequest = viewModel::dismissAlert,
        )
    }
}

@Composable
fun GeneralRulesScreen(
    uiState: GeneralRuleUiState,
    modifier: Modifier = Modifier,
    showTopBar: Boolean = true,
    title: String? = null,
    highlightSelectedRule: Boolean = false,
    navigateToRuleDetail: (String) -> Unit = {},
    onBlockAllClick: () -> Unit = {},
    onEnableAllClick: () -> Unit = {},
    isProcessing: Boolean = false,
) {
    var showBlockAllDialog by rememberSaveable { mutableStateOf(false) }
    var showEnableAllDialog by rememberSaveable { mutableStateOf(false) }
    val topBarTitle = title ?: stringResource(id = generalruleString.feature_generalrule_api_sdk_trackers)
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.Top,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (showTopBar) {
            BlockerTopAppBarWithProgress(
                title = topBarTitle,
                progress = if (uiState is GeneralRuleUiState.Success) {
                    uiState.matchProgress
                } else {
                    null
                },
                actions = {
                    if (uiState is GeneralRuleUiState.Success) {
                        GeneralRulesMoreActionMenu(
                            enabled = uiState.batchActionsEnabled && !isProcessing,
                            onBlockAllClick = { showBlockAllDialog = true },
                            onEnableAllClick = { showEnableAllDialog = true },
                        )
                    }
                },
            )
        }
        when (uiState) {
            GeneralRuleUiState.Loading -> {
                LoadingScreen()
            }

            is GeneralRuleUiState.Success -> {
                var selectedCategory by rememberSaveable { mutableStateOf<String?>(null) }
                val availableCategories = remember(uiState.matchedRules, uiState.unmatchedRules) {
                    val present = buildSet {
                        uiState.matchedRules.forEach { it.category?.let(::add) }
                        uiState.unmatchedRules.forEach { it.category?.let(::add) }
                    }
                    SDK_CATEGORY_ORDER.filter { it in present }
                }
                val activeCategory = selectedCategory?.takeIf { it in availableCategories }
                if (availableCategories.isNotEmpty()) {
                    RuleCategoryFilterRow(
                        categories = availableCategories,
                        selectedCategory = activeCategory,
                        onSelectCategory = { selectedCategory = it },
                    )
                }
                val filteredMatched = remember(uiState.matchedRules, activeCategory) {
                    if (activeCategory == null) uiState.matchedRules else uiState.matchedRules.filter { it.category == activeCategory }
                }
                val filteredUnmatched = remember(uiState.unmatchedRules, activeCategory) {
                    if (activeCategory == null) uiState.unmatchedRules else uiState.unmatchedRules.filter { it.category == activeCategory }
                }
                GeneralRulesList(
                    matchedRules = filteredMatched,
                    unmatchedRules = filteredUnmatched,
                    highlightSelectedRule = highlightSelectedRule,
                    selectedRuleId = uiState.selectedRuleId,
                    onClick = navigateToRuleDetail,
                )
            }

            is GeneralRuleUiState.Error -> ErrorScreen(error = uiState.error)
        }
    }
    if (showBlockAllDialog) {
        BlockerWarningAlertDialog(
            title = stringResource(generalruleString.feature_generalrule_api_block_all_matched),
            text = stringResource(generalruleString.feature_generalrule_api_block_all_confirmation),
            onDismissRequest = { showBlockAllDialog = false },
            onConfirmRequest = {
                showBlockAllDialog = false
                onBlockAllClick()
            },
        )
    }
    if (showEnableAllDialog) {
        BlockerWarningAlertDialog(
            title = stringResource(generalruleString.feature_generalrule_api_enable_all_matched),
            text = stringResource(generalruleString.feature_generalrule_api_enable_all_confirmation),
            onDismissRequest = { showEnableAllDialog = false },
            onConfirmRequest = {
                showEnableAllDialog = false
                onEnableAllClick()
            },
        )
    }
}

@Composable
private fun RuleCategoryFilterRow(
    categories: List<String>,
    selectedCategory: String?,
    onSelectCategory: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyRow(
        modifier = modifier
            .fillMaxWidth()
            .testTag("rule:categoryFilter"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "all") {
            BlockerFilterChip(
                selected = selectedCategory == null,
                onSelectedChange = { onSelectCategory(null) },
                label = { Text(text = stringResource(id = uistring.core_ui_sdk_category_all)) },
            )
        }
        items(categories, key = { it }) { category ->
            val labelRes = sdkCategoryLabelRes(category) ?: return@items
            BlockerFilterChip(
                selected = selectedCategory == category,
                onSelectedChange = { checked -> onSelectCategory(if (checked) category else null) },
                label = { Text(text = stringResource(id = labelRes)) },
            )
        }
    }
}

@Composable
private fun GeneralRulesMoreActionMenu(
    enabled: Boolean,
    onBlockAllClick: () -> Unit,
    onEnableAllClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!enabled) return
    val items = listOf(
        DropDownMenuItem(
            generalruleString.feature_generalrule_api_block_all_matched,
            onBlockAllClick,
        ),
        DropDownMenuItem(
            generalruleString.feature_generalrule_api_enable_all_matched,
            onEnableAllClick,
        ),
    )
    BlockerAppTopBarMenu(
        modifier = modifier,
        menuIcon = BlockerIcons.MoreVert,
        menuIconDesc = uistring.core_ui_more_menu,
        menuList = items,
    )
}

@Composable
@PreviewThemes
private fun GeneralRuleScreenMatchProgressPreview(
    @PreviewParameter(RuleListPreviewParameterProvider::class)
    ruleList: List<GeneralRule>,
) {
    BlockerTheme {
        GeneralRulesScreen(
            uiState = GeneralRuleUiState.Success(
                matchedRules = ruleList.filter { it.matchedAppCount > 0 },
                unmatchedRules = ruleList.filter { it.matchedAppCount == 0 },
                matchProgress = 0.5F,
            ),
        )
    }
}

@Composable
@Preview
private fun GeneralRuleScreenMatchedCompletedPreview(
    @PreviewParameter(RuleListPreviewParameterProvider::class)
    ruleList: List<GeneralRule>,
) {
    BlockerTheme {
        GeneralRulesScreen(
            uiState = GeneralRuleUiState.Success(
                matchedRules = ruleList.filter { it.matchedAppCount > 0 },
                unmatchedRules = ruleList.filter { it.matchedAppCount == 0 },
                matchProgress = 1F,
            ),
        )
    }
}

@Composable
@Preview
private fun GeneralRuleScreenMatchStartPreview(
    @PreviewParameter(RuleListPreviewParameterProvider::class)
    ruleList: List<GeneralRule>,
) {
    BlockerTheme {
        GeneralRulesScreen(
            uiState = GeneralRuleUiState.Success(
                matchedRules = ruleList.filter { it.matchedAppCount > 0 },
                unmatchedRules = ruleList.filter { it.matchedAppCount == 0 },
                matchProgress = 0F,
            ),
        )
    }
}

@Composable
@PreviewThemes
private fun GeneralRuleScreenLoading() {
    BlockerTheme {
        Surface {
            GeneralRulesScreen(
                uiState = GeneralRuleUiState.Loading,
            )
        }
    }
}

@Composable
@PreviewThemes
private fun GeneralRuleScreenError() {
    BlockerTheme {
        Surface {
            GeneralRulesScreen(
                uiState = GeneralRuleUiState.Error(
                    error = UiMessage("Error"),
                ),
            )
        }
    }
}
