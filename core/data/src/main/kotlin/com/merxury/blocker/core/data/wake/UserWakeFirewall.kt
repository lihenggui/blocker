// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.data.wake

import com.merxury.blocker.core.database.wake.WakeBlockDao
import com.merxury.blocker.core.database.wake.WakeBlockEntity
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.system.ReadResult
import com.merxury.blocker.core.model.wake.WakeBlockMethod
import com.merxury.blocker.core.system.SystemPackageReader
import com.merxury.blocker.core.wake.UserWakeRule
import com.merxury.blocker.core.wake.WakeRuleFileKind
import com.merxury.blocker.core.wake.WakeRuleWriter
import com.merxury.blocker.core.wake.renderUserWakeRules
import com.merxury.core.ifw.model.IfwComponentType
import timber.log.Timber
import javax.inject.Inject

/** Maintains the user firewall file under the caller's [WakeRuleLock]. */
class UserWakeFirewall @Inject constructor(
    private val dao: WakeBlockDao,
    private val writer: WakeRuleWriter,
    private val packages: SystemPackageReader,
) {
    internal suspend fun update(
        current: Collection<WakeBlockEntity>,
        added: List<WakeBlockEntity>,
        removed: List<String>,
    ) {
        val replaced = removed.toSet() + added.map { it.pathKey }
        val desired = current.filterNot { it.pathKey in replaced } + added
        val rules = mutableListOf<UserWakeRule>()
        val obsoleteKeys = mutableSetOf<String>()
        desired.filter { it.isFirewallBlock }.forEach { block ->
            val rule = block.toUserWakeRule()
            if (rule == null) obsoleteKeys += block.pathKey else rules += rule
        }
        writer.write(WakeRuleFileKind.USER, renderUserWakeRules(rules))
        dao.update(added.filterNot { it.pathKey in obsoleteKeys }, removed + obsoleteKeys)
    }

    internal suspend fun sync() {
        val current = dao.all()
        val absent = current.map { it.target }.distinct().filter { target ->
            when (val result = packages.isInstalled(AppKey(target, UserId.SYSTEM))) {
                is ReadResult.Success -> !result.value

                is ReadResult.Failure -> {
                    Timber.w("Cannot verify wake block target %s: %s", target, result.reason)
                    false
                }
            }
        }.toSet()
        val removed = current.filter { it.target in absent }
        update(current, added = emptyList(), removed = removed.map { it.pathKey })
    }

    internal suspend fun forgetFirewallBlocks(packageName: String?) = dao.deleteFirewall(packageName)
}

internal val WakeBlockEntity.isFirewallBlock: Boolean get() = method == WakeBlockMethod.FIREWALL_RULE.name

internal fun WakeBlockEntity.toUserWakeRule(): UserWakeRule? {
    val component = component ?: return null
    val sender = sender ?: return null
    val type = when (componentType) {
        ComponentType.SERVICE.name -> IfwComponentType.SERVICE
        ComponentType.ACTIVITY.name -> IfwComponentType.ACTIVITY
        else -> return null
    }
    if (type != IfwComponentType.SERVICE && sender == target) return null
    return try {
        UserWakeRule(sender, target, component, type)
    } catch (_: IllegalArgumentException) {
        null
    }
}
