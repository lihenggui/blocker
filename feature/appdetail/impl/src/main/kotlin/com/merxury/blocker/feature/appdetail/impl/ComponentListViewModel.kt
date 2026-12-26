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

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.merxury.blocker.core.data.device.ComponentActions
import com.merxury.blocker.core.data.device.ComponentStatusRepository
import com.merxury.blocker.core.data.device.InstalledAppRepository
import com.merxury.blocker.core.data.device.SdkCodeRepository
import com.merxury.blocker.core.data.device.SdkCodeResult
import com.merxury.blocker.core.data.device.SelectedUserRepository
import com.merxury.blocker.core.data.repository.catalog.SdkCatalogVersion
import com.merxury.blocker.core.data.repository.componentdetail.ComponentDetailRepository
import com.merxury.blocker.core.data.repository.generalrule.GeneralRuleRepository
import com.merxury.blocker.core.data.repository.userdata.UserDataRepository
import com.merxury.blocker.core.data.sdkhook.SdkHookRepository
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.DEFAULT
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.domain.applist.PerformAppActionUseCase
import com.merxury.blocker.core.domain.sdkhook.SetSdkInitUseCase
import com.merxury.blocker.core.extension.debouncedSearchQuery
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ComponentStatus
import com.merxury.blocker.core.model.data.ComponentDetail
import com.merxury.blocker.core.model.preference.UserPreferenceData
import com.merxury.blocker.core.model.privileged.CallFailure
import com.merxury.blocker.core.model.privileged.CallResult
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.UnavailableReason
import com.merxury.blocker.core.model.sdk.SdkHookAppState
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.model.sdk.SdkHookToggleResult
import com.merxury.blocker.core.model.system.AppAction
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.model.system.ReadResult
import com.merxury.blocker.core.privileged.PrivilegedChannel
import com.merxury.blocker.core.ui.component.ComponentRow
import com.merxury.blocker.core.ui.component.toRow
import com.merxury.blocker.core.ui.sdkhook.SdkHookDialog
import com.merxury.blocker.core.ui.sdkhook.SdkHookDialogHost
import com.merxury.blocker.feature.appdetail.api.navigation.AppDetailTabs
import com.merxury.blocker.feature.appdetail.api.navigation.FIRST_COMPONENT_TAB
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * The component lists of one app for one user, with search, tabs and selection, and the actions
 * on a single running component. Every row shows what the component repository holds: after a
 * change elsewhere the repository's flow updates the rows, never a copy kept here.
 */
