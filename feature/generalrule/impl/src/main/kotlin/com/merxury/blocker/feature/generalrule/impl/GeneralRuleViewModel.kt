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

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.merxury.blocker.core.data.device.SelectedUserRepository
import com.merxury.blocker.core.data.repository.catalog.CatalogRepository
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.DEFAULT
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.domain.SearchGeneralRuleUseCase
import com.merxury.blocker.core.domain.control.BatchKey
import com.merxury.blocker.core.domain.control.BatchRun
import com.merxury.blocker.core.domain.control.ComponentBatchRunner
import com.merxury.blocker.core.domain.control.GetControlLayersUseCase
import com.merxury.blocker.core.domain.rule.GeneralRuleMatcher
import com.merxury.blocker.core.domain.rule.SdkIndex
import com.merxury.blocker.core.domain.rule.SdkIndexState
import com.merxury.blocker.core.domain.search.ComponentIndex
import com.merxury.blocker.core.domain.search.IndexState
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.normalizeGeneralRuleId
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.privileged.PrivilegedChannel
import com.merxury.blocker.core.ui.ProcessingProgress
import com.merxury.blocker.core.ui.control.ControlMessage
import com.merxury.blocker.core.ui.control.QueuedControlMessage
import com.merxury.blocker.core.ui.control.batchSummary
import com.merxury.blocker.core.ui.control.enqueue
import com.merxury.blocker.core.ui.data.UiMessage
import com.merxury.blocker.core.ui.data.toErrorMessage
import com.merxury.blocker.core.ui.rule.SDK_CATEGORY_ORDER
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * The general rules with the number of apps of the selected user each matches, and blocking or
 * enabling every component they match. The counts follow the component cache, see
 * [GeneralRuleMatcher]; while the screen is shown the user's apps are read into the cache, see
 * [ComponentIndex], and the top bar shows how far that got.
 */
