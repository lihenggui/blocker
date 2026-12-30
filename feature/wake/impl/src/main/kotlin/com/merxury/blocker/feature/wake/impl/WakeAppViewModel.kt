// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.feature.wake.impl

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.merxury.blocker.core.data.device.AppRestrictionRepository
import com.merxury.blocker.core.data.device.AppRestrictionRestoreResult
import com.merxury.blocker.core.data.device.AppRestrictionResult
import com.merxury.blocker.core.data.device.BackgroundUsageRepository
import com.merxury.blocker.core.data.device.BackgroundUsageResult
import com.merxury.blocker.core.data.device.InstalledAppRepository
import com.merxury.blocker.core.data.device.SelectedUserRepository
import com.merxury.blocker.core.data.repository.componentdetail.ComponentDetailRepository
import com.merxury.blocker.core.data.repository.userdata.UserDataRepository
import com.merxury.blocker.core.data.wake.WakeTrustedAppRepository
import com.merxury.blocker.core.domain.wake.ForceStopAppUseCase
import com.merxury.blocker.core.domain.wake.ObserveAppWakeStateUseCase
import com.merxury.blocker.core.domain.wake.ObservePotentialWakeEntriesUseCase
import com.merxury.blocker.core.domain.wake.ObserveWakeAvailabilityUseCase
import com.merxury.blocker.core.domain.wake.RestoreAppWakeChangesUseCase
import com.merxury.blocker.core.domain.wake.SetWakePathsBlockedUseCase
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.privileged.CallResult
import com.merxury.blocker.core.model.wake.PotentialWakeEntry
import com.merxury.blocker.core.model.wake.WakeAvailability
import com.merxury.blocker.core.model.wake.WakeBlockFailure
import com.merxury.blocker.core.model.wake.WakeBlockOutcome
import com.merxury.blocker.core.model.wake.WakePathBlock
import com.merxury.blocker.feature.wake.api.R.string
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// A changed switch falls back to the state on the page if the change does not reach it by then.
private const val PAGE_UPDATE_TIMEOUT_MILLIS = 2_000L

