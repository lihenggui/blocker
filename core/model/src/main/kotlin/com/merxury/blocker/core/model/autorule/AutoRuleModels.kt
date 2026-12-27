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

package com.merxury.blocker.core.model.autorule

import com.merxury.blocker.core.model.component.AppKey

/**
 * User-configured automatic blocking rule for one catalog SDK or legacy general rule.
 *
 * @property ruleId canonical general rule ID (via `normalizeGeneralRuleId`)
 * @property blockComponents whether matching manifest components should be blocked automatically
 * @property blockInit whether matching SDK initialization should be blocked via the Extension Pack
 * @property updatedAt last modified timestamp in epoch milliseconds
 */
data class AutoBlockRule(
    val ruleId: String,
    val blockComponents: Boolean,
    val blockInit: Boolean,
    val updatedAt: Long = 0L,
) {
    val isActive: Boolean
        get() = blockComponents || blockInit
}

/**
 * Per-installation evaluation baseline for one app, used to detect fresh installs, reinstalls,
 * and updates that introduce newly matched SDKs without re-blocking rules the user already reset.
 */
data class AutoBlockPackageState(
    val app: AppKey,
    val firstInstallTime: Long,
    val lastUpdateTime: Long,
    val versionCode: Long,
    val appliedRuleIds: Set<String>,
    val appliedInitRuleIds: Set<String> = emptySet(),
    val evaluatedAt: Long,
)

/** Live progress of an application-scoped manual Apply Now batch. */
data class AutoBlockApplyProgress(
    val done: Int,
    val total: Int,
)

/** Outcome of manually applying the current automatic rules to installed apps. */
data class AutoBlockApplySummary(
    val appsChanged: Int = 0,
    val componentsBlocked: Int = 0,
    val initBlocked: Int = 0,
    val outOfScopeInitApps: Int = 0,
    val failedApps: Int = 0,
)

/** Notification payload emitted after automatic blocking modifies one app. */
data class AutoBlockAppEvent(
    val app: AppKey,
    val appLabel: String,
    val operationId: Long?,
    val componentsBlocked: Int,
    val blockedInitSdkIds: Set<String>,
    val outOfScopeInitSdkIds: Set<String>,
    val matchedRuleNames: List<String>,
    val isAppUpdate: Boolean,
    val firstInstallTimeMs: Long = 0L,
)
