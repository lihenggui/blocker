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
import com.merxury.blocker.core.data.repository.autorule.AutoRuleRepository
import com.merxury.blocker.core.data.repository.generalrule.GeneralRuleRepository
import com.merxury.blocker.core.data.sdkhook.SdkHookRepository
import com.merxury.blocker.core.model.autorule.AutoBlockPackageState
import com.merxury.blocker.core.model.autorule.AutoBlockRule
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentStatus
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.data.normalizeGeneralRuleId
import com.merxury.blocker.core.model.sdk.SdkDexCoverage
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.model.system.ReadResult
import kotlinx.coroutines.flow.first
import timber.log.Timber

/** Marks an installation that was evaluated but still has rules to apply. */
internal const val PENDING_VERSION_MARKER = -1L

/** Marks an installation whose existing SDKs were recorded before it was evaluated for the first time. */
internal const val UNEVALUATED_VERSION_MARKER = -2L

/**
 * Records which selected SDKs each installed app already contains, so that rules only affect newly
 * installed apps and SDKs added by a later update.
 *
 * Components are matched from the component cache. SDK initialization can only be recognized by
 * scanning the APK, so an app is assumed to contain every SDK selected for initialization blocking
 * until [findAbsentInitRules] shows that it does not. An app that updates before its scan therefore
 * stays unchanged.
 *
 * [AutoBlockEngine] holds its lock around every function that writes.
 */
