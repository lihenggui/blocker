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

package com.merxury.blocker.core.domain.autorule

import com.merxury.blocker.core.data.device.ComponentStatusRepository
import com.merxury.blocker.core.data.device.FirewallRead
import com.merxury.blocker.core.data.device.InstalledAppRepository
import com.merxury.blocker.core.data.device.SdkCodeRepository
import com.merxury.blocker.core.data.device.SdkCodeResult
import com.merxury.blocker.core.data.device.SdkManifestCatalog
import com.merxury.blocker.core.data.device.SelectedUserRepository
import com.merxury.blocker.core.data.device.SyncAdapterRepository
import com.merxury.blocker.core.data.history.OperationHistoryRepository
import com.merxury.blocker.core.data.history.OperationRecorder
import com.merxury.blocker.core.data.repository.autorule.AutoBlockNotifier
import com.merxury.blocker.core.data.repository.autorule.AutoRuleRepository
import com.merxury.blocker.core.data.repository.generalrule.GeneralRuleRepository
import com.merxury.blocker.core.data.repository.userdata.UserDataRepository
import com.merxury.blocker.core.data.sdkhook.SdkHookRepository
import com.merxury.blocker.core.data.sdkhook.evaluateSdkHookEligibility
import com.merxury.blocker.core.di.ApplicationScope
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.domain.control.GetControlLayersUseCase
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.autorule.AutoBlockAppEvent
import com.merxury.blocker.core.model.autorule.AutoBlockApplyProgress
import com.merxury.blocker.core.model.autorule.AutoBlockApplySummary
import com.merxury.blocker.core.model.autorule.AutoBlockPackageState
import com.merxury.blocker.core.model.autorule.AutoBlockRule
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentStatus
import com.merxury.blocker.core.model.component.ControlLayer
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ControlEvent
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.control.ControlRequest
import com.merxury.blocker.core.model.control.ControlResult
import com.merxury.blocker.core.model.control.layersFor
import com.merxury.blocker.core.model.control.meets
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.normalizeGeneralRuleId
import com.merxury.blocker.core.model.history.OperationSource
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.sdk.SdkHookEligibility
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.model.sdk.SdkHookToggleResult
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.model.system.ReadResult
import com.merxury.blocker.core.privileged.PrivilegedChannel
import com.merxury.blocker.core.privileged.withoutPermissionPrompts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Evaluates configured [AutoBlockRule] entries against newly installed and updated user apps.
 *
 * Each capability (components vs. SDK initialization) is tracked independently per installation so
 * fresh installs and reinstalls evaluate all selected rules, while app updates only apply rules for
 * SDKs that the update added (preserving manual resets) and refresh existing SDK initialization
 * hooks for the new APK. [AutoBlockBaseline] records the SDKs that installed apps already contain.
 */
