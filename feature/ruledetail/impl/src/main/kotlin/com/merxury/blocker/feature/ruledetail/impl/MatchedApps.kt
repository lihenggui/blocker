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

package com.merxury.blocker.feature.ruledetail.impl

import com.merxury.blocker.core.domain.rule.RuleAppMatch
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.data.ComponentDetail
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.ui.coil.ApkIcon
import com.merxury.blocker.core.ui.component.toRow
import com.merxury.blocker.feature.ruledetail.RuleDetailSortType
import com.merxury.blocker.feature.ruledetail.RuleDetailSortType.MOST_BLOCKED
import com.merxury.blocker.feature.ruledetail.RuleDetailSortType.MOST_ENABLED
import com.merxury.blocker.feature.ruledetail.RuleDetailSortType.MOST_MATCHED
import com.merxury.blocker.feature.ruledetail.RuleDetailSortType.NAME
import com.merxury.blocker.feature.ruledetail.RuleDetailSortType.RECENTLY_INSTALLED

/**
 * The apps matched by a rule with any controllable components of each, in the order of their
 * package names; apps not among [apps] are left out. A row shows the catalog's notes from
 * [details], by class name.
 */
internal fun matchedApps(
    matched: List<RuleAppMatch>,
    apps: List<InstalledApp>,
    details: Map<String, ComponentDetail> = emptyMap(),
): List<MatchedApp> {
    val installed = apps.associateBy { it.key.packageName }
    return matched
        .sortedBy { it.app.packageName }
        .mapNotNull { match ->
            val app = installed[match.app.packageName] ?: return@mapNotNull null
            MatchedApp(
                app = app.key,
                label = app.label,
                icon = ApkIcon(app.key.packageName, app.apkPath, app.versionCode, app.uid),
                rows = match.components.map { it.toRow(details[it.declaration.id.className]) },
                firstInstallTime = app.firstInstallTime,
                declarations = match.components.map { it.declaration },
            )
        }
}

/**
 * The matched apps in the order of a sort, which stays while the sort and the apps stay the same:
 * a component that is blocked or enabled does not move its app under the user's finger.
 */
internal data class SortedApps(
    val sort: RuleDetailSortType,
    val order: List<AppKey>,
    val apps: List<MatchedApp>,
) {
    /** [apps] sorted by [sort], in the order of [this] when the sort and the apps are the same. */
    fun next(apps: List<MatchedApp>, sort: RuleDetailSortType): SortedApps {
        val keys = apps.map { it.app }
        val keep = sort == this.sort && keys.toSet() == order.toSet()
        val order = if (keep) order else apps.sortedFor(sort).map { it.app }
        val byKey = apps.associateBy { it.app }
        return SortedApps(sort, order, order.mapNotNull { byKey[it] })
    }

    companion object {
        val NONE = SortedApps(NAME, emptyList(), emptyList())
    }
}

private fun List<MatchedApp>.sortedFor(sort: RuleDetailSortType): List<MatchedApp> = when (sort) {
    NAME -> sortedBy { it.label.lowercase() }
    RECENTLY_INSTALLED -> sortedByDescending { it.firstInstallTime }
    MOST_MATCHED -> sortedByDescending { it.rows.size }
    MOST_BLOCKED -> sortedByDescending { app -> app.rows.count { !it.enabled } }
    MOST_ENABLED -> sortedByDescending { app -> app.rows.count { it.enabled } }
}
