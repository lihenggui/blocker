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

package com.merxury.blocker.feature.ruledetail.impl

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.merxury.blocker.core.data.device.ComponentActions
import com.merxury.blocker.core.data.device.ComponentStatusRepository
import com.merxury.blocker.core.data.device.InstalledAppRepository
import com.merxury.blocker.core.data.device.SdkCodeRepository
import com.merxury.blocker.core.data.device.SdkCodeResult
import com.merxury.blocker.core.data.device.SelectedUserRepository
import com.merxury.blocker.core.data.repository.componentdetail.ComponentDetailRepository
import com.merxury.blocker.core.data.repository.generalrule.GeneralRuleRepository
import com.merxury.blocker.core.data.repository.userdata.UserDataRepository
import com.merxury.blocker.core.data.sdkhook.SdkHookRepository
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.DEFAULT
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.domain.applist.PerformAppActionUseCase
import com.merxury.blocker.core.domain.control.BatchKey
import com.merxury.blocker.core.domain.control.ComponentBatchRunner
import com.merxury.blocker.core.domain.control.ControlComponentUseCase
import com.merxury.blocker.core.domain.control.GetControlLayersUseCase
import com.merxury.blocker.core.domain.rule.GeneralRuleMatcher
import com.merxury.blocker.core.domain.rule.SdkIndex
import com.merxury.blocker.core.domain.sdkhook.SetSdkInitUseCase
import com.merxury.blocker.core.domain.search.ComponentIndex
import com.merxury.blocker.core.domain.search.IndexState
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.data.legacyGeneralRuleId
import com.merxury.blocker.core.model.data.normalizeGeneralRuleId
import com.merxury.blocker.core.model.history.OperationSource
import com.merxury.blocker.core.model.privileged.CallResult
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.sdk.SdkDexCoverage
import com.merxury.blocker.core.model.sdk.SdkHookAppState
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.model.sdk.SdkHookToggleResult
import com.merxury.blocker.core.model.system.AppAction
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.privileged.PrivilegedChannel
import com.merxury.blocker.core.ui.ProcessingProgress
import com.merxury.blocker.core.ui.TabState
import com.merxury.blocker.core.ui.component.SwitchRequest
import com.merxury.blocker.core.ui.component.SwitchRequests
import com.merxury.blocker.core.ui.control.ControlMessage
import com.merxury.blocker.core.ui.control.QueuedControlMessage
import com.merxury.blocker.core.ui.control.batchSummary
import com.merxury.blocker.core.ui.control.enqueue
import com.merxury.blocker.core.ui.control.toMessage
import com.merxury.blocker.core.ui.data.toErrorMessage
import com.merxury.blocker.core.ui.sdkhook.SdkHookDialog
import com.merxury.blocker.core.ui.sdkhook.SdkHookDialogHost
import com.merxury.blocker.feature.ruledetail.RuleDetailSortType
import com.merxury.blocker.feature.ruledetail.api.navigation.RuleDetailTabs
import com.merxury.blocker.feature.ruledetail.api.navigation.RuleDetailTabs.Applicable
import com.merxury.blocker.feature.ruledetail.api.navigation.RuleDetailTabs.Description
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
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File

/**
 * The detail of one general rule and the apps of the selected user with components it matches,
 * from the component cache, see [GeneralRuleMatcher]. Every row shows what the cache holds: after
 * a change the repository's flow updates the rows, never a copy kept here. Only a switch the user
 * turned shows its target until the cache shows the state read back, see [SwitchRequests].
 *
 * Turning one switch on enables the component through every layer; turning it off blocks it
 * through the layers of the controller type. The block and enable actions of an app or of the
 * whole page run as one batch, see [ComponentBatchRunner]. Batch enable uses the same goal as
 * turning a switch on, including for components disabled in the manifest.
 */