@HiltViewModel(assistedFactory = GeneralRulesViewModel.Factory::class)
class GeneralRulesViewModel @AssistedInject constructor(
    private val selectedUsers: SelectedUserRepository,
    catalog: CatalogRepository,
    private val searchRule: SearchGeneralRuleUseCase,
    private val ruleMatcher: GeneralRuleMatcher,
    private val componentIndex: ComponentIndex,
    private val sdkIndex: SdkIndex,
    private val batches: ComponentBatchRunner,
    private val layersFor: GetControlLayersUseCase,
    private val channel: PrivilegedChannel,
    private val savedStateHandle: SavedStateHandle,
    @Dispatcher(DEFAULT) cpuDispatcher: CoroutineDispatcher,
    @Assisted val initialRuleId: String,
) : ViewModel() {
    private val alert = MutableStateFlow<UiMessage?>(null)

    // The goal of a batch whose components are being gathered, before it runs; null otherwise.
    private val gathering = MutableStateFlow<ControlGoal?>(null)
    private val messages = MutableStateFlow<List<QueuedControlMessage>>(emptyList())
    private var nextMessageId = 0L
    private var shownRules: Pair<UserId, GeneralRuleUiState.Success>? = null

    // Key used to save and retrieve the currently selected rule id from saved state.
    private val selectedRuleIdKey = "selectedRuleIdKey"
    private val selectedCategoryKey = "selectedCategoryKey"
    private val selectedRuleId: Flow<String?> = savedStateHandle.getStateFlow<String?>(
        key = selectedRuleIdKey,
        initialValue = initialRuleId.takeIf { it.isNotBlank() }?.let(::normalizeGeneralRuleId) ?: initialRuleId,
    ).map { it?.takeIf(String::isNotBlank)?.let(::normalizeGeneralRuleId) ?: it }.distinctUntilChanged()
    private val selectedCategory: Flow<String?> = savedStateHandle.getStateFlow<String?>(
        key = selectedCategoryKey,
        initialValue = null,
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private val rules: Flow<GeneralRuleUiState> = combine(
        catalog.catalogState.map { it != null }.distinctUntilChanged(),
        selectedUsers.selectedUser,
        ::Pair,
    )
        .flatMapLatest { (ready, user) -> if (ready) rulesOf(user) else flowOf(GeneralRuleUiState.Loading) }
        .retryWhen { e, _ ->
            if (e is CancellationException) return@retryWhen false
            Timber.e(e, "Cannot load the general rules")
            shownRules = null
            emit(GeneralRuleUiState.Error(e.toErrorMessage()))
            delay(RETRY_MILLIS)
            true
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val batch: Flow<ProcessingProgress?> = combine(
        selectedUsers.selectedUser.flatMapLatest { user ->
            batches.running(BatchKey.GeneralRules(user)).flatMapLatest { run ->
                // As before, the count of what is done: 0 until a request of the batch ends.
                run?.step?.map { step ->
                    ProcessingProgress(current = step.done, total = step.total, isEnabling = run.goal != ControlGoal.BLOCK, isComplete = false, awaitingReview = step.awaitingReview)
                } ?: flowOf(null)
            }
        },
        gathering,
    ) { running, gathering ->
        // Until the batch runs, its components are read: shown as loading, as no total is known.
        running ?: gathering?.let { ProcessingProgress(current = 0, total = 0, isEnabling = it != ControlGoal.BLOCK, isComplete = false) }
    }

    val uiState: StateFlow<GeneralRulesScreenUiState> = combine(rules, batch, alert, messages, ::GeneralRulesScreenUiState)
        .flowOn(cpuDispatcher)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = GeneralRulesScreenUiState(),
        )

    /** Reads the selected user's apps into the component and SDK caches as privileged access allows. */
    suspend fun keepFresh(): Unit = coroutineScope {
        launch {
            combine(selectedUsers.selectedUser, channel.state) { user, _ -> user }
                .collect(componentIndex::ensureIndexed)
        }
        launch {
            selectedUsers.selectedUser.collectLatest { user -> sdkIndex.keepScanned(user) }
        }
    }

    fun dismissAlert() {
        alert.value = null
    }

    fun onRuleClick(ruleId: String?) {
        savedStateHandle[selectedRuleIdKey] = ruleId?.takeIf { it.isNotBlank() }?.let(::normalizeGeneralRuleId) ?: ruleId
    }

    fun selectCategory(category: String?) {
        savedStateHandle[selectedCategoryKey] = category?.takeIf { it.isNotBlank() }
    }

    /**
     * Changes what the currently visible matched rules match for the selected user and reports
     * the batch outcome. If [expectedCategory] no longer matches the active category (for example,
     * a refresh removed that category while confirmation was open), the call is ignored so the
     * batch never silently expands to all categories.
     */
    fun controlAllComponents(
        enable: Boolean,
        expectedCategory: String? = (uiState.value.rules as? GeneralRuleUiState.Success)?.selectedCategory,
    ) {
        val user = selectedUsers.selectedUser.value
        if (gathering.value != null || batches.current(BatchKey.GeneralRules(user)) != null) return
        val success = uiState.value.rules as? GeneralRuleUiState.Success ?: return
        if (success.selectedCategory != expectedCategory) return
        val shown = success.matchedComponents
        val ruleIds = success.matchedRuleIds
        val selected = shown.filterKeys { it.userId == user }
        if (selected.isEmpty()) {
            tell(ControlMessage.NoComponents)
            return
        }
        val targets = selected.filterKeys { !batches.isInFlight(it) }
        if (targets.isEmpty()) return
        val goal = if (enable) ControlGoal.ENABLE else ControlGoal.BLOCK
        gathering.value = goal
        viewModelScope.launch {
            try {
                val started = try {
                    startBatch(user, goal, targets, ruleIds)
                } finally {
                    gathering.value = null
                }
                if (started != null) tell(batchSummary(started.run.outcomes.await(), started.vanished))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Cannot change the components the general rules match for user ${user.value}")
                alert.value = e.toErrorMessage()
            }
        }
    }

    /** Asks for root or Shizuku access, which may show a prompt. */
    fun grantAccess() = viewModelScope.launch {
        if (channel.connect() !is ChannelState.Ready) Timber.i("Access was not granted from the general rules")
    }

    fun onMessageShown(id: Long) {
        messages.update { queued -> queued.filterNot { it.id == id } }
    }

    /** Sends the matches shown at confirmation, leaving any changes already in flight alone. */
    private suspend fun startBatch(
        user: UserId,
        goal: ControlGoal,
        shown: Map<ComponentKey, ComponentDeclaration>,
        ruleIds: Set<String>,
    ): StartedBatch? {
        val layers = layersFor(goal)
        val current = componentIndex.readWhenIndexed(user) {
            val latest = ruleMatcher.matches(user).first()
            ruleIds.flatMap { ruleId ->
                latest.componentsOf(ruleId).map { it.declaration }
            }.distinctBy { it.id }
        } ?: shown.values
        val targets = shown.keys.filterNot(batches::isInFlight).toSet()
        if (targets.isEmpty()) return null
        val declarations = current.filter { ComponentKey(it.id, user) in targets }
        val sent = declarations.mapTo(mutableSetOf()) { ComponentKey(it.id, user) }
        val vanished = targets.filterNot { it in sent }
        if (declarations.isEmpty()) {
            tell(batchSummary(emptyList(), vanished))
            return null
        }
        val run = batches.reserve(BatchKey.GeneralRules(user), goal, declarations.map { it.id }) ?: return null
        try {
            batches.start(run, declarations, layers)
        } catch (e: Exception) {
            batches.release(run)
            throw e
        }
        return StartedBatch(run, vanished)
    }

    /**
     * The rules with their matches for [user]; loading until they are matched, so the counts of
     * the user selected before never show for this one. After a failure the error shows until
     * the rules can be matched again.
     */
    private fun rulesOf(user: UserId): Flow<GeneralRuleUiState> = combine(
        searchRule(user).map { results ->
            val componentsByRule = results.rules.associate { rule ->
                rule.id to results.matches.componentsOf(rule.id).map { it.declaration }
            }
            results.rules to componentsByRule
        },
        componentIndex.state(user),
        sdkIndex.state(user),
        selectedRuleId,
        selectedCategory,
    ) { (rules, componentsByRule), index, sdkState, selected, category ->
        if (index is IndexState.Failed) {
            GeneralRuleUiState.Error(index.exception.toErrorMessage())
        } else {
            val allMatched = rules.filter { it.matchedAppCount > 0 }
            val allUnmatched = rules.filter { it.matchedAppCount == 0 }
            val availableCategories = availableCategoriesFor(allMatched, allUnmatched, category)
            val activeCategory = category?.takeIf { it in availableCategories }
            val filteredMatched = if (activeCategory == null) {
                allMatched
            } else {
                allMatched.filter { it.category == activeCategory }
            }
            val filteredUnmatched = if (activeCategory == null) {
                allUnmatched
            } else {
                allUnmatched.filter { it.category == activeCategory }
            }
            val filteredComponents = buildMap {
                filteredMatched.forEach { rule ->
                    componentsByRule[rule.id].orEmpty().forEach { declaration ->
                        put(ComponentKey(declaration.id, user), declaration)
                    }
                }
            }
            GeneralRuleUiState.Success(
                matchedRules = filteredMatched,
                unmatchedRules = filteredUnmatched,
                matchProgress = progressOf(index, sdkState),
                selectedRuleId = selected,
                selectedCategory = activeCategory,
                availableCategories = availableCategories,
                batchActionsEnabled = index is IndexState.Indexed && filteredComponents.isNotEmpty(),
                matchedComponents = filteredComponents,
                matchedRuleIds = filteredMatched.mapTo(mutableSetOf()) { it.id },
            )
        }
    }
        .onEach { state -> shownRules = (state as? GeneralRuleUiState.Success)?.let { user to it } }
        .onStart { emit(shownRules?.takeIf { it.first == user }?.second ?: GeneralRuleUiState.Loading) }

    private fun tell(message: ControlMessage) {
        val queued = QueuedControlMessage(nextMessageId++, message)
        messages.update { it.enqueue(queued) }
    }

    private data class StartedBatch(val run: BatchRun, val vanished: List<ComponentKey>)

    @AssistedFactory
    interface Factory {
        fun create(
            @Assisted initialRuleId: String,
        ): GeneralRulesViewModel
    }
}

/** How long the rules wait after a failure before they are read again. */
private const val RETRY_MILLIS = 5_000L

/** How far the reading of the user's apps into the component and SDK caches got, from 0 to 1. */
private fun progressOf(componentState: IndexState, sdkState: SdkIndexState): Float {
    val componentProgress = componentState.progress()
    if (componentState !is IndexState.Indexed) return componentProgress
    return when (sdkState) {
        is SdkIndexState.Scanning -> if (sdkState.total == 0) 0F else sdkState.done.toFloat() / sdkState.total
        SdkIndexState.Idle, is SdkIndexState.Ready -> 1F
    }
}

/** How far the reading of the user's apps into the cache got, from 0 to 1. */
private fun IndexState.progress(): Float = when (this) {
    IndexState.NotIndexed, is IndexState.Failed -> 0F
    is IndexState.Indexing -> if (total == 0) 0F else done.toFloat() / total
    is IndexState.Indexed -> 1F
}

/**
 * What the general rules screen shows.
 *
 * @property rules the rules with their matches
 * @property batch the progress of the batch of every matched component, or null
 * @property alert a failure to update the rules, shown until dismissed
 * @property messages outcomes of batches to tell, oldest first; see [GeneralRulesViewModel.onMessageShown]
 */
data class GeneralRulesScreenUiState(
    val rules: GeneralRuleUiState = GeneralRuleUiState.Loading,
    val batch: ProcessingProgress? = null,
    val alert: UiMessage? = null,
    val messages: List<QueuedControlMessage> = emptyList(),
)

sealed interface GeneralRuleUiState {
    data object Loading : GeneralRuleUiState

    /**
     * @property matchProgress how far indexing has progressed, from 0 to 1
     * @property batchActionsEnabled whether indexing has finished
     */
    data class Success(
        val matchedRules: List<GeneralRule>,
        val unmatchedRules: List<GeneralRule>,
        val matchProgress: Float = 0F,
        val selectedRuleId: String? = null,
        val selectedCategory: String? = null,
        val availableCategories: List<String> = availableCategoriesFor(matchedRules, unmatchedRules, selectedCategory),
        val batchActionsEnabled: Boolean = matchProgress == 1F,
        internal val matchedComponents: Map<ComponentKey, ComponentDeclaration> = emptyMap(),
        internal val matchedRuleIds: Set<String> = matchedRules.mapTo(mutableSetOf()) { it.id },
    ) : GeneralRuleUiState

    data class Error(val error: UiMessage) : GeneralRuleUiState
}

/**
 * Categories to show in the filter row: prefers categories present in [matchedRules] so every
 * chip surfaces installed matches immediately, falling back to [unmatchedRules] when no rules
 * are matched yet, while keeping any active [selectedCategory] selectable.
 */
internal fun availableCategoriesFor(
    matchedRules: List<GeneralRule>,
    unmatchedRules: List<GeneralRule>,
    selectedCategory: String? = null,
): List<String> {
    val source = if (matchedRules.isNotEmpty()) matchedRules else unmatchedRules
    val present = buildSet {
        source.forEach { it.category?.let(::add) }
        if (selectedCategory != null &&
            (matchedRules.any { it.category == selectedCategory } || unmatchedRules.any { it.category == selectedCategory })
        ) {
            add(selectedCategory)
        }
    }
    return SDK_CATEGORY_ORDER.filter { it in present }
}