@HiltViewModel(assistedFactory = ComponentListViewModel.Factory::class)
class ComponentListViewModel @AssistedInject constructor(
    selectedUsers: SelectedUserRepository,
    private val installedApps: InstalledAppRepository,
    private val sdkCode: SdkCodeRepository,
    private val sdkHookRepository: SdkHookRepository,
    private val setSdkInit: SetSdkInitUseCase,
    private val performAppAction: PerformAppActionUseCase,
    private val componentStatuses: ComponentStatusRepository,
    private val componentActions: ComponentActions,
    private val channel: PrivilegedChannel,
    private val componentDetails: ComponentDetailRepository,
    generalRules: GeneralRuleRepository,
    userDataRepository: UserDataRepository,
    @Dispatcher(DEFAULT) cpuDispatcher: CoroutineDispatcher,
    @Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
    @Assisted("packageName") packageName: String,
    @Assisted userId: Int?,
    @Assisted("tab") tab: String,
    @Assisted searchKeyword: List<String>,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {
    private val app = selectedUsers.appKeyOf(packageName, userId)
    private val initialKeyword = searchKeyword.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(",")
    private val typedQuery = savedStateHandle.getMutableStateFlow("componentSearchQuery", initialKeyword.ifEmpty { null })

    /** The current field text. Null when component search is closed. */
    val searchQuery: StateFlow<String?> = typedQuery.asStateFlow()
    private val requestedTab = MutableStateFlow(if (tab == FIRST_COMPONENT_TAB) null else tabOf(tab))
    private val selection = MutableStateFlow(Selection())
    private val refresh = MutableStateFlow<RefreshStatus?>(null)
    private val sdkRetry = MutableStateFlow(0L)
    private val hookRecheck = MutableStateFlow(0L)
    private val accessCheckTimedOut = MutableStateFlow(false)
    private val sdkHookDialogs = SdkHookDialogHost<SdkHookDialog>()
    private val sdkHookDialog = sdkHookDialogs.dialog
    private val sdkHookRechecking = MutableStateFlow(false)
    private var completedHookRecheck = 0L
    private val latestScan = MutableStateFlow<Pair<InstalledApp, SdkCodeResult.Scanned>?>(null)
    private var scannedInput: SdkScanInput? = null
    private var nextHookMessageId = 0L

    // What the system last answered; null when it could not be read.
    private val running = MutableStateFlow<Set<ComponentId>?>(null)
    private val message = MutableStateFlow<ListMessage?>(null)
    private var refreshJob: Job? = null
    private var accessCheckJob: Job? = null
    private var hookRecheckJob: Job? = null

    // The access keepFresh last saw, and whether it refreshed since the screen was opened.
    private var lastAccess: Access? = null
    private var refreshedOnce = false

    // Shared, as the rows, the catalog details and keepFresh all follow it: one query of the cache.
    private val statuses: Flow<List<ComponentStatus>> = componentStatuses.components(app)
        .flowOn(ioDispatcher)
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val details: Flow<Map<String, ComponentDetail>> = statuses
        .map { list -> list.mapTo(mutableSetOf()) { it.declaration.id.className } }
        .distinctUntilChanged()
        .flatMapLatest(componentDetails::getLocalComponentDetails)
        .onStart { emit(emptyMap()) }
        .flowOn(ioDispatcher)

    // In the repository's order, by class name, as soon as the cache has them: catalog details and
    // running services fill in later. Shared, so every list below is made from one copy.
    private val rows: Flow<List<ComponentRow>> = combine(statuses, details, running) { statuses, details, running ->
        statuses.map { it.toRow(details[it.declaration.id.className], running) }
    }
        .distinctUntilChanged()
        .flowOn(cpuDispatcher)
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    // Only the preferences that order the rows, so another change of the settings sorts nothing.
    private val sortPreferences: Flow<UserPreferenceData> = userDataRepository.userData.distinctUntilChanged { old, new ->
        old.componentSorting == new.componentSorting && old.componentSortingOrder == new.componentSortingOrder && old.componentShowPriority == new.componentShowPriority
    }

    // Sorted again only when the rows or their order change, not for a search or a refresh.
    private val sorted: Flow<AppComponents> = combine(rows, sortPreferences, ::appComponents)

    private val loading: Flow<Boolean> = combine(rows.map { it.isEmpty() }.distinctUntilChanged(), refresh) { empty, refresh ->
        empty && (refresh == null || refresh == RefreshStatus.Running)
    }.distinctUntilChanged()

    private val keywords = searchQuery.debouncedSearchQuery().map(::keywordsOf).distinctUntilChanged()
    private val filteredComponents: Flow<Pair<ComponentsUiState, Set<AppDetailTabs>>> = combine(sorted, keywords, loading) { sorted, keywords, loading ->
        if (loading) {
            ComponentsUiState.Loading to emptySet()
        } else {
            ComponentsUiState.Loaded(sorted.matching(keywords)) to sorted.declaredTabs()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val sdkScan: Flow<SdkScanState> = combine(
        installedApps.app(app),
        sdkCode.catalogVersion,
        channel.state.map(::accessOf).distinctUntilChanged(),
        accessCheckTimedOut,
        sdkRetry,
    ) { installed, version, access, accessTimedOut, retry ->
        SdkScanInput(installed, version, access, accessTimedOut, retry)
    }
        .distinctUntilChanged()
        .flatMapLatest { input ->
            val installed = input.installed
            when {
                installed == null -> flow {
                    latestScan.value = null
                    emit(SdkScanState.Done(null, SdkCodeResult.Unavailable(sdkCode.reservedComponentClasses())))
                }

                input.access == Access.Unchecked && input.accessTimedOut -> flow {
                    latestScan.value = null
                    emit(SdkScanState.Done(installed, SdkCodeResult.Unavailable(sdkCode.reservedComponentClasses())))
                }

                input.access == Access.Unchecked -> flow {
                    latestScan.value = null
                    emit(SdkScanState.Scanning)
                }

                else -> flow {
                    if (input != scannedInput) {
                        latestScan.value = null
                        emit(SdkScanState.Scanning)
                    }
                    val result = sdkCode.scan(installed, includeStartup = true)
                    latestScan.value = (result as? SdkCodeResult.Scanned)?.let { installed to it }
                    scannedInput = input
                    emit(SdkScanState.Done(installed, result))
                }
            }
        }
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    // Combines dynamic SDK detection with live component rows and optional general-rule metadata,
    // without holding back the component tabs while scanning.
    private val matchedRules: Flow<MatchedRulesUiState> = combine(
        rows,
        generalRules.getGeneralRules(),
        sdkScan,
        loading,
    ) { rows, rules, scan, loading ->
        when {
            loading || scan is SdkScanState.Scanning -> MatchedRulesUiState.Loading
            scan is SdkScanState.Done -> MatchedRulesUiState.Loaded(matchedSdks(scan.result, rules, rows))
            else -> MatchedRulesUiState.Loading
        }
    }
        .onStart { emit(uiState.value.matchedRules) }
        .distinctUntilChanged()
        .flowOn(cpuDispatcher)

    private val lists: Flow<Lists> = combine(filteredComponents, matchedRules, refresh, loading) { (components, declaredTabs), matched, refresh, loading ->
        Lists(
            components = components,
            declaredComponentTabs = declaredTabs,
            matchedRules = matched,
            isRefreshing = !loading && refresh == RefreshStatus.Running,
            refreshFailure = (refresh as? RefreshStatus.Failed)?.reason,
            accessCheckFailed = refresh == RefreshStatus.AccessUnchecked,
        )
    }

    private val sdkHookUi: Flow<Triple<SdkHookAppState, SdkHookDialog?, Boolean>> = combine(
        sdkHookRepository.observeAppState(app).onEach { hookState ->
            val openDialog = sdkHookDialog.value
            if (openDialog != null && openDialog.isObsoleteFor(hookState.status)) {
                sdkHookDialog.value = SdkHookDialog.fromStatus(hookState.status)
                if (hookState.status == SdkHookExtensionStatus.StorageFailed) {
                    message.value = ListMessage.SdkHookFailed
                }
            }
        },
        sdkHookDialog,
        sdkHookRechecking,
        ::Triple,
    )

    val uiState: StateFlow<ComponentListUiState> = combine(
        lists,
        requestedTab,
        selection,
        message,
        sdkHookUi,
    ) { lists, requestedTab, selection, message, (sdkHook, hookDialog, isRechecking) ->
        val tabs = tabsOf(lists.components, lists.matchedRules, requestedTab, lists.declaredComponentTabs)
        val effectiveSelection = if (tabs.selectedItem.listsComponents) selection else Selection()
        ComponentListUiState(
            tabs = tabs,
            components = lists.components,
            matchedRules = lists.matchedRules,
            isSelectionMode = effectiveSelection.active,
            selected = effectiveSelection.ids,
            isRefreshing = lists.isRefreshing,
            refreshFailure = lists.refreshFailure,
            accessCheckFailed = lists.accessCheckFailed,
            message = message,
            sdkHook = sdkHook,
            sdkHookDialog = hookDialog,
            isRecheckingSdkHook = isRechecking,
        )
    }
        .onEach { state ->
            if (!state.tabs.selectedItem.listsComponents && selection.value.active) {
                selection.value = Selection()
            }
            // Once the initial SDK scan settles with zero matches, commit the fallback tab so
            // subsequent refreshes do not jump back to a loading SDK tab and clear selection.
            if (state.matchedRules is MatchedRulesUiState.Loaded &&
                state.matchedRules.rules.isEmpty() &&
                requestedTab.value == AppDetailTabs.Sdk &&
                state.tabs.selectedItem != AppDetailTabs.Sdk
            ) {
                requestedTab.value = state.tabs.selectedItem
            }
        }
        .flowOn(cpuDispatcher)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = ComponentListUiState(
                tabs = tabsOf(ComponentsUiState.Loading, MatchedRulesUiState.Loading, requestedTab.value),
            ),
        )

    /**
     * Keeps the rows current while the screen is shown. Refreshes the app once the privileged
     * channel's first access check has settled, never before: until then another user's app
     * cannot be read and the firewall state would be stored as unknown. Refreshes again whenever
     * access becomes ready, or ready as another identity, since that changes what can be read,
     * and reads the running services again after a change of the components' state. Returns
     * only when cancelled.
     */
    @OptIn(FlowPreview::class)
    suspend fun keepFresh(): Unit = coroutineScope {
        if (accessOf(channel.state.value) == Access.Unchecked) awaitAccessCheck()
        launch {
            channel.state.map(::accessOf).distinctUntilChanged().collect { access ->
                if (access != Access.Unchecked) accessCheckTimedOut.value = false
                val previous = lastAccess
                lastAccess = access
                // A screen shown again, such as after a rotation, has nothing new to read.
                val settles = access == Access.None && !refreshedOnce
                val becomesReady = access is Access.Ready && access != previous
                if (settles || becomesReady) {
                    refreshedOnce = true
                    startRefresh(restart = true)
                }
            }
        }
        launch {
            statuses.map { list -> list.map { it.state } }
                .distinctUntilChanged()
                .drop(1)
                .debounce(RUNNING_REREAD_DELAY_MILLIS)
                .collect { readRunning() }
        }
        launch {
            val onSdkTab = uiState.map { it.tabs.selectedItem == AppDetailTabs.Sdk }.distinctUntilChanged()
            combine(sdkScan, onSdkTab, hookRecheck, ::Triple)
                .distinctUntilChanged()
                .collect { (scanState, isSdkTab, recheckCount) ->
                    val explicitRecheck = recheckCount != completedHookRecheck
                    if ((isSdkTab || explicitRecheck) && scanState is SdkScanState.Done && scanState.installed != null) {
                        sdkHookRechecking.value = true
                        try {
                            val status = sdkHookRepository.refreshAndReconcile(
                                app = scanState.installed,
                                scan = scanState.result as? SdkCodeResult.Scanned,
                            )
                            completedHookRecheck = recheckCount
                            if (explicitRecheck && status == SdkHookExtensionStatus.StorageFailed) {
                                message.value = ListMessage.SdkHookFailed
                            }
                        } finally {
                            sdkHookRechecking.value = false
                        }
                    }
                }
        }
    }

    /**
     * Reads the app again from the system; the cached rows stay shown meanwhile. Before the
     * channel's first access check has settled nothing can be read yet: this asks for that check,
     * after which [keepFresh] refreshes, see [awaitAccessCheck].
     */
    fun refresh() {
        if (accessOf(channel.state.value) == Access.Unchecked) {
            awaitAccessCheck()
            return
        }
        sdkRetry.update { it + 1 }
        startRefresh(restart = false)
    }

    /**
     * Shows [tab]. Selection mode ends on a tab without selectable rows, and search mode on the
     * matched rules tab, which shows no search; Back then leaves the screen at once.
     */
    fun selectTab(tab: AppDetailTabs) {
        requestedTab.value = tab
        if (tab == AppDetailTabs.Sdk) typedQuery.value = null
        if (!tab.listsComponents) selection.value = Selection()
    }

    /**
     * Toggles whether [sdkId] is allowed to initialize via the Blocker Extension Pack.
     * [allow] = true restores initialization; [allow] = false blocks initialization.
     */
    fun toggleSdkInit(sdkId: String, allow: Boolean) = viewModelScope.launch {
        val (installed, scan) = latestScan.value ?: run {
            message.value = ListMessage.SdkHookFailed
            return@launch
        }
        val match = scan.matches.firstOrNull { it.sdkId == sdkId } ?: run {
            sdkRetry.update { it + 1 }
            message.value = ListMessage.SdkHookFailed
            return@launch
        }
        sdkHookDialogs.inTurn {
            setSdkInit(installed, scan, match, allow, ::requestScope)?.let(::showToggleResult)
        }
    }

    private fun showToggleResult(result: SdkHookToggleResult) {
        when (result) {
            SdkHookToggleResult.Applied -> showRestartRequired()

            SdkHookToggleResult.AppliedToStoppedApp -> {
                message.value = ListMessage.SdkHookAppliesOnNextStart(id = ++nextHookMessageId)
            }

            is SdkHookToggleResult.BlockedByStatus -> showBlockingStatus(result.status)

            SdkHookToggleResult.StaleScan -> {
                sdkRetry.update { it + 1 }
                message.value = ListMessage.SdkHookFailed
            }

            SdkHookToggleResult.UnsupportedSdk,
            SdkHookToggleResult.Failed,
            -> message.value = ListMessage.SdkHookFailed
        }
    }

    /** Asks to add the app to the scope again, so the SDKs already chosen are blocked once more. */
    fun requestSdkHookScope() = viewModelScope.launch {
        sdkHookDialogs.inTurn {
            val status = requestScope() ?: return@inTurn
            val (installed, scan) = latestScan.value ?: (null to null)
            when {
                status != SdkHookExtensionStatus.Ready -> showBlockingStatus(status)

                installed == null -> recheckHookExtension()

                else -> {
                    val reconciled = sdkHookRepository.refreshAndReconcile(installed, scan)
                    if (reconciled == SdkHookExtensionStatus.Ready) showRestartRequired() else showBlockingStatus(reconciled)
                }
            }
        }
    }

    /** Null when the user closed the dialog instead of waiting. */
    private suspend fun requestScope(): SdkHookExtensionStatus? = sdkHookDialogs.showWhile(SdkHookDialog.AwaitingScope) {
        sdkHookRepository.requestScope(app)
    }

    private fun showRestartRequired() {
        message.value = ListMessage.SdkHookRestartRequired(
            id = ++nextHookMessageId,
            canForceStop = channel.state.value is ChannelState.Ready,
        )
    }

    /** Explains why the Extension Pack cannot act now, as a dialog when the user can do something about it. */
    private fun showBlockingStatus(status: SdkHookExtensionStatus) {
        val dialog = SdkHookDialog.fromStatus(status)
        sdkHookDialog.value = dialog
        if (dialog == null) message.value = ListMessage.SdkHookFailed
    }

    fun recheckHookExtension(resurfaceDialog: Boolean = false) {
        if (hookRecheckJob?.isActive == true) return
        hookRecheckJob = viewModelScope.launch {
            sdkHookRechecking.value = true
            try {
                val (cachedInstalled, cachedScan) = latestScan.value ?: (null to null)
                val installed = cachedInstalled ?: installedApps.app(app).first() ?: run {
                    hookRecheck.update { it + 1 }
                    return@launch
                }
                sdkHookDialogs.inTurn(isOwn = { it != SdkHookDialog.AwaitingScope }) {
                    val status = sdkHookRepository.refreshAndReconcile(installed, cachedScan)
                    val blockingDialog = SdkHookDialog.fromStatus(status)
                    when {
                        status == SdkHookExtensionStatus.Ready -> {
                            sdkHookDialog.value = null
                        }

                        resurfaceDialog && blockingDialog != null -> {
                            sdkHookDialog.value = blockingDialog
                        }

                        status == SdkHookExtensionStatus.StorageFailed || status == SdkHookExtensionStatus.Unknown -> {
                            sdkHookDialog.value = null
                            message.value = ListMessage.SdkHookFailed
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Cannot recheck SDK hook extension for %s", app)
                message.value = ListMessage.SdkHookFailed
            } finally {
                sdkHookRechecking.value = false
            }
        }
    }

    fun dismissSdkHookDialog() {
        sdkHookDialog.value = null
    }

    fun forceStopApp() = viewModelScope.launch {
        val failure = performAppAction(app, AppAction.FORCE_STOP)
        if (failure == null) {
            readRunning()
            message.value = ListMessage.SdkHookForceStopped
        } else {
            message.value = ListMessage.SdkHookForceStopFailed
        }
    }

    fun setSearchMode(enabled: Boolean) {
        typedQuery.value = if (enabled) typedQuery.value.orEmpty() else null
    }

    fun search(keyword: String) {
        typedQuery.value = keyword
    }

    fun setSelectionMode(enabled: Boolean) {
        selection.value = if (enabled) selection.value.copy(active = true) else Selection()
    }

    fun toggleSelected(id: ComponentId) {
        selection.update { it.copy(ids = if (id in it.ids) it.ids - id else it.ids + id) }
    }

    /** Selects every row of the selected tab, or deselects them when all are selected. */
    fun toggleSelectAllInTab() {
        val state = uiState.value
        val ids = (state.components as? ComponentsUiState.Loaded)?.components?.of(state.tabs.selectedItem)?.map { it.id }.orEmpty()
        selection.update { current ->
            current.copy(ids = if (current.ids.containsAll(ids)) current.ids - ids.toSet() else current.ids + ids)
        }
    }

    /** Asks for root or Shizuku access, which may show a prompt. */
    fun grantAccess() = viewModelScope.launch {
        if (channel.connect() !is ChannelState.Ready) message.value = ListMessage.GrantFailed
    }

    /** Starts [activity]; a blocked one stays blocked, as its switch shows. */
    fun launchActivity(activity: ComponentId) = viewModelScope.launch {
        val result = componentActions.startActivity(ComponentKey(activity, app.userId))
        if (result is CallResult.Failure) {
            Timber.w("Cannot launch $activity: ${result.reason}")
            message.value = ListMessage.LaunchFailed(activity.simpleName, result.reason.toActionFailure())
        }
    }

    fun stopService(service: ComponentId) = viewModelScope.launch {
        val result = componentActions.stopService(ComponentKey(service, app.userId))
        if (result is CallResult.Failure) {
            Timber.w("Cannot stop $service: ${result.reason}")
            message.value = ListMessage.StopFailed(service.simpleName, result.reason.toActionFailure())
        }
        readRunning()
    }

    fun onMessageShown(shown: ListMessage) {
        message.update { current -> if (current == shown) null else current }
    }

    /**
     * Waits for the channel's check that cannot show a prompt; once it settles the access changes,
     * so [keepFresh] refreshes. A check that does not settle in time, such as while the controller
     * type cannot be read, is told instead of leaving the screen loading.
     */
    private fun awaitAccessCheck() {
        if (accessCheckJob?.isActive == true) return
        accessCheckTimedOut.value = false
        accessCheckJob = viewModelScope.launch {
            val settled = withTimeoutOrNull(ACCESS_CHECK_TIMEOUT_MILLIS) { channel.connectIfGranted() }
            if (settled == null || accessOf(settled) == Access.Unchecked) {
                Timber.w("The access check of the privileged channel did not settle for $app")
                accessCheckTimedOut.value = true
                if (refresh.value == null || refresh.value == RefreshStatus.Running) refresh.value = RefreshStatus.AccessUnchecked
                message.value = ListMessage.AccessCheckFailed
            }
        }
    }

    private fun startRefresh(restart: Boolean) {
        if (!restart && refreshJob?.isActive == true) return
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            refresh.value = RefreshStatus.Running
            val result = componentStatuses.refresh(app)
            readRunning()
            refresh.value = when (result) {
                is ReadResult.Success -> RefreshStatus.Done

                is ReadResult.Failure -> {
                    Timber.w("Cannot refresh $app: ${result.reason}")
                    // Not told while the channel is checked again: its answer decides what can be read.
                    if (accessOf(channel.state.value) != Access.Unchecked) message.value = ListMessage.RefreshFailed(result.reason)
                    RefreshStatus.Failed(result.reason)
                }
            }
        }
    }

    private suspend fun readRunning() {
        // Reading connects the channel, which may prompt; showing a list never asks.
        val result = if (channel.state.value is ChannelState.Ready) componentActions.runningServices(app) else null
        if (result is CallResult.Failure) Timber.d("No running services of $app: ${result.reason}")
        running.value = (result as? CallResult.Success)?.value
    }

    private data class Selection(val active: Boolean = false, val ids: Set<ComponentId> = emptySet())

    private data class Lists(
        val components: ComponentsUiState,
        val declaredComponentTabs: Set<AppDetailTabs>,
        val matchedRules: MatchedRulesUiState,
        val isRefreshing: Boolean,
        val refreshFailure: ReadFailure?,
        val accessCheckFailed: Boolean,
    )

    private data class SdkScanInput(
        val installed: InstalledApp?,
        val version: SdkCatalogVersion?,
        val access: Access,
        val accessTimedOut: Boolean,
        val retry: Long,
    )

    private sealed interface SdkScanState {
        data object Scanning : SdkScanState
        data class Done(val installed: InstalledApp?, val result: SdkCodeResult) : SdkScanState
    }

    private sealed interface RefreshStatus {
        data object Running : RefreshStatus
        data object Done : RefreshStatus
        data class Failed(val reason: ReadFailure) : RefreshStatus

        /** Nothing was read: the channel's first access check did not settle. */
        data object AccessUnchecked : RefreshStatus
    }

    /** What the privileged channel allows, as far as it changes what a refresh reads. */
    private sealed interface Access {
        data object Unchecked : Access
        data object None : Access
        data class Ready(val state: ChannelState.Ready) : Access
    }

    private fun accessOf(state: ChannelState): Access = when (state) {
        is ChannelState.Ready -> Access.Ready(state)
        is ChannelState.Unavailable -> if (state.reason == UnavailableReason.NOT_CHECKED) Access.Unchecked else Access.None
    }

    @AssistedFactory
    interface Factory {
        fun create(
            @Assisted("packageName") packageName: String,
            userId: Int?,
            @Assisted("tab") tab: String,
            searchKeyword: List<String>,
        ): ComponentListViewModel
    }

    private companion object {
        const val RUNNING_REREAD_DELAY_MILLIS = 300L

        /** How long the first access check may take before the screen says it could not be done. */
        const val ACCESS_CHECK_TIMEOUT_MILLIS = 10_000L

        fun tabOf(name: String): AppDetailTabs = try {
            AppDetailTabs.fromName(name)
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "Unknown tab $name, show the app info")
            AppDetailTabs.Info
        }
    }
}

/** How a failed call is explained to the user. */
internal fun CallFailure.toActionFailure(): ActionFailure = when (this) {
    CallFailure.ChannelUnavailable -> ActionFailure.NoAccess
    is CallFailure.NotPermitted -> ActionFailure.NotPermitted
    is CallFailure.TargetNotFound -> ActionFailure.NotFound
    is CallFailure.SystemError -> ActionFailure.SystemError(message)
}