internal class AutoBlockBaseline(
    private val autoRules: AutoRuleRepository,
    private val generalRules: GeneralRuleRepository,
    private val installedApps: InstalledAppRepository,
    private val componentStatuses: ComponentStatusRepository,
    private val sdkCode: SdkCodeRepository,
    private val sdkHooks: SdkHookRepository,
    private val ownUser: UserId,
    private val nowMillis: () -> Long,
) {
    /** The user apps of [user] that automatic rules may change. */
    suspend fun eligibleApps(user: UserId): List<InstalledApp> = installedApps.apps(user).first()
        .filter { !it.isSystem && !componentStatuses.isProtectedFromBlocking(it.key) }

    /**
     * Marks the current version of every installed app as evaluated for [rules]. Returns false when
     * the installed apps or the SDK catalog cannot be read.
     */
    suspend fun seed(user: UserId, rules: List<AutoBlockRule>): Boolean {
        val apps = refreshApps(user) ?: return false
        return update(user, rules, apps) { app, prior, existing ->
            val blockedInit = if (user == ownUser) blockedInitRules(app.key) else emptySet()
            AutoBlockPackageState(
                app = app.key,
                firstInstallTime = app.firstInstallTime.toEpochMilliseconds(),
                lastUpdateTime = app.lastUpdateTime.toEpochMilliseconds(),
                versionCode = app.versionCode,
                appliedRuleIds = prior?.appliedRuleIds.orEmpty() + existing.componentRuleIds,
                appliedInitRuleIds = prior?.appliedInitRuleIds.orEmpty() + existing.initRuleIds + blockedInit,
                evaluatedAt = prior?.evaluatedAt ?: 0L,
            )
        }
    }

    /**
     * Records the SDKs of newly selected [rules] in every installed app, without completing work
     * that is still pending for other rules. Returns false when the installed apps or the SDK
     * catalog cannot be read.
     */
    suspend fun recordSelectedRules(user: UserId, rules: List<AutoBlockRule>): Boolean {
        val apps = refreshApps(user) ?: return false
        return update(user, rules, apps) { app, prior, existing ->
            if (existing.isEmpty) {
                prior
            } else {
                val state = prior ?: AutoBlockPackageState(
                    app = app.key,
                    firstInstallTime = app.firstInstallTime.toEpochMilliseconds(),
                    lastUpdateTime = UNEVALUATED_VERSION_MARKER,
                    versionCode = UNEVALUATED_VERSION_MARKER,
                    appliedRuleIds = emptySet(),
                    evaluatedAt = 0L,
                )
                state + existing
            }
        }
    }

    /**
     * Records SDKs that a new catalog recognizes in app versions that were already evaluated, so
     * the next update does not mistake them for added SDKs. Returns false when the SDK catalog
     * cannot be read.
     */
    suspend fun recordRecognizedSdks(user: UserId, rules: List<AutoBlockRule>): Boolean {
        val states = autoRules.getPackageStates(user).associateBy { it.app }
        val evaluated = eligibleApps(user).filter { states[it.key]?.isEvaluated(it) == true }
        return update(user, rules, RefreshedApps(evaluated, changed = emptySet())) { _, prior, existing -> prior?.plus(existing) }
    }

    /** The [ruleIds] whose SDK a complete scan does not find in the installed version of [app]. */
    suspend fun findAbsentInitRules(app: InstalledApp, ruleIds: Set<String>): Set<String> {
        val candidates = ruleIds - blockedInitRules(app.key)
        if (candidates.isEmpty()) return emptySet()
        val scan = sdkCode.scan(app, includeStartup = false) as? SdkCodeResult.Scanned ?: return emptySet()
        if (scan.dexCoverage != SdkDexCoverage.COMPLETE || !scan.manifestDeclarationsReadable) return emptySet()
        return candidates - scan.matches.mapTo(hashSetOf()) { normalizeGeneralRuleId(it.sdkId) }
    }

    /**
     * Removes [absent] from the record of [scanned]'s app, unless the app was evaluated for another
     * version since the scan started or has the SDK blocked by now.
     */
    suspend fun clearAbsentInitRules(scanned: AutoBlockPackageState, absent: Set<String>) {
        val current = autoRules.getPackageState(scanned.app) ?: return
        val sameVersion = current.firstInstallTime == scanned.firstInstallTime &&
            current.lastUpdateTime == scanned.lastUpdateTime &&
            current.versionCode == scanned.versionCode
        if (!sameVersion) return
        val remaining = current.appliedInitRuleIds - (absent - blockedInitRules(scanned.app))
        autoRules.upsertPackageStates(listOf(current.copy(appliedInitRuleIds = remaining)))
    }

    /** Refreshes the installed apps and notes which versions the caches did not know yet, or returns null when they cannot be read. */
    private suspend fun refreshApps(user: UserId): RefreshedApps? {
        val before = installedApps.apps(user).first().associateBy { it.key }
        if (installedApps.refresh(user) is ReadResult.Failure) return null
        val apps = eligibleApps(user)
        val changed = apps.filterNot { it.isSameVersionAs(before[it.key]) }.mapTo(hashSetOf()) { it.key }
        return RefreshedApps(apps, changed)
    }

    /** Stores what [next] returns for each app when it differs from the app's current record. */
    private suspend fun update(
        user: UserId,
        rules: List<AutoBlockRule>,
        refreshed: RefreshedApps,
        next: suspend (InstalledApp, prior: AutoBlockPackageState?, ExistingSdks) -> AutoBlockPackageState?,
    ): Boolean {
        val componentRuleIds = matchComponentRules(user, refreshed, rules.filter { it.blockComponents }) ?: return false
        val initRuleIds = if (user == ownUser) rules.initRuleIds() else emptySet()
        val states = autoRules.getPackageStates(user).associateBy { it.app.packageName }
        val now = nowMillis()
        val changed = refreshed.apps.mapNotNull { app ->
            val prior = states[app.key.packageName]?.takeIf { it.isSameInstall(app) }
            val existing = ExistingSdks(componentRuleIds[app.key].orEmpty(), initRuleIds)
            next(app, prior, existing)?.takeIf { it != prior }?.copy(evaluatedAt = now)
        }
        if (changed.isNotEmpty()) autoRules.upsertPackageStates(changed)
        return true
    }

    /** The component rules that match each app, or null when the SDK catalog cannot be read. */
    private suspend fun matchComponentRules(
        user: UserId,
        refreshed: RefreshedApps,
        rules: List<AutoBlockRule>,
    ): Map<AppKey, Set<String>>? {
        if (rules.isEmpty()) return emptyMap()
        val catalog = generalRules.getGeneralRules().first()
        if (catalog.isEmpty()) return null
        val catalogRules = catalog.selectedBy(rules)
        if (catalogRules.isEmpty()) return emptyMap()
        val manifestCatalog = sdkCode.manifestCatalog()
        if (manifestCatalog.isUnavailable()) return null
        val cached = componentStatuses.allComponents(user).first().groupBy { it.declaration.id.packageName }
        return refreshed.apps.associate { app ->
            val components = cached[app.key.packageName]?.takeIf { app.key !in refreshed.changed } ?: readComponents(app.key)
            app.key to if (components == null) {
                catalogRules.keys
            } else {
                AutoBlockMatcher.matchPackageComponents(components, catalogRules, manifestCatalog).keys
            }
        }
    }

    /** Reads the components of the installed version of [app], or returns null when they cannot be read. */
    private suspend fun readComponents(app: AppKey): List<ComponentStatus>? {
        val read = componentStatuses.refreshIfReadable(app, FirewallRead.KEEP_CACHED)
        if (read is ReadResult.Failure) {
            Timber.w("Assuming %s contains every selected SDK because its components cannot be read: %s", app, read.reason)
            return null
        }
        return componentStatuses.components(app).first()
    }

    private suspend fun blockedInitRules(app: AppKey): Set<String> = sdkHooks.getBlockedSdkIds(app).mapTo(hashSetOf(), ::normalizeGeneralRuleId)

    /** The eligible [apps], and those among them whose installed version was [changed] since the caches were filled. */
    private class RefreshedApps(val apps: List<InstalledApp>, val changed: Set<AppKey>)

    private class ExistingSdks(val componentRuleIds: Set<String>, val initRuleIds: Set<String>) {
        val isEmpty: Boolean get() = componentRuleIds.isEmpty() && initRuleIds.isEmpty()
    }

    private operator fun AutoBlockPackageState.plus(existing: ExistingSdks) = copy(
        appliedRuleIds = appliedRuleIds + existing.componentRuleIds,
        appliedInitRuleIds = appliedInitRuleIds + existing.initRuleIds,
    )
}

private fun InstalledApp.isSameVersionAs(other: InstalledApp?): Boolean = other != null &&
    firstInstallTime == other.firstInstallTime &&
    lastUpdateTime == other.lastUpdateTime &&
    versionCode == other.versionCode

/** The canonical IDs of the rules that block SDK initialization. */
internal fun List<AutoBlockRule>.initRuleIds(): Set<String> = filter { it.blockInit }.mapTo(linkedSetOf()) { normalizeGeneralRuleId(it.ruleId) }

internal fun AutoBlockPackageState.isSameInstall(app: InstalledApp): Boolean = firstInstallTime == app.firstInstallTime.toEpochMilliseconds()

/** Whether every rule has been evaluated for the installed version of [app]. */
internal fun AutoBlockPackageState.isEvaluated(app: InstalledApp): Boolean = isSameInstall(app) &&
    versionCode == app.versionCode &&
    lastUpdateTime == app.lastUpdateTime.toEpochMilliseconds()
