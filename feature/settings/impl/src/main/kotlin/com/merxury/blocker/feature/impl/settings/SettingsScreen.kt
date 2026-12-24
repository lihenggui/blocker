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

package com.merxury.blocker.feature.impl.settings

import android.Manifest.permission
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.merxury.blocker.core.designsystem.component.BlockerTopAppBar
import com.merxury.blocker.core.designsystem.theme.BlockerTheme
import com.merxury.blocker.core.designsystem.theme.supportsDynamicTheming
import com.merxury.blocker.core.model.data.ControllerType
import com.merxury.blocker.core.model.data.ControllerType.IFW
import com.merxury.blocker.core.model.data.UserEditableSettings
import com.merxury.blocker.core.model.preference.DarkThemeConfig
import com.merxury.blocker.core.model.preference.DarkThemeConfig.FOLLOW_SYSTEM
import com.merxury.blocker.core.model.preference.RuleServerProvider
import com.merxury.blocker.core.model.preference.RuleServerProvider.GITHUB
import com.merxury.blocker.core.rule.entity.RuleWorkResult
import com.merxury.blocker.core.rule.entity.RuleWorkType.EXPORT_BLOCKER_RULES
import com.merxury.blocker.core.rule.entity.RuleWorkType.EXPORT_IFW_RULES
import com.merxury.blocker.core.rule.entity.RuleWorkType.IMPORT_BLOCKER_RULES
import com.merxury.blocker.core.rule.entity.RuleWorkType.IMPORT_IFW_RULES
import com.merxury.blocker.core.rule.entity.RuleWorkType.IMPORT_MAT_RULES
import com.merxury.blocker.core.rule.entity.RuleWorkType.RESET_IFW
import com.merxury.blocker.core.rule.entity.RuleWorkType.RESET_PM
import com.merxury.blocker.core.rule.entity.resultMessage
import com.merxury.blocker.core.ui.BlockerSettingItem
import com.merxury.blocker.core.ui.ItemHeader
import com.merxury.blocker.core.ui.component.confirmSystemRuleImport
import com.merxury.blocker.core.ui.profile.text
import com.merxury.blocker.core.ui.screen.LoadingScreen
import com.merxury.blocker.feature.impl.settings.SettingsUiState.Loading
import com.merxury.blocker.feature.impl.settings.SettingsUiState.Success
import com.merxury.blocker.feature.impl.settings.item.AppListSettings
import com.merxury.blocker.feature.impl.settings.item.BackupSettings
import com.merxury.blocker.feature.impl.settings.item.BlockerRulesSettings
import com.merxury.blocker.feature.impl.settings.item.BlockerSettings
import com.merxury.blocker.feature.impl.settings.item.IfwRulesSettings
import com.merxury.blocker.feature.impl.settings.item.PmRulesSettings
import com.merxury.blocker.feature.impl.settings.item.ThemeSettings
import com.merxury.blocker.feature.settings.api.R.plurals
import com.merxury.blocker.feature.settings.api.R.string
import kotlinx.coroutines.flow.withIndex
import kotlinx.coroutines.launch
import timber.log.Timber
import com.merxury.blocker.core.rule.R.string as CoreRuleR

