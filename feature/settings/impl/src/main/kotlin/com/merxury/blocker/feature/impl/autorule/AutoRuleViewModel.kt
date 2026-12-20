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

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.merxury.blocker.core.data.device.SdkCodeRepository
import com.merxury.blocker.core.data.device.SelectedUserRepository
import com.merxury.blocker.core.data.repository.autorule.AutoRuleExportCodec
import com.merxury.blocker.core.data.repository.autorule.AutoRuleRepository
import com.merxury.blocker.core.data.repository.generalrule.GeneralRuleRepository
import com.merxury.blocker.core.data.repository.userdata.UserDataRepository
import com.merxury.blocker.core.data.sdkhook.SdkHookRepository
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.DEFAULT
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.domain.autorule.AutoBlockEngine
import com.merxury.blocker.core.domain.autorule.isExtensionActive
import com.merxury.blocker.core.model.autorule.AutoBlockApplyProgress
import com.merxury.blocker.core.model.autorule.AutoBlockRule
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.normalizeGeneralRuleId
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.ui.rule.SDK_CATEGORY_ORDER
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

@HiltViewModel
class AutoRuleViewModel @Inject constructor(
    private val autoRuleRepository: AutoRuleRepository,
    private val userDataRepository: UserDataRepository,
    generalRuleRepository: GeneralRuleRepository,
    private val sdkCodeRepository: SdkCodeRepository,
    private val sdkHookRepository: SdkHookRepository,
    private val autoBlockEngine: AutoBlockEngine,
    private val selectedUsers: SelectedUserRepository,
    @Dispatcher(DEFAULT) cpuDispatcher: CoroutineDispatcher,
    @Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {
    private val searchQuery = MutableStateFlow("")
    private val selectedCategory = MutableStateFlow<String?>(null)
    private val extensionStatus = MutableStateFlow<SdkHookExtensionStatus>(SdkHookExtensionStatus.Unknown)
    private val dialog = MutableStateFlow<AutoRuleDialog?>(null)
    private val message = MutableStateFlow<QueuedAutoRuleMessage?>(null)
    private var nextMessageId = 0L

    private val exclusiveComponentOwners: Flow<Set<String>> = sdkCodeRepository.catalogVersion
        .map { it?.revision }
        .distinctUntilChanged()
        .map<String?, Set<String>> {
            sdkCodeRepository.manifestCatalog().exclusiveComponentOwners.values
                .mapTo(hashSetOf(), ::normalizeGeneralRuleId)
        }
        .catch { error ->
            Timber.w(error, "Cannot read SDK manifest ownership catalog")
            emit(emptySet())
        }

    private val baseData = combine(
        userDataRepository.userData.map { it.autoBlockEnabled }.distinctUntilChanged(),
        autoRuleRepository.rules,
        generalRuleRepository.getGeneralRules().catch { error ->
            Timber.e(error, "Cannot read general rules for auto-rule settings")
            emit(emptyList())
        },
        exclusiveComponentOwners,
        extensionStatus,
        ::BaseSnapshot,
    )

    private val filters = combine(searchQuery, selectedCategory, ::Pair)
    private val overlays = combine(autoBlockEngine.applyProgress, dialog, message, ::OverlayState)

    val uiState: StateFlow<AutoRuleUiState> = combine(
        baseData,
        filters,
        overlays,
    ) { base, (query, category), overlay ->
        buildUiState(base, query, category, overlay)
    }
        .flowOn(cpuDispatcher)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = AutoRuleUiState(),
        )

    /** Refreshes Extension Pack availability when the screen starts or after recheck. */
    suspend fun refreshExtensionStatus() {
        val status = try {
            sdkHookRepository.probeExtensionStatus()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Cannot probe Extension Pack status")
            SdkHookExtensionStatus.NotInstalled
        }
        extensionStatus.value = status
    }

    /** Observes completions of application-scoped Apply Now runs while the screen is started. */
    suspend fun observeApplyCompletions() {
        autoBlockEngine.applyCompletions.collect { summary ->
            postMessage(AutoRuleMessage.ApplyDone(summary))
        }
    }

    fun recheckExtensionStatus() {
        viewModelScope.launch {
            refreshExtensionStatus()
            if (extensionStatus.value.isExtensionActive() && dialog.value is AutoRuleDialog.ExtensionRequired) {
                dialog.value = null
            }
        }
    }

    fun setAutoBlockEnabled(enabled: Boolean) {
        viewModelScope.launch {
            if (enabled) {
                if (!autoBlockEngine.enableWithBaseline(selectedUsers.ownUser)) {
                    postMessage(AutoRuleMessage.BaselineFailed)
                }
            } else {
                userDataRepository.setAutoBlockEnabled(false)
            }
        }
    }

    fun onSearchQueryChange(query: String) {
        searchQuery.value = query
    }

    fun onCategorySelect(category: String?) {
        selectedCategory.value = category
    }

    fun onToggleCapability(rule: AutoRuleRowItem, capability: AutoRuleCapability) {
        val turningOn = when (capability) {
            AutoRuleCapability.COMPONENTS -> !rule.blockComponents
            AutoRuleCapability.INIT -> !rule.blockInit
        }
        if (capability == AutoRuleCapability.INIT && turningOn && !extensionStatus.value.isExtensionActive()) {
            dialog.value = AutoRuleDialog.ExtensionRequired(extensionStatus.value)
            return
        }
        if (turningOn && !rule.isSelected && rule.safeToBlock == false) {
            dialog.value = AutoRuleDialog.RiskConfirmation(
                ruleId = rule.ruleId,
                ruleName = rule.name,
                sideEffect = rule.sideEffect,
                capability = capability,
            )
            return
        }
        applyRuleToggle(rule, capability, turningOn)
    }

    fun confirmRiskyRule() {
        val pending = dialog.value as? AutoRuleDialog.RiskConfirmation ?: return
        dialog.value = null
        val current = uiState.value.rules.firstOrNull { it.ruleId == pending.ruleId }
        val nextComponents = if (pending.capability == AutoRuleCapability.COMPONENTS) true else current?.blockComponents == true
        val nextInit = if (pending.capability == AutoRuleCapability.INIT) true else current?.blockInit == true
        persistToggle(pending.ruleId, nextComponents, nextInit, turningOn = true)
    }

    /** Bulk-selects only rules explicitly rated `safeToBlock == true` in the current filter. */
    fun selectSafeInCurrentCategory() {
        val current = uiState.value
        val targets = current.rules.filter { it.safeToBlock == true }
        if (targets.isEmpty()) return
        val extActive = current.isExtensionActive
        val updates = targets.mapNotNull { item ->
            val nextComponents = item.hasComponents
            val nextInit = item.blockInit || (item.hasInitControl && extActive)
            if (nextComponents == item.blockComponents && nextInit == item.blockInit) {
                null
            } else {
                AutoBlockRule(
                    ruleId = item.ruleId,
                    blockComponents = nextComponents,
                    blockInit = nextInit,
                )
            }
        }
        if (updates.isEmpty()) return
        viewModelScope.launch {
            val hadActiveRules = autoRuleRepository.getRules().any { it.isActive }
            autoRuleRepository.setRules(updates)
            ensureEnabledAndSeeded(hadActiveRulesBefore = hadActiveRules)
        }
    }

    fun clearCurrentCategory() {
        val targets = uiState.value.rules.filter { it.isSelected }
        if (targets.isEmpty()) return
        viewModelScope.launch {
            autoRuleRepository.setRules(
                targets.map { AutoBlockRule(it.ruleId, blockComponents = false, blockInit = false) },
            )
        }
    }

    fun requestApplyNow() {
        if (autoBlockEngine.applyProgress.value != null) return
        val count = uiState.value.selectedCount
        if (count == 0) {
            postMessage(AutoRuleMessage.ApplyNoneSelected)
            return
        }
        dialog.value = AutoRuleDialog.ApplyNowConfirmation(count)
    }

    fun confirmApplyNow() {
        dialog.value = null
        if (autoBlockEngine.applyProgress.value != null) return
        viewModelScope.launch {
            autoBlockEngine.startApplyToInstalledApps(selectedUsers.ownUser)
        }
    }

    suspend fun buildExportJson(): String = withContext(ioDispatcher) {
        AutoRuleExportCodec.encode(autoRuleRepository.getRules())
    }

    fun onExportFinished(success: Boolean) {
        postMessage(if (success) AutoRuleMessage.ExportSuccess else AutoRuleMessage.ExportFailed)
    }

    fun importRulesJson(raw: String?) {
        if (raw == null) {
            postMessage(AutoRuleMessage.ImportFailed)
            return
        }
        viewModelScope.launch {
            val imported = withContext(ioDispatcher) {
                AutoRuleExportCodec.decode(raw).getOrNull()
            }
            if (imported == null) {
                postMessage(AutoRuleMessage.ImportFailed)
                return@launch
            }
            val hadActiveRules = autoRuleRepository.getRules().any { it.isActive }
            autoRuleRepository.replaceRules(imported)
            val ready = if (imported.isNotEmpty()) {
                ensureEnabledAndSeeded(hadActiveRulesBefore = hadActiveRules)
            } else {
                true
            }
            if (ready) {
                postMessage(AutoRuleMessage.ImportSuccess(imported.size))
            }
        }
    }

    fun dismissDialog() {
        dialog.value = null
    }

    fun onMessageShown(id: Long) {
        if (message.value?.id == id) {
            message.value = null
        }
    }

    private fun applyRuleToggle(rule: AutoRuleRowItem, capability: AutoRuleCapability, turningOn: Boolean) {
        val nextComponents = if (capability == AutoRuleCapability.COMPONENTS) turningOn else rule.blockComponents
        val nextInit = if (capability == AutoRuleCapability.INIT) turningOn else rule.blockInit
        persistToggle(rule.ruleId, nextComponents, nextInit, turningOn)
    }

    private fun persistToggle(
        ruleId: String,
        blockComponents: Boolean,
        blockInit: Boolean,
        turningOn: Boolean,
    ) {
        viewModelScope.launch {
            val hadActiveRules = if (turningOn) autoRuleRepository.getRules().any { it.isActive } else true
            autoRuleRepository.setRule(ruleId, blockComponents, blockInit)
            if (turningOn) {
                ensureEnabledAndSeeded(hadActiveRulesBefore = hadActiveRules)
            }
        }
    }

    private suspend fun ensureEnabledAndSeeded(hadActiveRulesBefore: Boolean): Boolean {
        val enabled = userDataRepository.userData.first().autoBlockEnabled
        val ok = if (!enabled) {
            autoBlockEngine.enableWithBaseline(selectedUsers.ownUser)
        } else if (!hadActiveRulesBefore) {
            autoBlockEngine.seedBaseline(selectedUsers.ownUser)
        } else {
            true
        }
        if (!ok) {
            postMessage(AutoRuleMessage.BaselineFailed)
        }
        return ok
    }

    private fun postMessage(content: AutoRuleMessage) {
        message.value = QueuedAutoRuleMessage(nextMessageId++, content)
    }

    private fun buildUiState(
        base: BaseSnapshot,
        query: String,
        category: String?,
        overlay: OverlayState,
    ): AutoRuleUiState {
        val configuredById = base.configured.associateBy { normalizeGeneralRuleId(it.ruleId) }
        val catalogIds = hashSetOf<String>()
        val catalogActionable = base.catalog.mapNotNull { rule ->
            val id = normalizeGeneralRuleId(rule.id)
            catalogIds += id
            val saved = configuredById[id]
            val hasComponents = rule.hasControllableComponents(id, base.exclusiveComponentOwners)
            val hasInit = rule.hasInitControl
            if (!hasComponents && !hasInit && saved == null) return@mapNotNull null
            AutoRuleRowItem(
                ruleId = id,
                name = rule.name,
                iconUrl = rule.iconUrl,
                company = rule.company,
                category = rule.category,
                capabilities = rule.capabilities,
                declaredComponentCount = if (hasComponents) rule.declaredComponentCount else 0,
                hasComponents = hasComponents || saved?.blockComponents == true,
                hasInitControl = hasInit || saved?.blockInit == true,
                safeToBlock = rule.safeToBlock,
                sideEffect = rule.sideEffect,
                blockComponents = saved?.blockComponents == true,
                blockInit = saved?.blockInit == true,
            )
        }
        val orphanConfigured = configuredById.values
            .filter { it.isActive && normalizeGeneralRuleId(it.ruleId) !in catalogIds }
            .map { saved ->
                val id = normalizeGeneralRuleId(saved.ruleId)
                AutoRuleRowItem(
                    ruleId = id,
                    name = id,
                    hasComponents = saved.blockComponents,
                    hasInitControl = saved.blockInit,
                    blockComponents = saved.blockComponents,
                    blockInit = saved.blockInit,
                )
            }
        val actionable = catalogActionable + orphanConfigured
        val presentCategories = actionable.mapNotNullTo(hashSetOf()) { it.category }
        val availableCategories = SDK_CATEGORY_ORDER.filter { it in presentCategories }
        val activeCategory = when {
            category == AUTO_RULE_FILTER_SELECTED -> AUTO_RULE_FILTER_SELECTED
            category != null && category in availableCategories -> category
            else -> null
        }
        val trimmed = query.trim()
        val filtered = actionable
            .filter { item ->
                when (activeCategory) {
                    null -> true
                    AUTO_RULE_FILTER_SELECTED -> item.isSelected
                    else -> item.category == activeCategory
                }
            }
            .filter { item ->
                trimmed.isEmpty() ||
                    item.name.contains(trimmed, ignoreCase = true) ||
                    item.company?.contains(trimmed, ignoreCase = true) == true ||
                    item.ruleId.contains(trimmed, ignoreCase = true)
            }
            .sortedWith(
                compareByDescending<AutoRuleRowItem> { it.isSelected }
                    .thenBy { it.name.lowercase() },
            )

        return AutoRuleUiState(
            isLoading = false,
            autoBlockEnabled = base.autoBlockEnabled,
            extensionStatus = base.extensionStatus,
            searchQuery = query,
            selectedCategory = activeCategory,
            availableCategories = availableCategories,
            rules = filtered,
            selectedCount = actionable.count { it.isSelected },
            applying = overlay.applying,
            dialog = overlay.dialog,
            message = overlay.message,
        )
    }

    private fun GeneralRule.hasControllableComponents(
        canonicalId: String,
        exclusiveComponentOwners: Set<String>,
    ): Boolean = canonicalId in exclusiveComponentOwners ||
        searchKeyword.any { it.isNotBlank() } ||
        (exclusiveComponentOwners.isEmpty() && declaredComponentCount > 0)

    private data class BaseSnapshot(
        val autoBlockEnabled: Boolean,
        val configured: List<AutoBlockRule>,
        val catalog: List<GeneralRule>,
        val exclusiveComponentOwners: Set<String>,
        val extensionStatus: SdkHookExtensionStatus,
    )

    private data class OverlayState(
        val applying: AutoBlockApplyProgress?,
        val dialog: AutoRuleDialog?,
        val message: QueuedAutoRuleMessage?,
    )
}