@HiltViewModel(assistedFactory = WakeAppViewModel.Factory::class)
internal class WakeAppViewModel @AssistedInject constructor(
    @Assisted packageName: String,
    observeState: ObserveAppWakeStateUseCase,
    observeAvailability: ObserveWakeAvailabilityUseCase,
    installedApps: InstalledAppRepository,
    selectedUsers: SelectedUserRepository,
    userData: UserDataRepository,
    componentDetails: ComponentDetailRepository,
    private val backgroundUsage: BackgroundUsageRepository,
    private val appRestriction: AppRestrictionRepository,
    observePotentialEntries: ObservePotentialWakeEntriesUseCase,
    private val setBlocked: SetWakePathsBlockedUseCase,
    private val forceStopApp: ForceStopAppUseCase,
    private val restore: RestoreAppWakeChangesUseCase,
    private val trustedApps: WakeTrustedAppRepository,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(packageName: String): WakeAppViewModel
    }

    private val appKey = AppKey(packageName, selectedUsers.ownUser)
    private val busy = MutableStateFlow(false)
    private val turnedSwitches = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    private val notices = MutableStateFlow<WakeNotice?>(null)
    private var pageChange: Job? = null
    private var nextNoticeId = 0L
    private var screenGeneration = 0L

    private val observed = observeState(packageName)
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(), replay = 1)

    private val showSystemApps = userData.userData.map { it.showSystemApps }.distinctUntilChanged()

    private val inventory = combine(installedApps.apps(appKey.userId), showSystemApps, ::Pair)
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(), replay = 1)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val potential = combine(observed, inventory) { state, (apps, showSystem) ->
        val appsByPackage = apps.associateBy { it.key.packageName }
        state.observedComponentNames(state.hiddenSystemPeers(appsByPackage, showSystem))
    }
        .distinctUntilChanged()
        .flatMapLatest { excluded -> observePotentialEntries(packageName, excluded) }
        .map<List<PotentialWakeEntry>, List<PotentialWakeEntry>?> { it }
        .onStart { emit(null) }
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(), replay = 1)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val detailed = combine(observed, potential) { state, entries ->
        state.visibleComponentNames() + entries.orEmpty().mapNotNull { it.state.path.component }
    }
        .distinctUntilChanged()
        .flatMapLatest(componentDetails::getLocalComponentDetails)
        .onStart { emit(emptyMap()) }

    private val data = combine(
        observed,
        observeAvailability().map { (it as? WakeAvailability.Ready)?.lastCheckedMillis }.distinctUntilChanged(),
        inventory,
        detailed,
        potential,
    ) { state, lastChecked, (apps, showSystem), details, entries ->
        buildWakeAppState(
            state,
            lastChecked,
            apps,
            details,
            entries.orEmpty(),
            potentialLoaded = entries != null,
            showSystemApps = showSystem,
        )
    }

    private val installRevisionChanges = installedApps.app(appKey)
        .map { it?.let { app -> Triple(app.apkPath, app.versionCode, app.lastUpdateTime) } }
        .distinctUntilChanged()
        .drop(1)

    private val dataWithTrust = combine(data, trustedApps.isTrusted(packageName)) { state, trusted ->
        state.copy(trusted = trusted)
    }

    private val state = combine(
        dataWithTrust,
        backgroundUsage.observe(appKey).onStart { emit(null) },
        appRestriction.observe(appKey).onStart { emit(null) },
        combine(busy, turnedSwitches, ::Pair),
        notices,
    ) { state, usage, restriction, (busy, turned), notice ->
        state.copy(background = usage, deepRestriction = restriction, busy = busy, turnedSwitches = turned, notice = notice)
    }

    val uiState = flow {
        coroutineScope {
            launch { installRevisionChanges.collect { refreshRestrictions() } }
            emitAll(state)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), WakeAppUiState(WakeAppIdentity(packageName)))

    fun refreshRestrictions() {
        viewModelScope.launch {
            // The repositories publish the readback to their observers, including unavailable settings.
            backgroundUsage.read(appKey)
            appRestriction.read(appKey)
        }
    }

    fun toggle(key: String, allowed: Boolean) = turn(key, allowed) {
        val state = uiState.value
        val row = state.controllableRows.firstOrNull { it.key == key && it.canToggle(state.background) } ?: return@turn false
        val paths = row.paths.filter { (it.block != WakePathBlock.NONE) == allowed }
        val outcome = row.automatic?.let { setBlocked(listOf(it), blocked = !allowed) } ?: setBlocked(paths, blocked = !allowed)
        if (outcome.failure != null) {
            val component = paths.singleOrNull()?.path?.component.takeIf { !allowed }
            show(blockFailureText(outcome.failure, outcome.done.size, (paths.size - outcome.done.size).coerceAtLeast(1), component))
        }
        outcome.failure == null
    }

    fun setBackgroundAllowed(allowed: Boolean) = turn(BACKGROUND_CHOICE, allowed) {
        val usage = uiState.value.background
        if (usage == null || !usage.changeable || usage.allowed == allowed) return@turn false
        val failure = changeBackground(allowed).failure
        if (failure != null) show(blockFailureText(failure, 0, 1))
        failure == null
    }

    fun setDeepRestricted(restricted: Boolean) = turn(DEEP_RESTRICTION_CHOICE, restricted) {
        val current = uiState.value.deepRestriction
        if (current == null || !current.changeable || (if (restricted) current.active else !current.anyActive)) return@turn false
        val failure = changeDeepRestriction(restricted).failure
        if (failure != null) show(blockFailureText(failure, 0, 1))
        failure == null
    }

    fun blockAll(selected: Set<String>) {
        val shown = uiState.value
        if (shown.trusted) return
        val chosen = shown.choices.map { it.key }.filter { it in selected && it != FORCE_STOP_CHOICE }
        // Every switch but the deep restriction allows something, so blocking turns it off.
        act(chosen.associateWith { it == DEEP_RESTRICTION_CHOICE }) {
            val state = uiState.value
            if (state.trusted) return@act emptySet()
            val usage = state.background
            val rows = state.blockableRows.filter { it.key in selected }
            val paths = rows.flatMap { it.paths }
            // A selected path for this app already owns the setting change and its undo.
            val backgroundHandledByPaths = paths.any { it.canRestrictBackground(appKey.packageName) }
            val turnOffBackground = BACKGROUND_CHOICE in selected && usage?.allowed == true && usage.changeable && !backgroundHandledByPaths
            val enableDeepRestriction = DEEP_RESTRICTION_CHOICE in selected && state.canEnableDeepRestriction
            if (rows.isEmpty() && !turnOffBackground && !enableDeepRestriction) return@act emptySet()

            val allowed = rows.associateWith { row ->
                row.paths.filter { it.block == WakePathBlock.NONE }.map { it.path.pathKey }.toSet() + listOfNotNull(row.automatic?.pathId)
            }
            val result = setBlocked.blockWithUndo(paths, rows.mapNotNull { it.automatic })
            val backgroundResult = if (turnOffBackground) changeBackground(false) else null
            val deepResult = if (enableDeepRestriction) changeDeepRestriction(true) else null

            val completedRows = rows.filter { row -> allowed.getValue(row).all { it in result.outcome.done } }
            val completed = completedRows.size
            val backgroundChanged = backgroundResult?.done?.isNotEmpty() == true
            val deepRestrictionChanged = deepResult?.done?.isNotEmpty() == true
            val undo = WakeUndo.Block(result.undo, backgroundChanged, deepRestrictionChanged)
                .takeIf { result.undo.hasChanges || backgroundChanged || deepRestrictionChanged }
            val settingsFailures = listOfNotNull(backgroundResult?.failure, deepResult?.failure)
            val failure = result.outcome.failure ?: settingsFailures.firstOrNull()
            val failed = rows.size - completed + settingsFailures.size
            val totalCompleted = completed + (if (backgroundChanged) 1 else 0) + (if (deepRestrictionChanged) 1 else 0)
            val anyChanged = result.outcome.done.isNotEmpty() || result.undo.hasChanges || backgroundChanged || deepRestrictionChanged
            val forceStopFailed = FORCE_STOP_CHOICE in selected && anyChanged && forceStopApp(appKey.packageName) is CallResult.Failure
            val blockNotice = if (failed == 0 && failure == null) {
                blockedCount(totalCompleted)
            } else {
                blockFailureText(failure, totalCompleted, failed)
            }
            val text = if (forceStopFailed) {
                val stopNotice = WakeText.Resource(string.feature_wake_api_force_stop_failed, state.app.label)
                WakeText.Resource(string.feature_wake_api_list_pair, blockNotice, stopNotice)
            } else {
                blockNotice
            }
            show(text, undo)
            buildSet {
                completedRows.mapTo(this) { it.key }
                if (backgroundChanged) add(BACKGROUND_CHOICE)
                if (deepRestrictionChanged) add(DEEP_RESTRICTION_CHOICE)
            }
        }
    }

    fun setTrusted(trusted: Boolean) = act {
        val state = uiState.value
        if (state.trusted == trusted) return@act emptySet()
        if (trusted && !state.installed) return@act emptySet()
        val previousSigners = if (!trusted) trustedApps.trustedSigners(appKey.packageName) else null
        val saved = trustedApps.setTrusted(appKey.packageName, trusted)
        if (!saved) {
            show(WakeText.Resource(string.feature_wake_api_trust_failed, state.app.label))
            return@act emptySet()
        }
        val messageRes = if (trusted) string.feature_wake_api_trusted_notice else string.feature_wake_api_untrusted_notice
        val undo = WakeUndo.Trust(
            expectedCurrent = trusted,
            previous = state.trusted,
            expectedSigners = previousSigners.takeIf { state.trusted },
        )
        show(WakeText.Resource(messageRes, state.app.label), undo)
        emptySet()
    }

    fun restoreAll() = act {
        val result = restore(appKey.packageName)
        val undo = result.undo?.let(WakeUndo::Restore)
        val text = result.outcome.failure?.let { blockFailureText(it, 0, 1) }
            ?: WakeText.Resource(string.feature_wake_api_restored, uiState.value.app.label)
        show(text, undo)
        emptySet()
    }

    fun undo(id: Long) {
        val token = notices.value?.takeIf { it.id == id }?.undo ?: return
        act {
            val failure = when (token) {
                is WakeUndo.Block -> {
                    val outcome = setBlocked.undo(token.token)
                    val backgroundFailure = if (token.background) changeBackground(true).failure else null
                    val deepFailure = if (token.deepRestrictionChanged) {
                        (appRestriction.restoreOwned(appKey) as? AppRestrictionRestoreResult.Failure)?.reason?.wakeFailure()
                    } else {
                        null
                    }
                    outcome.failure ?: backgroundFailure ?: deepFailure
                }

                is WakeUndo.Restore -> restore.undo(token.token).failure

                is WakeUndo.Trust -> {
                    if (uiState.value.trusted != token.expectedCurrent) {
                        null
                    } else if (token.previous && token.expectedSigners == null) {
                        WakeBlockFailure.SystemError(null)
                    } else if (trustedApps.setTrusted(appKey.packageName, token.previous, expectedSigners = token.expectedSigners)) {
                        null
                    } else {
                        WakeBlockFailure.SystemError(null)
                    }
                }
            }
            if (failure != null) show(WakeText.Resource(string.feature_wake_api_undo_failed))
            emptySet()
        }
    }

    fun dismissNotice(id: Long) {
        if (notices.value?.id == id) notices.value = null
    }

    fun leaveScreen() {
        screenGeneration++
        notices.value = null
    }

    /**
     * Moves one switch to [checked] at once while [change] applies it. Only this switch ignores
     * taps meanwhile. It goes back if [change] returns false.
     */
    private fun turn(key: String, checked: Boolean, change: suspend Visit.() -> Boolean) {
        if (busy.value || key in turnedSwitches.value) return
        notices.value = null
        turnedSwitches.update { it + (key to checked) }
        val visit = Visit()
        viewModelScope.launch {
            // The switch has moved, so finish the change even if the user leaves.
            val changed = withContext(NonCancellable) { visit.change() }
            if (changed) releaseWhenShown(key, checked) else turnedSwitches.update { it - key }
        }
    }

    /**
     * Runs one change of the whole page at a time, after the switches that are still changing.
     * [switches] move at once, and those [action] does not return go back.
     */
    private fun act(switches: Map<String, Boolean> = emptyMap(), action: suspend Visit.() -> Set<String>) {
        if (busy.value) return
        busy.value = true
        notices.value = null
        val visit = Visit()
        // The last change of the page has ended and at most waits for the page to show it.
        pageChange?.cancel()
        pageChange = viewModelScope.launch {
            val changed = try {
                turnedSwitches.first { it.isEmpty() }
                turnedSwitches.value = switches
                visit.action()
            } finally {
                busy.value = false
            }
            turnedSwitches.update { it - (switches.keys - changed) }
            for ((key, checked) in switches.filterKeys { it in changed }) {
                launch(start = CoroutineStart.UNDISPATCHED) { releaseWhenShown(key, checked) }
            }
        }
    }

    /** Keeps a changed switch in its position until the page shows it, so that it does not jump back. */
    private suspend fun releaseWhenShown(key: String, checked: Boolean) {
        try {
            withTimeoutOrNull(PAGE_UPDATE_TIMEOUT_MILLIS) {
                uiState.first { (it.systemSwitch(key) ?: checked) == checked }
            }
        } finally {
            turnedSwitches.update { it - key }
        }
    }

    private suspend fun changeBackground(allowed: Boolean): WakeBlockOutcome {
        val failure = when (val result = backgroundUsage.setAllowed(appKey, allowed)) {
            is BackgroundUsageResult.Success -> WakeBlockFailure.BackgroundNotChangeable.takeIf { result.value.allowed != allowed }
            is BackgroundUsageResult.Failure -> result.reason.wakeFailure()
        }
        return WakeBlockOutcome(if (failure == null) setOf(BACKGROUND_CHOICE) else emptySet(), failure)
    }

    private suspend fun changeDeepRestriction(restricted: Boolean): WakeBlockOutcome {
        val failure = when (val result = appRestriction.setDeepRestricted(appKey, restricted)) {
            is AppRestrictionResult.Failure -> result.reason.wakeFailure()

            is AppRestrictionResult.Success -> {
                val value = result.value
                val matches = if (restricted) value.active else !value.anyActive
                WakeBlockFailure.SystemError(null).takeUnless { matches }
            }
        }
        return WakeBlockOutcome(if (failure == null) setOf(DEEP_RESTRICTION_CHOICE) else emptySet(), failure)
    }

    /** The visit an action started in. It may finish after navigation, even when the page is open again. */
    private inner class Visit {
        private val generation = screenGeneration

        fun show(text: WakeText, undo: WakeUndo? = null) {
            if (generation == screenGeneration) notices.value = WakeNotice(++nextNoticeId, text, undo)
        }
    }
}