@Composable
fun SettingsScreen(
    onNavigationClick: () -> Unit,
    snackbarHostState: SnackbarHostState,
    onHistoryClick: () -> Unit,
    onAutoRuleClick: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val settingsUiState by viewModel.settingsUiState.collectAsStateWithLifecycle()
    val events = remember(viewModel) { viewModel.eventFlow.withIndex() }
    val event by events.collectAsStateWithLifecycle(initialValue = null)
    val coroutineScope = rememberCoroutineScope()
    val getMatFileResult = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), viewModel::importMyAndroidToolsRules)
    val fileManagerRequired = stringResource(string.feature_settings_api_file_manager_required)
    val pickMatFile: () -> Unit = {
        try {
            getMatFileResult.launch(arrayOf("*/*"))
        } catch (e: ActivityNotFoundException) {
            Timber.e(e, "No activity found to handle the OpenDocument() intent")
            viewModel.importMyAndroidToolsRules(null)
            coroutineScope.launch {
                snackbarHostState.showSnackbar(fileManagerRequired, duration = SnackbarDuration.Short)
            }
        }
    }
    (settingsUiState as? Success)?.ruleDialog?.let { dialog ->
        SettingsRuleDialog(
            dialog = dialog,
            onConfirm = { viewModel.confirmRuleAction(pickMatFile) },
            onChooseBackup = viewModel::chooseBackup,
            onDismiss = viewModel::dismissRuleDialog,
        )
    }
    SettingsScreen(
        onNavigationClick = onNavigationClick,
        onHistoryClick = onHistoryClick,
        onAutoRuleClick = onAutoRuleClick,
        uiState = settingsUiState,
        snackbarHostState = snackbarHostState,
        onChangeControllerType = viewModel::updateControllerType,
        onChangeRuleServerProvider = viewModel::updateRuleServerProvider,
        onChangeAppDisplayLanguage = viewModel::updateAppDisplayLanguage,
        onChangeLibDisplayLanguage = viewModel::updateLibDisplayLanguage,
        onChangeDynamicColorPreference = viewModel::updateDynamicColorPreference,
        onChangeDarkThemeConfig = viewModel::updateDarkThemeConfig,
        onChangeShowSystemApps = viewModel::updateShowSystemApp,
        onChangeShowServiceInfo = viewModel::updateShowServiceInfo,
        onChangeBackupSystemApp = viewModel::updateBackupSystemApp,
        onChangeRestoreSystemApp = viewModel::updateRestoreSystemApp,
        onChangeRuleBackupFolder = viewModel::updateRuleBackupFolder,
        importRules = { viewModel.startRuleAction(SettingsRuleAction.IMPORT) },
        exportRules = { viewModel.startRuleAction(SettingsRuleAction.EXPORT) },
        importIfwRules = viewModel::importIfwRules,
        exportIfwRules = viewModel::exportIfwRules,
        resetIfwRules = viewModel::requestResetIfwRules,
        resetPmRules = { viewModel.startRuleAction(SettingsRuleAction.RESET_PM) },
        importMatRules = { viewModel.startRuleAction(SettingsRuleAction.IMPORT_MAT, pickMatFile) },
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val context = LocalContext.current
        val requestNotificationPermission = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { }
        LaunchedEffect(Unit) {
            val isGranted = ContextCompat.checkSelfPermission(
                context,
                permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!isGranted) {
                requestNotificationPermission.launch(permission.POST_NOTIFICATIONS)
            }
        }
    }
    event?.let { (delivery, it) ->
        val work = it.work.type
        val result = it.work.result
        val startedRes = when (work) {
            IMPORT_BLOCKER_RULES -> CoreRuleR.core_rule_import_app_rules_please_wait
            EXPORT_BLOCKER_RULES -> CoreRuleR.core_rule_backing_up_apps_please_wait
            EXPORT_IFW_RULES -> CoreRuleR.core_rule_backing_up_ifw_please_wait
            IMPORT_IFW_RULES -> CoreRuleR.core_rule_import_ifw_please_wait
            RESET_IFW -> CoreRuleR.core_rule_reset_ifw_please_wait
            RESET_PM -> CoreRuleR.core_rule_reset_pm_please_wait
            IMPORT_MAT_RULES -> CoreRuleR.core_rule_import_mat_rule_please_wait
        }
        val target = it.target
        val resultText = it.work.resultMessage(LocalResources.current)
        val message = when {
            resultText == null -> stringResource(startedRes)
            target == null -> resultText
            else -> stringResource(string.feature_settings_api_user_rule_result, resultText, target.text())
        }
        val duration = if (result == RuleWorkResult.STARTED) {
            SnackbarDuration.Long
        } else {
            SnackbarDuration.Short
        }
        LaunchedEffect(delivery) {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(
                message = message,
                duration = duration,
                withDismissAction = true,
            )
        }
    }
}