@HiltViewModel(assistedFactory = RuleDetailViewModel.Factory::class)
class RuleDetailViewModel @AssistedInject constructor(
    private val selectedUsers: SelectedUserRepository,
    ruleRepository: GeneralRuleRepository,
    private val ruleMatcher: GeneralRuleMatcher,
    private val componentStatuses: ComponentStatusRepository,
    private val componentDetails: ComponentDetailRepository,
    private val installedApps: InstalledAppRepository,
    private val sdkCode: SdkCodeRepository,
    private val sdkHookRepository: SdkHookRepository,
    private val setSdkInit: SetSdkInitUseCase,
    private val performAppAction: PerformAppActionUseCase,
    private val componentIndex: ComponentIndex,
    private val sdkIndex: SdkIndex,
    private val batches: ComponentBatchRunner,
    private val controlComponent: ControlComponentUseCase,
    private val layersFor: GetControlLayersUseCase,
    private val componentActions: ComponentActions,
    private val channel: PrivilegedChannel,
    userDataRepository: UserDataRepository,
    @Dispatcher(DEFAULT) cpuDispatcher: CoroutineDispatcher,
    @Assisted("ruleId") val ruleId: String,
    @Assisted("tab") val tab: String = Applicable.routeName,
) : ViewModel() {
    private val id = normalizeGeneralRuleId(ruleId)
    private val tabState = MutableStateFlow(TabState(items = listOf(Applicable, Description), selectedItem = RuleDetailTabs.fromName(tab)))
    private val sortType = MutableStateFlow(RuleDetailSortType.NAME)
    private val switches = SwitchRequests<ComponentKey>(viewModelScope)
    private val messages = MutableStateFlow<List<QueuedControlMessage>>(emptyList())
    private val actionFailure = MutableStateFlow<ActivityLaunchFailed?>(null)
    private val sdkHookDialogs = SdkHookDialogHost<RuleSdkHookDialogState>()
    private val sdkHookDialog = sdkHookDialogs.dialog
    private val sdkHookMessages = MutableStateFlow<List<QueuedRuleSdkHookMessage>>(emptyList())
    private val pendingToggleApps = MutableStateFlow<Set<AppKey>>(emptySet())
    private val unsupportedHookApps = MutableStateFlow<Set<AppKey>>(emptySet())
    private var nextMessageId = 0L
    private var nextHookMessageId = 0L
    private var shownApps: Pair<UserId, SortedApps>? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    private val matched: Flow<MatchedAppsUiState> = selectedUsers.selectedUser.flatMapLatest { user ->
        val shown = shownApps?.takeIf { it.first == user }?.second
        matchedAppsOf(user)
            .combine(sortType, ::Pair)
            .runningFold(shown ?: SortedApps.NONE) { sorted, (apps, sort) -> sorted.next(apps, sort) }
            .drop(1)
            .onEach { shownApps = user to it }
            .map<SortedApps, MatchedAppsUiState> { MatchedAppsUiState.Loaded(it.apps) }
            // Another user's apps are never shown, nor acted on, while this user's are matched.
            .onStart { emit(shown?.let { MatchedAppsUiState.Loaded(it.apps) } ?: MatchedAppsUiState.Loading) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val ruleInfo: Flow<RuleInfoUiState> = channelFlow {
        val ruleFlow = ruleRepository.getGeneralRule(id)
            .shareIn(this, SharingStarted.WhileSubscribed(), replay = 1)
        val matchedFlow = matched
            .shareIn(this, SharingStarted.WhileSubscribed(), replay = 1)
        val hookStates = ruleFlow
            .map { it.hasInitControl }
            .distinctUntilChanged()
            .flatMapLatest { hasInitControl ->
                if (hasInitControl) {
                    sdkHookRepository.observeAllAppStates()
                } else {
                    flowOf(emptyMap())
                }
            }
            .onEach(::dismissObsoleteHookDialog)
        val hookUi = combine(hookStates, pendingToggleApps, unsupportedHookApps, ::HookUiSnapshot)
        combine(
            ruleFlow,
            matchedFlow,
            userDataRepository.userData.map { it.useDynamicColor }.distinctUntilChanged(),
            selectedUsers.selectedUser.flatMapLatest { componentIndex.state(it) },
            hookUi,
        ) { rule, matched, useDynamicColor, index, hook ->
            if (index is IndexState.Failed) {
                RuleInfoUiState.Error(index.exception.toErrorMessage())
            } else {
                val enrichedMatched = if (rule.hasInitControl && matched is MatchedAppsUiState.Loaded) {
                    MatchedAppsUiState.Loaded(
                        matched.apps.map { app ->
                            val hookState = hook.states[app.app]
                            val initBlocked = hookState?.blockedSdkIds?.contains(id) == true
                            val hookSupported = (app.app.userId == selectedUsers.ownUser && app.app !in hook.unsupportedApps) || initBlocked
                            val initPending = (hookState?.pendingSdkIds?.contains(id) == true) || (app.app in hook.pendingApps)
                            app.copy(
                                hookSupported = hookSupported,
                                initBlocked = initBlocked,
                                initPending = initPending,
                            )
                        },
                    )
                } else {
                    matched
                }
                RuleInfoUiState.Success(
                    rule,
                    enrichedMatched,
                    seedIcon = rule.iconUrl?.takeIf { useDynamicColor }?.let(::File),
                )
            }
        }.collect { send(it) }
    }.retryWhen { e, _ ->
        if (e is CancellationException) return@retryWhen false
        // Shown until the rule and its matches can be read again.
        Timber.e(e, "Cannot load general rule $ruleId")
        shownApps = null
        emit(RuleInfoUiState.Error(e.toErrorMessage()))
        delay(RETRY_MILLIS)
        true
    }

    // The selected user's components a batch of any screen changes. Rows look them up with the user
    // of their own app, so a row never shows the state of another user's component.
    private val inBatch: Flow<Set<ComponentKey>> = combine(selectedUsers.selectedUser, batches.inFlight) { user, keys ->
        keys.filterTo(mutableSetOf()) { it.userId == user }
    }.distinctUntilChanged()

    // The switches the user turned, of the selected user's components.
    private val turned: Flow<Map<ComponentKey, SwitchRequest>> = combine(selectedUsers.selectedUser, switches.requests) { user, requests ->
        requests.filterKeys { it.userId == user }
    }.distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val batch: Flow<ProcessingProgress?> = selectedUsers.selectedUser.flatMapLatest { user ->
        batches.running(BatchKey.Rule(id, user)).flatMapLatest { run ->
            // As before, the count of what is done: 0 until a request of the batch ends.
            run?.step?.map { step ->
                ProcessingProgress(current = step.done, total = step.total, isEnabling = run.goal != ControlGoal.BLOCK, isComplete = false, awaitingReview = step.awaitingReview)
            } ?: flowOf(null)
        }
    }

    private val hookFeedback = combine(sdkHookDialog, sdkHookMessages, ::Pair)
    private val controls = combine(inBatch, turned, batch, messages, actionFailure, ::Controls)

    val uiState: StateFlow<RuleDetailUiState> = combine(
        ruleInfo,
        tabState,
        sortType,
        controls,
        hookFeedback,
    ) { ruleInfo, tabs, sort, controls, (hookDialog, hookMessages) ->
        RuleDetailUiState(
            ownUser = selectedUsers.ownUser,
            ruleInfo = ruleInfo,
            tabState = tabs,
            sortType = sort,
            inBatch = controls.inBatch,
            switches = controls.switches,
            batch = controls.batch,
            messages = controls.messages,
            actionFailure = controls.actionFailure,
            sdkHookDialog = hookDialog,
            sdkHookMessages = hookMessages,
        )
    }
        .flowOn(cpuDispatcher)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = RuleDetailUiState(ownUser = selectedUsers.ownUser, tabState = tabState.value),
        )

    /**
     * Reads the selected user's apps into the component cache the first time this run shows that
     * user, and again when that ran with less access than the privileged channel has now, so the
     * rule matches apps never opened. Returns only when cancelled.
     */
    suspend fun keepFresh(): Unit = coroutineScope {
        launch {
            combine(selectedUsers.selectedUser, channel.state) { user, _ -> user }
                .collect(componentIndex::ensureIndexed)
        }
        launch {
            selectedUsers.selectedUser.collectLatest { user -> sdkIndex.keepScanned(user) }
        }
    }

    fun switchTab(newTab: RuleDetailTabs) {
        tabState.update { it.copy(selectedItem = newTab) }
    }

    fun updateSortType(sortType: RuleDetailSortType) {
        this.sortType.value = sortType
    }

    /**
     * Turns the switch of [component], for the user of the row it is on: on enables it through
     * every layer, off blocks it.
     */
    fun setEnabled(component: ComponentKey, enabled: Boolean) {
        if (isInFlight(component)) return
        val goal = if (enabled) ControlGoal.ENABLE else ControlGoal.BLOCK
        switches.turn(component, enabled, componentStatuses.component(component).map { it?.isSwitchOn }) {
            controlComponent(component, goal, OperationSource.RULE_DETAIL, id).toMessage(component.id, goal)?.let { tell(it, component.id) }
        }
    }

    /** The row of [component] no longer needs [request], see [SwitchRequests.settle]. */
    fun onSwitchSettled(component: ComponentKey, request: SwitchRequest) = switches.settle(component, request)

    /** Blocks or enables every component the rule matches in [app], in one batch. */
    fun controlAllComponents(app: MatchedApp, enable: Boolean) {
        startBatch(app.app.userId, app.rows.map { it.id }, enable)
    }

    /** Blocks or enables every component the rule matches in the apps shown, in one batch. */
    fun controlAllComponentsInPage(enable: Boolean) {
        val apps = ((uiState.value.ruleInfo as? RuleInfoUiState.Success)?.matchedAppsUiState as? MatchedAppsUiState.Loaded)?.apps
        if (apps.isNullOrEmpty()) {
            tell(ControlMessage.NoComponents)
            return
        }
        val user = apps.first().app.userId
        val shown = apps.flatMap { it.declarations }
        startBatch(user, shown.map { it.id }, enable) {
            componentIndex.readWhenIndexed(user) { currentMatches(user) } ?: shown
        }
    }

    /** Starts [activity], for the user of its row; a blocked one stays blocked, as its switch shows. */
    fun launchActivity(activity: ComponentKey) = viewModelScope.launch {
        val result = componentActions.startActivity(activity)
        if (result is CallResult.Failure) {
            Timber.w("Cannot launch $activity: ${result.reason}")
            actionFailure.value = ActivityLaunchFailed.of(activity.id.simpleName, result.reason)
        }
    }

    fun onActionFailureShown(shown: ActivityLaunchFailed) {
        actionFailure.update { current -> if (current == shown) null else current }
    }

    /** Asks for root or Shizuku access, which may show a prompt. */
    fun grantAccess() = viewModelScope.launch {
        if (channel.connect() !is ChannelState.Ready) Timber.i("Access was not granted from rule $ruleId")
    }

    fun onMessageShown(id: Long) {
        messages.update { queued -> queued.filterNot { it.id == id } }
    }

    /**
     * Toggles whether this SDK is allowed to initialize in [app] via Blocker Extension Pack.
     * Scans the app on demand rather than eagerly scanning every matched app when opening the rule.
     */
    fun toggleSdkInit(app: AppKey, allow: Boolean) {
        if (app in pendingToggleApps.value) return
        pendingToggleApps.update { it + app }
        viewModelScope.launch {
            try {
                val installed = installedApps.app(app).first() ?: run {
                    enqueueHookMessage(RuleSdkHookMessage.Failed)
                    return@launch
                }
                val scan = sdkCode.scan(installed, includeStartup = true) as? SdkCodeResult.Scanned ?: run {
                    enqueueHookMessage(RuleSdkHookMessage.Failed)
                    return@launch
                }
                val completeScan = scan.dexCoverage == SdkDexCoverage.COMPLETE && scan.manifestDeclarationsReadable
                val match = scan.matches.firstOrNull { candidate ->
                    (candidate.rule.ruleId?.let(::legacyGeneralRuleId) ?: normalizeGeneralRuleId(candidate.sdkId)) == id
                } ?: run {
                    if (!allow && completeScan) {
                        unsupportedHookApps.update { it + app }
                        enqueueHookMessage(RuleSdkHookMessage.UnsupportedForApp)
                    } else {
                        enqueueHookMessage(RuleSdkHookMessage.Failed)
                    }
                    return@launch
                }
                sdkHookDialogs.inTurn {
                    val result = setSdkInit(installed, scan, match, allow) {
                        val waiting = RuleSdkHookDialogState(SdkHookDialog.AwaitingScope, app, installed.label)
                        sdkHookDialogs.showWhile(waiting) { sdkHookRepository.requestScope(app) }
                    }
                    if (result != null) showToggleResult(result, installed, completeScan)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Cannot toggle SDK initialization for rule %s in %s", ruleId, app)
                enqueueHookMessage(RuleSdkHookMessage.Failed)
            } finally {
                pendingToggleApps.update { it - app }
            }
        }
    }

    private fun showToggleResult(result: SdkHookToggleResult, app: InstalledApp, completeScan: Boolean) {
        val dialog = (result as? SdkHookToggleResult.BlockedByStatus)?.let { SdkHookDialog.fromStatus(it.status) }
        if (dialog != null) {
            sdkHookDialog.value = RuleSdkHookDialogState(dialog = dialog, app = app.key, appLabel = app.label)
            return
        }
        when (result) {
            SdkHookToggleResult.Applied -> {
                unsupportedHookApps.update { it - app.key }
                enqueueHookMessage(
                    RuleSdkHookMessage.RestartRequired(
                        app = app.key,
                        appLabel = app.label,
                        canForceStop = channel.state.value is ChannelState.Ready,
                    ),
                )
            }

            SdkHookToggleResult.AppliedToStoppedApp -> {
                unsupportedHookApps.update { it - app.key }
                enqueueHookMessage(RuleSdkHookMessage.AppliesOnNextStart(app.label))
            }

            SdkHookToggleResult.UnsupportedSdk -> {
                if (completeScan) {
                    unsupportedHookApps.update { it + app.key }
                    enqueueHookMessage(RuleSdkHookMessage.UnsupportedForApp)
                } else {
                    enqueueHookMessage(RuleSdkHookMessage.Failed)
                }
            }

            is SdkHookToggleResult.BlockedByStatus,
            SdkHookToggleResult.StaleScan,
            SdkHookToggleResult.Failed,
            -> enqueueHookMessage(RuleSdkHookMessage.Failed)
        }
    }

    fun recheckHookExtension(app: AppKey) {
        if (app in pendingToggleApps.value) return
        pendingToggleApps.update { it + app }
        viewModelScope.launch {
            try {
                val installed = installedApps.app(app).first() ?: run {
                    enqueueHookMessage(RuleSdkHookMessage.Failed)
                    return@launch
                }
                val scan = sdkCode.scan(installed, includeStartup = true) as? SdkCodeResult.Scanned
                sdkHookDialogs.inTurn(isOwn = { it.app == app }) {
                    val status = sdkHookRepository.refreshAndReconcile(installed, scan)
                    val blockingDialog = SdkHookDialog.fromStatus(status)
                    when {
                        status == SdkHookExtensionStatus.Ready -> {
                            if (sdkHookDialog.value?.app == app) sdkHookDialog.value = null
                        }

                        blockingDialog != null -> {
                            sdkHookDialog.value = RuleSdkHookDialogState(
                                dialog = blockingDialog,
                                app = app,
                                appLabel = installed.label,
                            )
                        }

                        else -> {
                            if (sdkHookDialog.value?.app == app) sdkHookDialog.value = null
                            enqueueHookMessage(RuleSdkHookMessage.Failed)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Cannot recheck SDK hook extension for rule %s in %s", ruleId, app)
                enqueueHookMessage(RuleSdkHookMessage.Failed)
            } finally {
                pendingToggleApps.update { it - app }
            }
        }
    }

    fun dismissSdkHookDialog() {
        sdkHookDialog.value = null
    }

    fun onSdkHookMessageShown(id: Long) {
        sdkHookMessages.update { queued -> queued.filterNot { it.id == id } }
    }

    fun forceStopApp(app: AppKey) = viewModelScope.launch {
        try {
            val failure = performAppAction(app, AppAction.FORCE_STOP)
            enqueueHookMessage(
                if (failure == null) {
                    RuleSdkHookMessage.ForceStopped
                } else {
                    RuleSdkHookMessage.ForceStopFailed
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Cannot force stop %s after SDK hook change for rule %s", app, ruleId)
            enqueueHookMessage(RuleSdkHookMessage.ForceStopFailed)
        }
    }

    private fun enqueueHookMessage(message: RuleSdkHookMessage) {
        val queued = QueuedRuleSdkHookMessage(id = ++nextHookMessageId, message = message)
        sdkHookMessages.update { it + queued }
    }

    private fun dismissObsoleteHookDialog(states: Map<AppKey, SdkHookAppState>) {
        val openDialog = sdkHookDialog.value ?: return
        val status = states[openDialog.app]?.status ?: return
        if (status == SdkHookExtensionStatus.Unknown) return
        if (openDialog.dialog.isObsoleteFor(status)) {
            sdkHookDialog.value = null
        }
    }

    /**
     * Sends [components] of [user] as one batch through [batches], so it ends even when the screen
     * goes away: blocking through the layers of the controller type, or enabling through every
     * layer. The batch counts as running from the moment it is chosen. Components already in
     * flight are left out, and an existing batch of this rule for the user keeps running.
     */
    private fun startBatch(
        user: UserId,
        components: List<ComponentId>,
        enable: Boolean,
        matches: suspend () -> List<ComponentDeclaration> = { currentMatches(user) },
    ) {
        val batchKey = BatchKey.Rule(id, user)
        if (batches.current(batchKey) != null) return
        val goal = if (enable) ControlGoal.ENABLE else ControlGoal.BLOCK
        if (components.isEmpty()) {
            tell(ControlMessage.NoComponents)
            return
        }
        val ids = components.distinct().filterNot { isInFlight(ComponentKey(it, user)) }
        if (ids.isEmpty()) return
        val run = batches.reserve(batchKey, goal, ids) ?: return
        viewModelScope.launch {
            var started = false
            try {
                val layers = layersFor(goal)
                val cached = matches().associateBy { it.id }
                val declarations = ids.mapNotNull { cached[it] }
                val vanished = (ids - declarations.mapTo(mutableSetOf()) { it.id }).map { ComponentKey(it, user) }
                if (vanished.isNotEmpty()) Timber.w("${vanished.size} components of rule $ruleId are no longer matched, tell them as not changed")
                batches.start(run, declarations, layers)
                started = true
                tell(batchSummary(run.outcomes.await(), vanished))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Cannot read the components of rule $ruleId to change for user ${user.value}")
                tell(batchSummary(emptyList(), ids.map { ComponentKey(it, user) }))
            } finally {
                if (!started) batches.release(run)
            }
        }
    }

    private suspend fun currentMatches(user: UserId): List<ComponentDeclaration> = ruleMatcher.matches(user, id).first().map { it.declaration }

    private fun isInFlight(component: ComponentKey): Boolean = switches.isRunning(component) || batches.isInFlight(component)

    private fun tell(message: ControlMessage, component: ComponentId? = null) {
        messages.update { it.enqueue(QueuedControlMessage(nextMessageId++, message, component)) }
    }

    /**
     * The apps of [user] with components the rule matches, the rows carrying the catalog's notes.
     * Only this rule is matched, which is quicker than matching every rule the first time. The rows
     * come with the matches; the notes follow once read, are read again only when other components
     * match, and are left out when they cannot be read.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun matchedAppsOf(user: UserId): Flow<List<MatchedApp>> = channelFlow {
        val matches = ruleMatcher.matchedApps(user, id).shareIn(this, SharingStarted.WhileSubscribed(), replay = 1)
        val details = matches
            .map { list ->
                list.flatMapTo(mutableSetOf()) { match ->
                    match.components.map { it.declaration.id.className }
                }
            }
            .distinctUntilChanged()
            .flatMapLatest { names ->
                // Each lookup fails on its own, so the next set of matches can still read its notes.
                componentDetails.getLocalComponentDetails(names).catch { failure ->
                    Timber.w(failure, "Cannot read the catalog notes of the components rule $ruleId matches")
                    emit(emptyMap())
                }
            }
            .onStart { emit(emptyMap()) }
        combine(matches, installedApps.apps(user), details, ::matchedApps).collect { send(it) }
    }

    private data class HookUiSnapshot(
        val states: Map<AppKey, SdkHookAppState>,
        val pendingApps: Set<AppKey>,
        val unsupportedApps: Set<AppKey>,
    )

    private data class Controls(
        val inBatch: Set<ComponentKey>,
        val switches: Map<ComponentKey, SwitchRequest>,
        val batch: ProcessingProgress?,
        val messages: List<QueuedControlMessage>,
        val actionFailure: ActivityLaunchFailed?,
    )

    private companion object {
        /** How long the screen waits after a failure to read the rule before it reads it again. */
        const val RETRY_MILLIS = 5_000L
    }

    @AssistedFactory
    interface Factory {
        fun create(
            @Assisted("ruleId") ruleId: String,
            @Assisted("tab") tab: String = Applicable.routeName,
        ): RuleDetailViewModel
    }
}