@Singleton
class AutoBlockEngine internal constructor(
    private val autoRules: AutoRuleRepository,
    private val userData: UserDataRepository,
    private val generalRules: GeneralRuleRepository,
    private val installedApps: InstalledAppRepository,
    private val componentStatuses: ComponentStatusRepository,
    private val syncAdapters: SyncAdapterRepository,
    private val sdkCode: SdkCodeRepository,
    private val sdkHooks: SdkHookRepository,
    private val layersFor: GetControlLayersUseCase,
    private val operationRecorder: OperationRecorder,
    private val operationHistory: OperationHistoryRepository,
    private val channel: PrivilegedChannel,
    private val selectedUsers: SelectedUserRepository,
    private val notifier: AutoBlockNotifier,
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowMillis: () -> Long,
) {
    @Inject
    constructor(
        autoRules: AutoRuleRepository,
        userData: UserDataRepository,
        generalRules: GeneralRuleRepository,
        installedApps: InstalledAppRepository,
        componentStatuses: ComponentStatusRepository,
        syncAdapters: SyncAdapterRepository,
        sdkCode: SdkCodeRepository,
        sdkHooks: SdkHookRepository,
        layersFor: GetControlLayersUseCase,
        operationRecorder: OperationRecorder,
        operationHistory: OperationHistoryRepository,
        channel: PrivilegedChannel,
        selectedUsers: SelectedUserRepository,
        notifier: AutoBlockNotifier,
        @ApplicationScope appScope: CoroutineScope,
        @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    ) : this(
        autoRules = autoRules,
        userData = userData,
        generalRules = generalRules,
        installedApps = installedApps,
        componentStatuses = componentStatuses,
        syncAdapters = syncAdapters,
        sdkCode = sdkCode,
        sdkHooks = sdkHooks,
        layersFor = layersFor,
        operationRecorder = operationRecorder,
        operationHistory = operationHistory,
        channel = channel,
        selectedUsers = selectedUsers,
        notifier = notifier,
        appScope = appScope,
        ioDispatcher = ioDispatcher,
        nowMillis = System::currentTimeMillis,
    )

    private val mutex = Mutex()
    private val baseline = AutoBlockBaseline(
        autoRules = autoRules,
        generalRules = generalRules,
        installedApps = installedApps,
        componentStatuses = componentStatuses,
        sdkCode = sdkCode,
        sdkHooks = sdkHooks,
        ownUser = selectedUsers.ownUser,
        nowMillis = nowMillis,
    )
    private val activeApplyLock = Any()
    private var activeApply: Deferred<AutoBlockApplySummary>? = null

    private val _applyProgress = MutableStateFlow<AutoBlockApplyProgress?>(null)
    val applyProgress: StateFlow<AutoBlockApplyProgress?> = _applyProgress.asStateFlow()

    private val _applyCompletions = MutableSharedFlow<AutoBlockApplySummary>(extraBufferCapacity = 1)
    val applyCompletions: SharedFlow<AutoBlockApplySummary> = _applyCompletions.asSharedFlow()

    /**
     * Seeds baselines for existing installed apps first, then persists `autoBlockEnabled = true`.
     * Runs non-cancellably in application scope so leaving the settings screen mid-seed cannot
     * leave automatic blocking enabled without baselines.
     */
    suspend fun enableWithBaseline(user: UserId = selectedUsers.ownUser): Boolean = withContext(appScope.coroutineContext + ioDispatcher + NonCancellable) {
        mutex.withLock {
            if (!baseline.seed(user, activeRules())) {
                Timber.w("Could not refresh installed apps to seed auto-block baseline for user %d", user.value)
                return@withLock false
            }
            userData.setAutoBlockEnabled(true)
            true
        }
    }

    /**
     * Saves [changes], removing rules with both capabilities off, and turns automatic blocking on
     * when a capability was added. SDKs that installed apps already contain are recorded first, so
     * a new rule only affects later installs and SDKs added by later updates. Returns false without
     * saving anything when they cannot be recorded.
     */
    suspend fun saveRules(changes: List<AutoBlockRule>, user: UserId = selectedUsers.ownUser): Boolean = storeRules(user, changes, replaceAll = false)

    /** Replaces every rule with [rules] in the same way as [saveRules], and turns automatic blocking on unless [rules] is empty. */
    suspend fun replaceRules(rules: List<AutoBlockRule>, user: UserId = selectedUsers.ownUser): Boolean = storeRules(user, rules, replaceAll = true)

    /**
     * Cannot be cancelled, so leaving the settings screen does not drop a change. Takes the lock
     * before switching dispatchers so that changes are saved in the order they were made.
     */
    private suspend fun storeRules(
        user: UserId,
        changes: List<AutoBlockRule>,
        replaceAll: Boolean,
    ): Boolean = withContext(NonCancellable) {
        mutex.withLock {
            withContext(ioDispatcher) { storeRulesLocked(user, changes, replaceAll) }
        }
    }

    private suspend fun storeRulesLocked(
        user: UserId,
        changes: List<AutoBlockRule>,
        replaceAll: Boolean,
    ): Boolean {
        val current = activeRules()
        val currentById = current.associateBy { normalizeGeneralRuleId(it.ruleId) }
        val added = changes.map { it.addedTo(currentById[normalizeGeneralRuleId(it.ruleId)]) }.filter { it.isActive }
        val enabled = userData.userData.first().autoBlockEnabled
        val turnOn = !enabled && (added.isNotEmpty() || (replaceAll && changes.any { it.isActive }))
        val recorded = when {
            turnOn || (added.isNotEmpty() && current.isEmpty()) -> baseline.seed(user, current + changes)
            added.isNotEmpty() -> baseline.recordSelectedRules(user, added)
            else -> true
        }
        if (!recorded) {
            Timber.w("Could not record existing SDKs, auto-block rules for user %d were not saved", user.value)
            return false
        }
        if (replaceAll) autoRules.replaceRules(changes) else autoRules.setRules(changes)
        if (turnOn) userData.setAutoBlockEnabled(true)
        return true
    }

    /**
     * Records the SDKs that a newly installed catalog recognizes in already evaluated apps. Follow
     * it with [resolveInitBaseline]. Returns false when the catalog cannot be read yet.
     */
    suspend fun recordCatalogChange(user: UserId = selectedUsers.ownUser): Boolean = withContext(ioDispatcher) {
        mutex.withLock {
            val rules = activeRules()
            if (rules.isEmpty() || !userData.userData.first().autoBlockEnabled) return@withLock true
            baseline.recordRecognizedSdks(user, rules)
        }
    }

    /**
     * Scans installed apps for the SDKs selected for initialization blocking and clears the ones an
     * app does not contain, so that a later update adding them is detected. The lock is only held
     * while a result is stored because a scan can take seconds per app.
     */
    suspend fun resolveInitBaseline(user: UserId = selectedUsers.ownUser) = withContext(ioDispatcher) {
        withoutPermissionPrompts {
            val initRuleIds = activeRules().initRuleIds()
            if (initRuleIds.isEmpty() || !userData.userData.first().autoBlockEnabled) return@withoutPermissionPrompts
            for (app in baseline.eligibleApps(user)) {
                val state = autoRules.getPackageState(app.key)?.takeIf { it.isSameInstall(app) } ?: continue
                val catalogRevision = sdkCode.manifestCatalog().catalogRevision
                val absent = baseline.findAbsentInitRules(app, state.appliedInitRuleIds intersect initRuleIds)
                if (absent.isEmpty()) continue
                mutex.withLock {
                    // A newer catalog may recognize an SDK that this scan could not find.
                    if (sdkCode.manifestCatalog().catalogRevision == catalogRevision) {
                        baseline.clearAbsentInitRules(state, absent)
                    }
                }
            }
        }
    }

    /**
     * Quietly reconciles [targetPackage] (or all user apps when null) against configured rules.
     * Runs under [withoutPermissionPrompts] so unattended background work never triggers su or
     * Shizuku prompts; returns false when retryable work remains.
     */
    suspend fun reconcile(
        user: UserId = selectedUsers.ownUser,
        targetPackage: String? = null,
    ): Boolean = withContext(ioDispatcher) {
        withoutPermissionPrompts {
            mutex.withLock {
                val prefs = userData.userData.first()
                val rules = activeRules()
                if (!prefs.autoBlockEnabled || rules.isEmpty()) {
                    if (targetPackage != null) {
                        reconcileExistingInitHooksOnUpdate(user, targetPackage)
                    }
                    return@withLock true
                }

                val needsComponents = rules.any { it.blockComponents }
                val needsInit = rules.any { it.blockInit } && user == selectedUsers.ownUser
                val channelReady = if (needsComponents) {
                    channel.connectIfGranted() is ChannelState.Ready
                } else {
                    true
                }
                if (needsComponents && !channelReady && !needsInit) {
                    Timber.d("Auto-block waiting for privileged channel before evaluating apps")
                    return@withLock false
                }

                val refreshResult = if (targetPackage == null) {
                    installedApps.refresh(user)
                } else {
                    installedApps.refreshApp(AppKey(targetPackage, user))
                }
                if (refreshResult is ReadResult.Failure) {
                    Timber.w("Auto-block could not refresh installed apps: %s", refreshResult.reason)
                    return@withLock false
                }

                val apps = baseline.eligibleApps(user)
                if (targetPackage == null) {
                    autoRules.pruneMissingPackages(user, apps.mapTo(hashSetOf()) { it.key.packageName })
                } else if (apps.none { it.key.packageName == targetPackage }) {
                    autoRules.deletePackageState(AppKey(targetPackage, user))
                    return@withLock true
                }

                val candidates = if (targetPackage != null) {
                    apps.filter { it.key.packageName == targetPackage }
                } else {
                    apps
                }
                if (candidates.isEmpty()) return@withLock true

                val existingStates = autoRules.getPackageStates(user).associateBy { it.app.packageName }
                val context = buildExecutionContext(rules, user, componentChannelReady = channelReady)
                    ?: run {
                        Timber.d("Auto-block deferring evaluation until SDK catalog snapshot is ready")
                        return@withLock false
                    }
                var allSucceeded = true
                for (app in candidates) {
                    val previous = existingStates[app.key.packageName]
                    val evaluated = evaluateOneApp(
                        app = app,
                        previous = previous,
                        context = context,
                        forceAllRules = false,
                        sendNotification = true,
                    )
                    if (!evaluated.succeeded) allSucceeded = false
                }
                allSucceeded && (!needsComponents || channelReady)
            }
        }
    }

    /**
     * Requests interactive privileged access while the initiating screen is foregrounded, then
     * launches an application-scoped Apply Now batch so closing the settings screen does not
     * cancel remaining apps or prompt in the background.
     */
    suspend fun startApplyToInstalledApps(user: UserId = selectedUsers.ownUser): Deferred<AutoBlockApplySummary> {
        synchronized(activeApplyLock) {
            activeApply?.takeIf { it.isActive }?.let { return it }
        }
        // Waits for rules that are still being saved.
        val needsComponents = mutex.withLock {
            withContext(ioDispatcher) { activeRules().any { it.blockComponents } }
        }
        if (needsComponents) {
            channel.connect()
        }
        return synchronized(activeApplyLock) {
            activeApply?.takeIf { it.isActive }?.let { return it }
            appScope.async(ioDispatcher) {
                _applyProgress.value = AutoBlockApplyProgress(done = 0, total = 0)
                try {
                    val summary = withoutPermissionPrompts {
                        applyToInstalledApps(user, interactive = false) { done, total ->
                            _applyProgress.value = AutoBlockApplyProgress(done = done, total = total)
                        }
                    }
                    _applyCompletions.tryEmit(summary)
                    summary
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "Failed to apply auto-block rules to installed apps")
                    val failure = AutoBlockApplySummary(failedApps = 1)
                    _applyCompletions.tryEmit(failure)
                    failure
                } finally {
                    _applyProgress.value = null
                    synchronized(activeApplyLock) { activeApply = null }
                }
            }.also { activeApply = it }
        }
    }

    /**
     * Explicitly applies all currently selected rules to installed user apps. Uses foreground
     * channel connection when [interactive] is true, or quiet permission checks when invoked
     * from a background continuation.
     */
    suspend fun applyToInstalledApps(
        user: UserId = selectedUsers.ownUser,
        interactive: Boolean = true,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): AutoBlockApplySummary = withContext(ioDispatcher) {
        mutex.withLock {
            val rules = activeRules()
            if (rules.isEmpty()) return@withLock AutoBlockApplySummary()

            val needsComponents = rules.any { it.blockComponents }
            val needsInit = rules.any { it.blockInit } && user == selectedUsers.ownUser
            val channelReady = if (needsComponents) {
                val state = if (interactive) channel.connect() else channel.connectIfGranted()
                state is ChannelState.Ready
            } else {
                true
            }
            if (needsComponents && !channelReady && !needsInit) {
                return@withLock AutoBlockApplySummary(failedApps = 1)
            }

            if (installedApps.refresh(user) is ReadResult.Failure) {
                return@withLock AutoBlockApplySummary(failedApps = 1)
            }
            val apps = baseline.eligibleApps(user)
            autoRules.pruneMissingPackages(user, apps.mapTo(hashSetOf()) { it.key.packageName })
            val existingStates = autoRules.getPackageStates(user).associateBy { it.app.packageName }
            val context = buildExecutionContext(rules, user, componentChannelReady = channelReady)
                ?: return@withLock AutoBlockApplySummary(failedApps = 1)

            var appsChanged = 0
            var componentsBlocked = 0
            var initBlocked = 0
            var outOfScopeInitApps = 0
            var failedApps = 0

            apps.forEachIndexed { index, app ->
                onProgress(index, apps.size)
                val outcome = evaluateOneApp(
                    app = app,
                    previous = existingStates[app.key.packageName],
                    context = context,
                    forceAllRules = true,
                    sendNotification = false,
                )
                if (!outcome.succeeded) {
                    failedApps++
                }
                if (outcome.componentsBlocked > 0 || outcome.initBlockedCount > 0) {
                    appsChanged++
                }
                componentsBlocked += outcome.componentsBlocked
                initBlocked += outcome.initBlockedCount
                if (outcome.outOfScopeInitCount > 0) outOfScopeInitApps++
            }
            onProgress(apps.size, apps.size)
            AutoBlockApplySummary(
                appsChanged = appsChanged,
                componentsBlocked = componentsBlocked,
                initBlocked = initBlocked,
                outOfScopeInitApps = outOfScopeInitApps,
                failedApps = failedApps,
            )
        }
    }

    /**
     * Reverses both component changes and SDK initialization hooks applied by an auto-block event.
     * Runs quietly without permission prompts and returns false if any target was skipped, failed,
     * or could not be verified.
     */
    suspend fun undoAutoBlock(
        operationId: Long?,
        app: AppKey,
        blockedInitSdkIds: Set<String>,
        expectedFirstInstallTimeMs: Long = 0L,
    ): Boolean = withContext(ioDispatcher) {
        withoutPermissionPrompts {
            mutex.withLock {
                var ok = true
                if (operationId != null) {
                    if (channel.connectIfGranted() is ChannelState.Ready) {
                        val result = operationHistory.undoOperation(operationId)
                        if (result.failed > 0 || result.skipped > 0) ok = false
                    } else {
                        ok = false
                    }
                }
                if (blockedInitSdkIds.isNotEmpty()) {
                    if (app.userId != selectedUsers.ownUser) {
                        ok = false
                    } else {
                        installedApps.refreshApp(app)
                        val installed = installedApps.apps(app.userId).first().firstOrNull { it.key == app }
                        val sameInstall = installed != null &&
                            (expectedFirstInstallTimeMs <= 0L || installed.firstInstallTime.toEpochMilliseconds() == expectedFirstInstallTimeMs)
                        val scan = if (sameInstall) {
                            sdkCode.scan(installed, includeStartup = true) as? SdkCodeResult.Scanned
                        } else {
                            null
                        }
                        if (installed != null && sameInstall && scan != null) {
                            val matchesById = scan.matches.associateBy { normalizeGeneralRuleId(it.sdkId) }
                            blockedInitSdkIds.forEach { rawId ->
                                val match = matchesById[normalizeGeneralRuleId(rawId)]
                                if (match == null) {
                                    ok = false
                                } else {
                                    val result = sdkHooks.setSdkBlocked(installed, scan, match, blocked = false)
                                    if (result !is SdkHookToggleResult.Applied) ok = false
                                }
                            }
                        } else {
                            ok = false
                        }
                    }
                }
                ok
            }
        }
    }

    private suspend fun reconcileExistingInitHooksOnUpdate(user: UserId, packageName: String) {
        if (user != selectedUsers.ownUser) return
        val appKey = AppKey(packageName, user)
        if (sdkHooks.getBlockedSdkIds(appKey).isEmpty()) return
        if (!sdkHooks.probeExtensionStatus().isExtensionActive()) return
        installedApps.refreshApp(appKey)
        val app = installedApps.apps(user).first().firstOrNull { it.key == appKey } ?: return
        val scan = sdkCode.scan(app, includeStartup = true) as? SdkCodeResult.Scanned ?: return
        sdkHooks.refreshAndReconcile(app, scan)
    }

    private suspend fun buildExecutionContext(
        rules: List<AutoBlockRule>,
        user: UserId,
        componentChannelReady: Boolean,
    ): ExecutionContext? {
        val allCatalog = generalRules.getGeneralRules().first()
        if (allCatalog.isEmpty()) return null
        val ruleById = rules.associateBy { normalizeGeneralRuleId(it.ruleId) }
        val catalogRules = allCatalog.selectedBy(rules)
        val componentCatalogRules = catalogRules.filterKeys { ruleById[it]?.blockComponents == true }
        val manifestCatalog = sdkCode.manifestCatalog()
        if (componentCatalogRules.isNotEmpty() && manifestCatalog.isUnavailable()) {
            return null
        }
        val layers = if (componentChannelReady && componentCatalogRules.isNotEmpty()) layersFor(ControlGoal.BLOCK) else null
        var cachedExtensionActive: Boolean? = null
        return ExecutionContext(
            user = user,
            rulesById = ruleById,
            catalogRules = catalogRules,
            componentCatalogRules = componentCatalogRules,
            manifestCatalog = manifestCatalog,
            layers = layers,
            isExtensionActive = {
                cachedExtensionActive ?: sdkHooks.probeExtensionStatus().isExtensionActive().also {
                    cachedExtensionActive = it
                }
            },
        )
    }

    private suspend fun evaluateOneApp(
        app: InstalledApp,
        previous: AutoBlockPackageState?,
        context: ExecutionContext,
        forceAllRules: Boolean,
        sendNotification: Boolean,
    ): AppEvaluationOutcome {
        val installTime = app.firstInstallTime.toEpochMilliseconds()
        val updateTime = app.lastUpdateTime.toEpochMilliseconds()
        val isSameInstall = previous != null && previous.isSameInstall(app)
        val isSameVersion = previous != null && previous.isEvaluated(app)
        if (!forceAllRules && isSameVersion) {
            return AppEvaluationOutcome(succeeded = true)
        }
        val isFirstEvaluation = !isSameInstall || previous.versionCode == UNEVALUATED_VERSION_MARKER
        val isAppUpdate = isSameInstall && !isFirstEvaluation && !isSameVersion && previous.versionCode != PENDING_VERSION_MARKER
        val alreadyAppliedComponents = if (isSameInstall && !forceAllRules) previous.appliedRuleIds else emptySet()
        val alreadyAppliedInit = if (isSameInstall && !forceAllRules) previous.appliedInitRuleIds else emptySet()

        val componentOutcome = if (context.componentCatalogRules.isEmpty()) {
            ComponentBlockResult(succeeded = true)
        } else if (context.layers == null) {
            ComponentBlockResult(succeeded = false)
        } else {
            val refresh = componentStatuses.refreshIfReadable(app.key, FirewallRead.IF_AVAILABLE)
            if (refresh is ReadResult.Failure) {
                Timber.w("Deferring auto-block for %s because component refresh failed: %s", app.key, refresh.reason)
                ComponentBlockResult(succeeded = false)
            } else {
                val cachedComponents = componentStatuses.components(app.key).first()
                val componentMatches = AutoBlockMatcher.matchPackageComponents(
                    components = cachedComponents,
                    rules = context.componentCatalogRules,
                    manifestCatalog = context.manifestCatalog,
                )
                val pendingComponentRuleIds = componentMatches.keys - alreadyAppliedComponents
                blockMatchedComponents(
                    app = app,
                    matchedByRule = componentMatches.filterKeys { it in pendingComponentRuleIds },
                    layers = context.layers,
                )
            }
        }

        val initOutcome = applyInitRules(
            app = app,
            isNewApk = isFirstEvaluation || isAppUpdate,
            alreadyAppliedInit = alreadyAppliedInit,
            context = context,
        )

        val fullySucceeded = componentOutcome.succeeded && !initOutcome.hadTransientFailure
        val checkpointComplete = fullySucceeded && !initOutcome.hasPendingWork
        val mergedComponentRules = if (isSameInstall) {
            previous.appliedRuleIds + componentOutcome.completedRuleIds
        } else {
            componentOutcome.completedRuleIds
        }
        val mergedInitRules = if (isSameInstall) {
            previous.appliedInitRuleIds + initOutcome.appliedRuleIds
        } else {
            initOutcome.appliedRuleIds
        }

        if (checkpointComplete) {
            autoRules.upsertPackageStates(
                listOf(
                    AutoBlockPackageState(
                        app = app.key,
                        firstInstallTime = installTime,
                        lastUpdateTime = updateTime,
                        versionCode = app.versionCode,
                        appliedRuleIds = mergedComponentRules,
                        appliedInitRuleIds = mergedInitRules,
                        evaluatedAt = nowMillis(),
                    ),
                ),
            )
        } else if (!isFirstEvaluation || componentOutcome.completedRuleIds.isNotEmpty() || initOutcome.appliedRuleIds.isNotEmpty()) {
            // Keep a pending version marker so retries or extension/scope recovery can finish
            // remaining work without repeating capabilities that already completed.
            autoRules.upsertPackageStates(
                listOf(
                    AutoBlockPackageState(
                        app = app.key,
                        firstInstallTime = installTime,
                        lastUpdateTime = if (isSameInstall && !isFirstEvaluation) previous.lastUpdateTime else PENDING_VERSION_MARKER,
                        versionCode = if (isSameInstall && !isFirstEvaluation) previous.versionCode else PENDING_VERSION_MARKER,
                        appliedRuleIds = mergedComponentRules,
                        appliedInitRuleIds = mergedInitRules,
                        evaluatedAt = nowMillis(),
                    ),
                ),
            )
        }

        if (sendNotification && (componentOutcome.blockedCount > 0 || initOutcome.blockedSdkIds.isNotEmpty())) {
            val matchedRuleIds = (componentOutcome.changedRuleIds + initOutcome.blockedSdkIds + initOutcome.outOfScopeSdkIds).distinct()
            val names = matchedRuleIds.map { id -> context.catalogRules[id]?.name ?: id }
            notifier.notify(
                AutoBlockAppEvent(
                    app = app.key,
                    appLabel = app.label.ifBlank { app.key.packageName },
                    operationId = componentOutcome.operationId,
                    componentsBlocked = componentOutcome.blockedCount,
                    blockedInitSdkIds = initOutcome.blockedSdkIds,
                    outOfScopeInitSdkIds = initOutcome.outOfScopeSdkIds,
                    matchedRuleNames = names,
                    isAppUpdate = isAppUpdate,
                    firstInstallTimeMs = installTime,
                ),
            )
        }

        return AppEvaluationOutcome(
            succeeded = fullySucceeded,
            componentsBlocked = componentOutcome.blockedCount,
            initBlockedCount = initOutcome.blockedSdkIds.size,
            outOfScopeInitCount = initOutcome.outOfScopeSdkIds.size,
        )
    }

    private suspend fun blockMatchedComponents(
        app: InstalledApp,
        matchedByRule: Map<String, List<ComponentStatus>>,
        layers: Set<ControlLayer>,
    ): ComponentBlockResult {
        if (matchedByRule.isEmpty()) return ComponentBlockResult(succeeded = true)
        val toBlockByComponent = LinkedHashMap<ComponentDeclaration, MutableSet<String>>()
        matchedByRule.forEach { (ruleId, statuses) ->
            statuses.forEach { status ->
                val requiredLayers = status.declaration.layersFor(layers, ControlGoal.BLOCK)
                val alreadyBlocked = requiredLayers.all { layer ->
                    status.declaration.meets(ControlGoal.BLOCK, layer, status.state)
                }
                if (!alreadyBlocked) {
                    toBlockByComponent.getOrPut(status.declaration) { linkedSetOf() } += ruleId
                }
            }
        }
        if (toBlockByComponent.isEmpty()) {
            return ComponentBlockResult(succeeded = true, completedRuleIds = matchedByRule.keys)
        }

        val syncFilter = excludeSyncAdapters(toBlockByComponent.keys.toList())
        val failedRuleIds = linkedSetOf<String>()
        if (syncFilter.lookupFailed) {
            toBlockByComponent.forEach { (decl, rules) ->
                if (decl.type == ComponentType.SERVICE) {
                    failedRuleIds += rules
                }
            }
        }
        val safeDeclarations = syncFilter.declarations
        if (safeDeclarations.isEmpty()) {
            return ComponentBlockResult(
                succeeded = failedRuleIds.isEmpty(),
                completedRuleIds = matchedByRule.keys - failedRuleIds,
            )
        }

        val safeRequest = ControlRequest(
            user = app.key.userId,
            components = safeDeclarations,
            goal = ControlGoal.BLOCK,
            layers = layers,
        )
        var blockedCount = 0
        val changedRuleIds = linkedSetOf<String>()
        val reportedIds = hashSetOf<com.merxury.blocker.core.model.component.ComponentId>()
        var operationId: Long? = null

        operationRecorder.withOperation(OperationSource.AUTO_RULE, app.key.packageName) { scope ->
            componentStatuses.control(safeRequest, scope).collect { event ->
                if (event is ControlEvent.PackageDone) {
                    event.outcomes.forEach { outcome ->
                        reportedIds += outcome.key.id
                        val owningRules = toBlockByComponent.entries
                            .firstOrNull { it.key.id == outcome.key.id }
                            ?.value
                            .orEmpty()
                        when (outcome.result) {
                            ControlResult.ACHIEVED -> {
                                blockedCount++
                                changedRuleIds += owningRules
                            }

                            ControlResult.PARTIAL -> {
                                blockedCount++
                                changedRuleIds += owningRules
                                failedRuleIds += owningRules
                            }

                            ControlResult.FAILED -> {
                                failedRuleIds += owningRules
                            }

                            ControlResult.SKIPPED -> Unit
                        }
                    }
                }
            }
            operationId = scope.recordedOperationId
        }

        // Any requested declaration that never produced an outcome is treated as failed.
        safeDeclarations.forEach { decl ->
            if (decl.id !in reportedIds) {
                failedRuleIds += toBlockByComponent[decl].orEmpty()
            }
        }

        val completedRuleIds = matchedByRule.keys - failedRuleIds
        return ComponentBlockResult(
            succeeded = failedRuleIds.isEmpty(),
            blockedCount = blockedCount,
            operationId = operationId,
            changedRuleIds = changedRuleIds,
            completedRuleIds = completedRuleIds,
        )
    }

    /**
     * Excludes SyncAdapter services across every controller mode (PM, Shizuku, IFW, and combined).
     * Fails closed by excluding all services when the system sync-adapter list cannot be read,
     * while flagging [SyncAdapterFilterResult.lookupFailed] so affected rules can retry later.
     */
    private suspend fun excludeSyncAdapters(declarations: List<ComponentDeclaration>): SyncAdapterFilterResult {
        if (declarations.none { it.type == ComponentType.SERVICE }) {
            return SyncAdapterFilterResult(declarations = declarations, lookupFailed = false)
        }
        val adapters = syncAdapters.syncAdapters()
        val filtered = declarations.filterNot { decl ->
            decl.type == ComponentType.SERVICE && (adapters == null || decl.id in adapters)
        }
        return SyncAdapterFilterResult(declarations = filtered, lookupFailed = adapters == null)
    }

    private suspend fun applyInitRules(
        app: InstalledApp,
        isNewApk: Boolean,
        alreadyAppliedInit: Set<String>,
        context: ExecutionContext,
    ): InitBlockResult {
        if (app.key.userId != selectedUsers.ownUser) return InitBlockResult()
        val desiredInitRuleIds = context.rulesById.values
            .asSequence()
            .filter { it.blockInit }
            .map { normalizeGeneralRuleId(it.ruleId) }
            .filterNot { it in alreadyAppliedInit }
            .toSet()
        val existingStoredInit = sdkHooks.getBlockedSdkIds(app.key)
        val needsHookReconcile = existingStoredInit.isNotEmpty() && isNewApk
        if (desiredInitRuleIds.isEmpty() && !needsHookReconcile) return InitBlockResult()
        if (!context.isExtensionActive()) {
            return InitBlockResult(hasPendingWork = true)
        }

        val scan = try {
            sdkCode.scan(app, includeStartup = true) as? SdkCodeResult.Scanned
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Cannot run SDK startup scan for %s", app.key)
            null
        } ?: return InitBlockResult(hadTransientFailure = true, hasPendingWork = true)

        // Reconcile stored intent against the live installation so updates refresh the APK
        // identity and reinstalls clear stale intent before we check what is already blocked.
        if (needsHookReconcile) {
            val status = sdkHooks.refreshAndReconcile(app, scan)
            if (status == SdkHookExtensionStatus.StorageFailed) {
                return InitBlockResult(hadTransientFailure = true, hasPendingWork = true)
            }
        }
        if (desiredInitRuleIds.isEmpty()) return InitBlockResult()

        val blockedSdkIds = linkedSetOf<String>()
        val outOfScopeSdkIds = linkedSetOf<String>()
        val appliedRuleIds = linkedSetOf<String>()
        var hadTransientFailure = false
        val alreadyBlockedNow = sdkHooks.getBlockedSdkIds(app.key).mapTo(hashSetOf(), ::normalizeGeneralRuleId)

        scan.matches.forEach { match ->
            val id = normalizeGeneralRuleId(match.sdkId)
            if (id !in desiredInitRuleIds) return@forEach
            if (id in alreadyBlockedNow) {
                appliedRuleIds += id
                return@forEach
            }
            when (evaluateSdkHookEligibility(match)) {
                is SdkHookEligibility.Supported -> {
                    when (val result = sdkHooks.setSdkBlocked(app, scan, match, blocked = true)) {
                        SdkHookToggleResult.Applied,
                        SdkHookToggleResult.AppliedToStoppedApp,
                        -> {
                            blockedSdkIds += id
                            appliedRuleIds += id
                        }

                        is SdkHookToggleResult.BlockedByStatus -> {
                            if (result.status == SdkHookExtensionStatus.OutOfScope) {
                                outOfScopeSdkIds += id
                            } else if (result.status == SdkHookExtensionStatus.StorageFailed) {
                                hadTransientFailure = true
                            }
                        }

                        SdkHookToggleResult.StaleScan,
                        SdkHookToggleResult.Failed,
                        -> hadTransientFailure = true

                        SdkHookToggleResult.UnsupportedSdk -> Unit
                    }
                }

                SdkHookEligibility.MetadataIncomplete -> hadTransientFailure = true

                SdkHookEligibility.Unsupported -> Unit
            }
        }
        return InitBlockResult(
            blockedSdkIds = blockedSdkIds,
            outOfScopeSdkIds = outOfScopeSdkIds,
            appliedRuleIds = appliedRuleIds,
            hadTransientFailure = hadTransientFailure,
            hasPendingWork = hadTransientFailure || outOfScopeSdkIds.isNotEmpty(),
        )
    }

    private suspend fun activeRules(): List<AutoBlockRule> = autoRules.getRules().filter { it.isActive }

    /** The capabilities of this rule that [previous] did not have. */
    private fun AutoBlockRule.addedTo(previous: AutoBlockRule?) = copy(
        blockComponents = blockComponents && previous?.blockComponents != true,
        blockInit = blockInit && previous?.blockInit != true,
    )

    private data class ExecutionContext(
        val user: UserId,
        val rulesById: Map<String, AutoBlockRule>,
        val catalogRules: Map<String, GeneralRule>,
        val componentCatalogRules: Map<String, GeneralRule>,
        val manifestCatalog: SdkManifestCatalog,
        /** Null when components cannot be blocked now. */
        val layers: Set<ControlLayer>?,
        val isExtensionActive: suspend () -> Boolean,
    )

    private data class SyncAdapterFilterResult(
        val declarations: List<ComponentDeclaration>,
        val lookupFailed: Boolean,
    )

    private data class ComponentBlockResult(
        val succeeded: Boolean,
        val blockedCount: Int = 0,
        val operationId: Long? = null,
        val changedRuleIds: Set<String> = emptySet(),
        val completedRuleIds: Set<String> = emptySet(),
    )

    private data class InitBlockResult(
        val blockedSdkIds: Set<String> = emptySet(),
        val outOfScopeSdkIds: Set<String> = emptySet(),
        val appliedRuleIds: Set<String> = emptySet(),
        val hadTransientFailure: Boolean = false,
        val hasPendingWork: Boolean = false,
    )

    private data class AppEvaluationOutcome(
        val succeeded: Boolean,
        val componentsBlocked: Int = 0,
        val initBlockedCount: Int = 0,
        val outOfScopeInitCount: Int = 0,
    )
}

/** Whether the Extension Pack is installed and active (even if a probe package is out of scope). */
fun SdkHookExtensionStatus.isExtensionActive(): Boolean = this == SdkHookExtensionStatus.Ready || this == SdkHookExtensionStatus.OutOfScope
