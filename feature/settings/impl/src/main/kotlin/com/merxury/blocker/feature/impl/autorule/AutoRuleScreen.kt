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

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.merxury.blocker.core.designsystem.component.BlockerAppTopBarMenu
import com.merxury.blocker.core.designsystem.component.BlockerFilterChip
import com.merxury.blocker.core.designsystem.component.BlockerSearchTextField
import com.merxury.blocker.core.designsystem.component.BlockerSwitch
import com.merxury.blocker.core.designsystem.component.BlockerTextButton
import com.merxury.blocker.core.designsystem.component.BlockerTopAppBar
import com.merxury.blocker.core.designsystem.component.DropDownMenuItem
import com.merxury.blocker.core.designsystem.icon.BlockerIcons
import com.merxury.blocker.core.designsystem.theme.animateExpressiveItem
import com.merxury.blocker.core.model.autorule.AutoBlockApplyProgress
import com.merxury.blocker.core.ui.rule.SdkOrRuleIcon
import com.merxury.blocker.core.ui.rule.sdkCategoryLabelRes
import com.merxury.blocker.core.ui.rule.sdkRuleSubtitle
import com.merxury.blocker.core.ui.screen.LoadingScreen
import com.merxury.blocker.feature.settings.api.R.plurals
import com.merxury.blocker.feature.settings.api.R.string
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import com.merxury.blocker.core.ui.R.string as uiString

private const val EXPORT_FILE_NAME = "blocker-auto-rules.json"
private const val JSON_MIME_TYPE = "application/json"
private const val MAX_IMPORT_BYTES = 1_048_576

@Composable
internal fun AutoRuleRoute(
    onNavigationClick: () -> Unit,
    onHistoryClick: () -> Unit,
    snackbarHostState: SnackbarHostState,
    viewModel: AutoRuleViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()

    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch { viewModel.refreshExtensionStatus() }
            launch { viewModel.observeApplyCompletions() }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(JSON_MIME_TYPE),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    val json = viewModel.buildExportJson()
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                    } != null
                } catch (e: IOException) {
                    Timber.w(e, "Failed to write exported auto-block rules to %s", uri)
                    false
                } catch (e: SecurityException) {
                    Timber.w(e, "No permission to write exported auto-block rules to %s", uri)
                    false
                }
            }
            viewModel.onExportFinished(ok)
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val raw = withContext(Dispatchers.IO) {
                try {
                    context.contentResolver.openInputStream(uri)?.use(::readBoundedUtf8)
                } catch (e: IOException) {
                    Timber.w(e, "Failed to read imported auto-block rules from %s", uri)
                    null
                } catch (e: SecurityException) {
                    Timber.w(e, "No permission to read imported auto-block rules from %s", uri)
                    null
                }
            }
            viewModel.importRulesJson(raw)
        }
    }

    LaunchedEffect(uiState.message?.id) {
        val queued = uiState.message ?: return@LaunchedEffect
        val text = formatMessage(queued.message, resources)
        try {
            snackbarHostState.showSnackbar(message = text, duration = SnackbarDuration.Short)
        } finally {
            viewModel.onMessageShown(queued.id)
        }
    }

    val fileManagerRequired = stringResource(string.feature_settings_api_file_manager_required)
    AutoRuleScreen(
        uiState = uiState,
        onNavigationClick = onNavigationClick,
        onToggleMaster = viewModel::setAutoBlockEnabled,
        onSearchQueryChange = viewModel::onSearchQueryChange,
        onCategorySelect = viewModel::onCategorySelect,
        onToggleCapability = viewModel::onToggleCapability,
        onSelectSafeInCategory = viewModel::selectSafeInCurrentCategory,
        onClearCurrentCategory = viewModel::clearCurrentCategory,
        onApplyNowClick = viewModel::requestApplyNow,
        onExportClick = {
            try {
                exportLauncher.launch(EXPORT_FILE_NAME)
            } catch (e: ActivityNotFoundException) {
                Timber.e(e, "No file picker available to export auto-block rules")
                scope.launch { snackbarHostState.showSnackbar(fileManagerRequired) }
            }
        },
        onImportClick = {
            try {
                importLauncher.launch(arrayOf(JSON_MIME_TYPE, "text/plain", "*/*"))
            } catch (e: ActivityNotFoundException) {
                Timber.e(e, "No file picker available to import auto-block rules")
                scope.launch { snackbarHostState.showSnackbar(fileManagerRequired) }
            }
        },
        onHistoryClick = onHistoryClick,
    )

    AutoRuleDialogHost(
        dialog = uiState.dialog,
        onDismiss = viewModel::dismissDialog,
        onConfirmRisky = viewModel::confirmRiskyRule,
        onConfirmApplyNow = viewModel::confirmApplyNow,
        onRecheckExtension = viewModel::recheckExtensionStatus,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AutoRuleScreen(
    uiState: AutoRuleUiState,
    onNavigationClick: () -> Unit,
    onToggleMaster: (Boolean) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onCategorySelect: (String?) -> Unit,
    onToggleCapability: (AutoRuleRowItem, AutoRuleCapability) -> Unit,
    onSelectSafeInCategory: () -> Unit,
    onClearCurrentCategory: () -> Unit,
    onApplyNowClick: () -> Unit,
    onExportClick: () -> Unit,
    onImportClick: () -> Unit,
    onHistoryClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var searchOpen by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        modifier = modifier,
        topBar = {
            AutoRuleTopBar(
                searchOpen = searchOpen,
                searchQuery = uiState.searchQuery,
                applying = uiState.applying != null,
                onBackClick = {
                    if (searchOpen) {
                        searchOpen = false
                        onSearchQueryChange("")
                    } else {
                        onNavigationClick()
                    }
                },
                onOpenSearch = { searchOpen = true },
                onSearchQueryChange = onSearchQueryChange,
                onClearOrCloseSearch = {
                    if (uiState.searchQuery.isNotEmpty()) {
                        onSearchQueryChange("")
                    } else {
                        searchOpen = false
                    }
                },
                onApplyNowClick = onApplyNowClick,
                onSelectSafeClick = onSelectSafeInCategory,
                onClearCategoryClick = onClearCurrentCategory,
                onExportClick = onExportClick,
                onImportClick = onImportClick,
                onHistoryClick = onHistoryClick,
            )
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding),
        ) {
            if (uiState.isLoading) {
                LoadingScreen()
            } else {
                AutoRuleContent(
                    uiState = uiState,
                    onToggleMaster = onToggleMaster,
                    onCategorySelect = onCategorySelect,
                    onToggleCapability = onToggleCapability,
                    onSelectSafeInCategory = onSelectSafeInCategory,
                )
            }
            uiState.applying?.let { progress ->
                ApplyingProgressBanner(
                    progress = progress,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(16.dp),
                )
            }
        }
    }
}