@Composable
fun SettingsScreen(
    uiState: SettingsUiState,
    modifier: Modifier = Modifier,
    snackbarHostState: SnackbarHostState = SnackbarHostState(),
    onNavigationClick: () -> Unit = { },
    onChangeControllerType: (ControllerType) -> Unit = { },
    onChangeRuleServerProvider: (RuleServerProvider) -> Unit = { },
    onChangeAppDisplayLanguage: (String) -> Unit = { },
    onChangeLibDisplayLanguage: (String) -> Unit = { },
    onChangeDynamicColorPreference: (Boolean) -> Unit = { },
    onChangeDarkThemeConfig: (DarkThemeConfig) -> Unit = { },
    onChangeShowSystemApps: (Boolean) -> Unit = { },
    onChangeShowServiceInfo: (Boolean) -> Unit = { },
    onChangeBackupSystemApp: (Boolean) -> Unit = { },
    onChangeRestoreSystemApp: (Boolean) -> Unit = { },
    onChangeRuleBackupFolder: (Uri?) -> Unit = { },
    exportRules: () -> Unit = { },
    importRules: () -> Unit = { },
    exportIfwRules: () -> Unit = { },
    importIfwRules: () -> Unit = { },
    resetIfwRules: () -> Unit = { },
    resetPmRules: () -> Unit = { },
    importMatRules: () -> Unit = { },
    onHistoryClick: () -> Unit = { },
    onAutoRuleClick: () -> Unit = { },
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.Top,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BlockerTopAppBar(
            title = stringResource(id = string.feature_settings_api_settings),
            hasNavigationIcon = true,
            onNavigationClick = onNavigationClick,
        )
        when (uiState) {
            Loading -> {
                LoadingScreen()
            }

            is Success -> {
                SettingsContent(
                    settings = uiState.settings,
                    autoBlockEnabled = uiState.autoBlockEnabled,
                    autoRuleCount = uiState.autoRuleCount,
                    supportDynamicColor = supportsDynamicTheming(),
                    snackbarHostState = snackbarHostState,
                    onChangeControllerType = onChangeControllerType,
                    onChangeRuleServerProvider = onChangeRuleServerProvider,
                    onChangeAppDisplayLanguage = onChangeAppDisplayLanguage,
                    onChangeLibDisplayLanguage = onChangeLibDisplayLanguage,
                    onChangeDynamicColorPreference = onChangeDynamicColorPreference,
                    onChangeDarkThemeConfig = onChangeDarkThemeConfig,
                    onChangeShowSystemApps = onChangeShowSystemApps,
                    onChangeShowServiceInfo = onChangeShowServiceInfo,
                    onChangeBackupSystemApp = onChangeBackupSystemApp,
                    onChangeRestoreSystemApp = onChangeRestoreSystemApp,
                    onChangeRuleBackupFolder = onChangeRuleBackupFolder,
                    exportRules = exportRules,
                    importRules = importRules,
                    exportIfwRules = exportIfwRules,
                    importIfwRules = importIfwRules,
                    resetIfwRules = resetIfwRules,
                    resetPmRules = resetPmRules,
                    importMatRules = importMatRules,
                    onHistoryClick = onHistoryClick,
                    onAutoRuleClick = onAutoRuleClick,
                )
            }
        }
    }
}