@Composable
private fun AutoRuleTopBar(
    searchOpen: Boolean,
    searchQuery: String,
    applying: Boolean,
    onBackClick: () -> Unit,
    onOpenSearch: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onClearOrCloseSearch: () -> Unit,
    onApplyNowClick: () -> Unit,
    onSelectSafeClick: () -> Unit,
    onClearCategoryClick: () -> Unit,
    onExportClick: () -> Unit,
    onImportClick: () -> Unit,
    onHistoryClick: () -> Unit,
) {
    BlockerTopAppBar(
        title = {
            if (searchOpen) {
                InlineSearchField(
                    query = searchQuery,
                    onQueryChange = onSearchQueryChange,
                    onClear = onClearOrCloseSearch,
                )
            } else {
                Text(
                    text = stringResource(string.feature_settings_api_auto_rule_title),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        hasNavigationIcon = true,
        onNavigationClick = onBackClick,
        actions = {
            if (!searchOpen) {
                IconButton(onClick = onOpenSearch) {
                    Icon(
                        imageVector = BlockerIcons.Search,
                        contentDescription = stringResource(string.feature_settings_api_auto_rule_search_hint),
                    )
                }
            }
            BlockerAppTopBarMenu(
                menuIcon = BlockerIcons.MoreVert,
                menuIconDesc = uiString.core_ui_more_menu,
                menuList = listOf(
                    DropDownMenuItem(
                        textRes = string.feature_settings_api_auto_rule_apply_now,
                        onClick = onApplyNowClick,
                        enabled = !applying,
                    ),
                    DropDownMenuItem(
                        textRes = string.feature_settings_api_auto_rule_select_safe,
                        onClick = onSelectSafeClick,
                    ),
                    DropDownMenuItem(
                        textRes = string.feature_settings_api_auto_rule_clear_category,
                        onClick = onClearCategoryClick,
                    ),
                    DropDownMenuItem(
                        textRes = string.feature_settings_api_auto_rule_export,
                        onClick = onExportClick,
                    ),
                    DropDownMenuItem(
                        textRes = string.feature_settings_api_auto_rule_import,
                        onClick = onImportClick,
                    ),
                    DropDownMenuItem(
                        textRes = string.feature_settings_api_operation_history,
                        onClick = onHistoryClick,
                    ),
                ),
            )
        },
    )
}

@Composable
private fun InlineSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    onClear: () -> Unit,
) {
    BlockerSearchTextField(
        searchQuery = query,
        onSearchQueryChange = { next ->
            if (next.isEmpty() && query.isEmpty()) {
                onClear()
            } else {
                onQueryChange(next)
            }
        },
        onSearchTrigger = {},
        placeholder = {
            Text(
                text = stringResource(string.feature_settings_api_auto_rule_search_hint),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        modifier = Modifier
            .fillMaxWidth()
            .testTag("autoRule:searchInput"),
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AutoRuleContent(
    uiState: AutoRuleUiState,
    onToggleMaster: (Boolean) -> Unit,
    onCategorySelect: (String?) -> Unit,
    onToggleCapability: (AutoRuleRowItem, AutoRuleCapability) -> Unit,
    onSelectSafeInCategory: () -> Unit,
) {
    val itemColors = ListItemDefaults.segmentedColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    )
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("autoRule:list"),
        contentPadding = PaddingValues(bottom = 88.dp),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        item(key = "masterSwitch", contentType = "header") {
            Column {
                MasterSwitchCard(
                    checked = uiState.autoBlockEnabled,
                    onCheckedChange = onToggleMaster,
                )
                AnimatedVisibility(visible = !uiState.autoBlockEnabled) {
                    PausedHintBanner()
                }
                AutoRuleCategoryRow(
                    categories = uiState.availableCategories,
                    selectedCategory = uiState.selectedCategory,
                    selectedCount = uiState.selectedCount,
                    onSelectCategory = onCategorySelect,
                )
                ListMetaRow(
                    visibleCount = uiState.rules.size,
                    selectedCount = uiState.selectedCount,
                    showSelectSafe = uiState.selectedCategory != AUTO_RULE_FILTER_SELECTED && uiState.rules.isNotEmpty(),
                    onSelectSafe = onSelectSafeInCategory,
                )
            }
        }

        if (uiState.rules.isEmpty()) {
            item(key = "empty", contentType = "empty") {
                val emptyRes = if (uiState.selectedCategory == AUTO_RULE_FILTER_SELECTED) {
                    string.feature_settings_api_auto_rule_empty_selected
                } else {
                    string.feature_settings_api_auto_rule_empty_search
                }
                Text(
                    text = stringResource(emptyRes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 40.dp),
                )
            }
        } else {
            itemsIndexed(
                items = uiState.rules,
                key = { _, item -> item.ruleId },
                contentType = { _, _ -> "rule" },
            ) { index, item ->
                SegmentedListItem(
                    onClick = {
                        val defaultCap = if (item.hasComponents) AutoRuleCapability.COMPONENTS else AutoRuleCapability.INIT
                        onToggleCapability(item, defaultCap)
                    },
                    shapes = ListItemDefaults.segmentedShapes(index, uiState.rules.size),
                    colors = itemColors,
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .animateExpressiveItem(this),
                    leadingContent = {
                        SdkOrRuleIcon(
                            icon = item.iconUrl,
                            category = item.category,
                            contentDescription = item.name,
                            size = 44.dp,
                        )
                    },
                    supportingContent = {
                        AutoRuleItemBody(
                            item = item,
                            extensionActive = uiState.isExtensionActive,
                            onToggleCapability = onToggleCapability,
                        )
                    },
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = item.name,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (item.safeToBlock == false) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            ) {
                                Text(
                                    text = stringResource(string.feature_settings_api_auto_rule_caution_tag),
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        item(key = "bottomSpacer", contentType = "spacer") {
            Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.safeDrawing))
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MasterSwitchCard(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val containerColor by animateColorAsState(
        targetValue = if (checked) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "masterSwitchContainer",
    )
    val contentColor by animateColorAsState(
        targetValue = if (checked) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "masterSwitchContent",
    )
    Surface(
        onClick = { onCheckedChange(!checked) },
        shape = RoundedCornerShape(28.dp),
        color = containerColor,
        contentColor = contentColor,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics { role = Role.Switch }
            .testTag("autoRule:masterSwitch"),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.padding(start = 20.dp, end = 16.dp, top = 16.dp, bottom = 16.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(string.feature_settings_api_auto_rule_master_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(
                        if (checked) {
                            string.feature_settings_api_auto_rule_master_subtitle_on
                        } else {
                            string.feature_settings_api_auto_rule_master_subtitle_off
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor.copy(alpha = 0.85f),
                )
            }
            BlockerSwitch(
                checked = checked,
                onCheckedChange = null,
            )
        }
    }
}

@Composable
private fun PausedHintBanner() {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Icon(
                imageVector = BlockerIcons.Info,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = stringResource(string.feature_settings_api_auto_rule_paused_hint),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun AutoRuleCategoryRow(
    categories: List<String>,
    selectedCategory: String?,
    selectedCount: Int,
    onSelectCategory: (String?) -> Unit,
) {
    LazyRow(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("autoRule:categoryFilter"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "all") {
            BlockerFilterChip(
                selected = selectedCategory == null,
                onSelectedChange = { onSelectCategory(null) },
                label = { Text(stringResource(uiString.core_ui_sdk_category_all)) },
            )
        }
        item(key = AUTO_RULE_FILTER_SELECTED) {
            BlockerFilterChip(
                selected = selectedCategory == AUTO_RULE_FILTER_SELECTED,
                onSelectedChange = { checked ->
                    onSelectCategory(if (checked) AUTO_RULE_FILTER_SELECTED else null)
                },
                label = { Text(stringResource(string.feature_settings_api_auto_rule_filter_selected, selectedCount)) },
            )
        }
        items(categories, key = { it }) { category ->
            val labelRes = sdkCategoryLabelRes(category) ?: return@items
            BlockerFilterChip(
                selected = selectedCategory == category,
                onSelectedChange = { checked -> onSelectCategory(if (checked) category else null) },
                label = { Text(stringResource(labelRes)) },
            )
        }
    }
}

@Composable
private fun ListMetaRow(
    visibleCount: Int,
    selectedCount: Int,
    showSelectSafe: Boolean,
    onSelectSafe: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 12.dp, top = 2.dp, bottom = 4.dp),
    ) {
        Text(
            text = stringResource(string.feature_settings_api_auto_rule_list_meta, visibleCount, selectedCount),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (showSelectSafe) {
            BlockerTextButton(onClick = onSelectSafe) {
                Text(stringResource(string.feature_settings_api_auto_rule_select_safe))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AutoRuleItemBody(
    item: AutoRuleRowItem,
    extensionActive: Boolean,
    onToggleCapability: (AutoRuleRowItem, AutoRuleCapability) -> Unit,
) {
    val baseSubtitle = sdkRuleSubtitle(
        company = item.company,
        category = item.category,
        capabilities = item.capabilities,
    )
    val componentSuffix = if (item.declaredComponentCount > 0) {
        pluralStringResource(
            plurals.feature_settings_api_auto_rule_component_count,
            item.declaredComponentCount,
            item.declaredComponentCount,
        )
    } else {
        null
    }
    val subtitle = listOfNotNull(baseSubtitle, componentSuffix).joinToString(" · ")
    val toggleColors = ToggleButtonDefaults.colors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        checkedContainerColor = MaterialTheme.colorScheme.secondary,
        checkedContentColor = MaterialTheme.colorScheme.onSecondary,
    )

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (subtitle.isNotEmpty()) {
            Text(
                text = subtitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (item.hasComponents) {
                CapabilityToggleButton(
                    checked = item.blockComponents,
                    label = stringResource(string.feature_settings_api_auto_rule_capability_components),
                    outlinedHint = false,
                    colors = toggleColors,
                    onClick = { onToggleCapability(item, AutoRuleCapability.COMPONENTS) },
                )
            }
            if (item.hasInitControl) {
                val checked = item.blockInit && extensionActive
                val labelRes = if (extensionActive) {
                    string.feature_settings_api_auto_rule_capability_init
                } else {
                    string.feature_settings_api_auto_rule_capability_init_needs_ext
                }
                CapabilityToggleButton(
                    checked = checked,
                    label = stringResource(labelRes),
                    outlinedHint = !extensionActive,
                    colors = toggleColors,
                    onClick = { onToggleCapability(item, AutoRuleCapability.INIT) },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CapabilityToggleButton(
    checked: Boolean,
    label: String,
    outlinedHint: Boolean,
    colors: androidx.compose.material3.ToggleButtonColors,
    onClick: () -> Unit,
) {
    FilledTonalToggleButton(
        checked = checked,
        onCheckedChange = { onClick() },
        shapes = ToggleButtonDefaults.shapesFor(ToggleButtonDefaults.MinHeight),
        colors = if (outlinedHint) {
            ToggleButtonDefaults.colors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            colors
        },
        border = if (outlinedHint) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
        } else {
            null
        },
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
    ) {
        if (checked) {
            Icon(
                imageVector = BlockerIcons.CheckSmall,
                contentDescription = null,
                modifier = Modifier.size(ToggleButtonDefaults.IconSize),
            )
            Spacer(Modifier.width(ToggleButtonDefaults.IconSpacing))
        }
        Text(text = label, style = MaterialTheme.typography.labelLarge)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ApplyingProgressBanner(
    progress: AutoBlockApplyProgress,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shadowElevation = 6.dp,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            LoadingIndicator(
                modifier = Modifier.size(22.dp),
                color = MaterialTheme.colorScheme.inversePrimary,
            )
            Text(
                text = stringResource(
                    string.feature_settings_api_auto_rule_applying,
                    progress.done,
                    progress.total,
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

private fun formatMessage(
    message: AutoRuleMessage,
    resources: android.content.res.Resources,
): String = when (message) {
    AutoRuleMessage.ApplyNoneSelected ->
        resources.getString(string.feature_settings_api_auto_rule_apply_none_selected)

    AutoRuleMessage.BaselineFailed ->
        resources.getString(string.feature_settings_api_auto_rule_baseline_failed)

    AutoRuleMessage.ExportSuccess ->
        resources.getString(string.feature_settings_api_auto_rule_export_success)

    AutoRuleMessage.ExportFailed ->
        resources.getString(string.feature_settings_api_auto_rule_export_failed)

    is AutoRuleMessage.ImportSuccess ->
        resources.getQuantityString(plurals.feature_settings_api_auto_rule_import_success, message.count, message.count)

    AutoRuleMessage.ImportFailed ->
        resources.getString(string.feature_settings_api_auto_rule_import_failed)

    is AutoRuleMessage.ApplyDone -> {
        val summary = message.summary
        val outOfScopeNote = if (summary.outOfScopeInitApps > 0) {
            resources.getQuantityString(
                plurals.feature_settings_api_auto_rule_apply_done_out_of_scope,
                summary.outOfScopeInitApps,
                summary.outOfScopeInitApps,
            )
        } else {
            null
        }
        val partialFailureNote = if (summary.failedApps > 0 && summary.appsChanged > 0) {
            resources.getQuantityString(
                plurals.feature_settings_api_auto_rule_apply_done_failed_partial,
                summary.failedApps,
                summary.failedApps,
            )
        } else {
            null
        }
        val base = when {
            summary.failedApps > 0 && summary.appsChanged == 0 ->
                resources.getString(string.feature_settings_api_auto_rule_apply_failed)

            summary.componentsBlocked > 0 && summary.initBlocked > 0 ->
                resources.getString(
                    string.feature_settings_api_auto_rule_apply_done_both,
                    resources.getQuantityString(
                        plurals.feature_settings_api_auto_rule_apply_apps_count,
                        summary.appsChanged,
                        summary.appsChanged,
                    ),
                    resources.getQuantityString(
                        plurals.feature_settings_api_auto_rule_component_count,
                        summary.componentsBlocked,
                        summary.componentsBlocked,
                    ),
                    resources.getQuantityString(
                        plurals.feature_settings_api_auto_rule_apply_init_count,
                        summary.initBlocked,
                        summary.initBlocked,
                    ),
                )

            summary.componentsBlocked > 0 ->
                resources.getString(
                    string.feature_settings_api_auto_rule_apply_done_components,
                    resources.getQuantityString(
                        plurals.feature_settings_api_auto_rule_apply_apps_count,
                        summary.appsChanged,
                        summary.appsChanged,
                    ),
                    resources.getQuantityString(
                        plurals.feature_settings_api_auto_rule_component_count,
                        summary.componentsBlocked,
                        summary.componentsBlocked,
                    ),
                )

            summary.initBlocked > 0 ->
                resources.getString(
                    string.feature_settings_api_auto_rule_apply_done_init,
                    resources.getQuantityString(
                        plurals.feature_settings_api_auto_rule_apply_apps_count,
                        summary.appsChanged,
                        summary.appsChanged,
                    ),
                    resources.getQuantityString(
                        plurals.feature_settings_api_auto_rule_apply_init_count,
                        summary.initBlocked,
                        summary.initBlocked,
                    ),
                )

            outOfScopeNote != null -> outOfScopeNote

            else -> resources.getString(string.feature_settings_api_auto_rule_apply_done_none)
        }
        listOfNotNull(
            base,
            partialFailureNote,
            outOfScopeNote?.takeIf { it != base },
        ).joinToString(" · ")
    }
}

private fun readBoundedUtf8(stream: java.io.InputStream): String? {
    val buffer = ByteArray(8 * 1024)
    val output = java.io.ByteArrayOutputStream()
    var total = 0
    while (true) {
        val read = stream.read(buffer)
        if (read == -1) break
        total += read
        if (total > MAX_IMPORT_BYTES) return null
        output.write(buffer, 0, read)
    }
    return output.toString(Charsets.UTF_8.name())
}