@Composable
fun SettingsContent(
    settings: UserEditableSettings,
    supportDynamicColor: Boolean,
    snackbarHostState: SnackbarHostState,
    modifier: Modifier = Modifier,
    autoBlockEnabled: Boolean = false,
    autoRuleCount: Int = 0,
    onChangeControllerType: (ControllerType) -> Unit = { },
    onChangeRuleServerProvider: (RuleServerProvider) -> Unit = { },
    onChangeAppDisplayLanguage: (String) -> Unit = { },
    onChangeLibDisplayLanguage: (String) -> Unit = { },
    onChangeDynamicColorPreference: (Boolean) -> Unit = { },
    onChangeDarkThemeConfig: (DarkThemeConfig) -> Unit = { },
    onChangeShowSystemApps: (Boolean) -> Unit = { },
    onChangeShowServiceInfo: (Boolean) -> Unit = { },
    onChangeBackupSystemApp: (Boolean) -> Unit = { },
    onChangeRestoreSystemApp: (Boolean) -> Unit = { },
    onChangeRuleBackupFolder: (Uri?) -> Unit = { },
    exportRules: () -> Unit = { },
    importRules: () -> Unit = { },
    exportIfwRules: () -> Unit = { },
    importIfwRules: () -> Unit = { },
    resetIfwRules: () -> Unit = { },
    resetPmRules: () -> Unit = { },
    importMatRules: () -> Unit = { },
    onHistoryClick: () -> Unit = { },
    onAutoRuleClick: () -> Unit = { },
) {
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .testTag("settings:content"),
    ) {
        BlockerSettings(
            settings = settings,
            onChangeControllerType = onChangeControllerType,
            onChangeRuleServerProvider = onChangeRuleServerProvider,
            onChangeAppDisplayLanguage = onChangeAppDisplayLanguage,
            onChangeLibDisplayLanguage = onChangeLibDisplayLanguage,
        )
        HorizontalDivider()
        ThemeSettings(
            settings = settings,
            supportDynamicColor = supportDynamicColor,
            onChangeDynamicColorPreference = onChangeDynamicColorPreference,
            onChangeDarkThemeConfig = onChangeDarkThemeConfig,
        )
        HorizontalDivider()
        AppListSettings(
            showSystemApps = settings.showSystemApps,
            showServiceInfo = settings.showServiceInfo,
            onChangeShowSystemApps = onChangeShowSystemApps,
            onChangeShowServiceInfo = onChangeShowServiceInfo,
        )
        HorizontalDivider()
        BackupSettings(
            backupSystemApps = settings.backupSystemApp,
            restoreSystemApp = settings.restoreSystemApp,
            ruleBackupFolder = settings.ruleBackupFolder,
            snackbarHostState = snackbarHostState,
            onChangeBackupSystemApp = onChangeBackupSystemApp,
            onChangeRestoreSystemApp = onChangeRestoreSystemApp,
            onChangeRuleBackupFolder = onChangeRuleBackupFolder,
        )
        HorizontalDivider()
        BlockerRulesSettings(exportRules = exportRules, importRules = confirmSystemRuleImport(settings.restoreSystemApp, importRules))
        BlockerSettingItem(
            title = stringResource(string.feature_settings_api_auto_rule_title),
            summary = autoRuleSummary(autoBlockEnabled, autoRuleCount),
            onItemClick = onAutoRuleClick,
            extraIconPadding = true,
        )
        HorizontalDivider()
        IfwRulesSettings(
            exportIfwRules = exportIfwRules,
            importIfwRules = confirmSystemRuleImport(settings.restoreSystemApp, importIfwRules),
            resetIfwRules = resetIfwRules,
        )
        HorizontalDivider()
        PmRulesSettings(resetPmRules = resetPmRules)
        BlockerSettingItem(
            title = stringResource(string.feature_settings_api_operation_history),
            onItemClick = onHistoryClick,
            extraIconPadding = true,
        )
        HorizontalDivider()
        ItemHeader(
            title = stringResource(id = string.feature_settings_api_others),
            extraIconPadding = true,
        )
        BlockerSettingItem(
            title = stringResource(id = string.feature_settings_api_import_mat_rules),
            onItemClick = confirmSystemRuleImport(settings.restoreSystemApp, importMatRules),
            extraIconPadding = true,
        )
        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.safeDrawing))
    }
}

@Composable
private fun autoRuleSummary(enabled: Boolean, count: Int): String = when {
    enabled && count > 0 -> pluralStringResource(plurals.feature_settings_api_auto_rule_summary_enabled, count, count)
    enabled -> stringResource(string.feature_settings_api_auto_rule_summary_enabled_empty)
    count > 0 -> pluralStringResource(plurals.feature_settings_api_auto_rule_summary_paused, count, count)
    else -> stringResource(string.feature_settings_api_auto_rule_summary_off)
}

@Composable
@PreviewDevices
private fun SettingsScreenPreview() {
    BlockerTheme {
        Surface {
            SettingsScreen(
                uiState = Success(
                    UserEditableSettings(
                        controllerType = IFW,
                        ruleServerProvider = GITHUB,
                        ruleBackupFolder = "/emulated/0/Blocker",
                        backupSystemApp = true,
                        restoreSystemApp = false,
                        showSystemApps = false,
                        showServiceInfo = true,
                        darkThemeConfig = FOLLOW_SYSTEM,
                        useDynamicColor = false,
                    ),
                ),
            )
        }
    }
}
