// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.domain.wake

import com.merxury.blocker.core.data.device.BackgroundUsageRepository
import com.merxury.blocker.core.data.device.ComponentStatusRepository
import com.merxury.blocker.core.data.wake.AutomaticWakeBlockRepository
import com.merxury.blocker.core.data.wake.WakeBlockRepository
import com.merxury.blocker.core.data.wake.WakeReceiverResolver
import com.merxury.blocker.core.data.wake.WakeRepository
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.Availability
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentStatus
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.component.availability
import com.merxury.blocker.core.model.system.BackgroundUsage
import com.merxury.blocker.core.model.wake.AppWakeActivity
import com.merxury.blocker.core.model.wake.AppWakeState
import com.merxury.blocker.core.model.wake.AutomaticWakeBlock
import com.merxury.blocker.core.model.wake.ReviveTrigger
import com.merxury.blocker.core.model.wake.WakeAppEnvironment
import com.merxury.blocker.core.model.wake.WakeBlock
import com.merxury.blocker.core.model.wake.WakeBlockMethod
import com.merxury.blocker.core.model.wake.WakeFindingDay
import com.merxury.blocker.core.model.wake.WakePath
import com.merxury.blocker.core.model.wake.WakePathBlock
import com.merxury.blocker.core.model.wake.WakePathState
import com.merxury.blocker.core.model.wake.WakeRecord
import com.merxury.blocker.core.model.wake.WakeSpecialAccess
import com.merxury.blocker.core.wake.AutomaticWakeBlockIndex
import com.merxury.blocker.core.wake.WAKE_DEVICE_ADMIN
import com.merxury.blocker.core.wake.buildAppWakeActivity
import com.merxury.blocker.core.wake.withSavedPaths
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject

private val WakeBlock.isDormant get() = pathKey.startsWith("STATIC|")

internal class WakeStateObserver @Inject constructor(
    private val user: WakeBlockRepository,
    private val automatic: AutomaticWakeBlockRepository,
    private val components: ComponentStatusRepository,
    private val backgroundUsage: BackgroundUsageRepository,
    private val receivers: WakeReceiverResolver,
    private val history: WakeRepository,
    @Dispatcher(IO) private val io: CoroutineDispatcher,
) {
    /** Keeps saved blocks on the app page after their findings leave the visible window. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeApp(activity: AppWakeActivity): Flow<AppWakeState> {
        val visibleKeys = activity.allPaths().mapTo(mutableSetOf(), WakePath::pathKey)
        val app = activity.packageName
        return user.blocks.map { blocks ->
            blocks.filter { !it.isDormant && (it.target == app || it.sender == app) && it.pathKey !in visibleKeys }
        }.distinctUntilChanged()
            .flatMapLatest { missing ->
                val withSavedPaths = if (missing.isEmpty()) {
                    flowOf(activity)
                } else {
                    val keys = missing.mapTo(mutableSetOf(), WakeBlock::pathKey)
                    history.findingsInvolving(app, Long.MIN_VALUE).map { findings ->
                        val latest = findings.filter { it.pathKey in keys }.groupBy { it.pathKey }
                            .mapValues { (_, rows) -> rows.maxBy(WakeFindingDay::lastSeenNanos) }
                        activity.withSavedPaths(missing, latest)
                    }.distinctUntilChanged()
                }
                withSavedPaths.flatMapLatest { display ->
                    observe(listOf(display)).map { it.single() }
                }
            }.flowOn(io)
    }

    /** Resolves component paths for the supplied activities, then observes all available path blocks. */
    suspend fun observe(activities: List<AppWakeActivity>): Flow<List<AppWakeState>> {
        if (activities.isEmpty()) return flowOf(emptyList())
        val paths = activities.map { activity -> activity.allPaths().filter { it.isBlockable || it.needsSelfComponentType }.distinctBy(WakePath::pathKey).toList() }
        val allPaths = paths.flatten()
        val componentIds = withContext(io) { resolveComponentIds(allPaths) }
        val backgroundTargets = allPaths.filter { it.blockMethod == WakeBlockMethod.BACKGROUND_RESTRICTION }.map { it.target }.distinct()
        return combine(
            user.blocks.map(::WakeBlockIndex),
            automatic.blocks,
            automatic.ownedComponents,
            observeComponents(componentIds.values),
            observeBackgroundUsage(backgroundTargets),
        ) { blocks, automaticBlocks, owned, components, backgroundStates ->
            val byApp = automaticBlocks.filter { it.active || it.allowed }.groupByApp()
            activities.zip(paths) { activity, blockable ->
                state(activity, blockable, blocks, byApp[activity.packageName].orEmpty(), backgroundStates, owned) { path ->
                    componentIds.getValue(path).map(components::get)
                }
            }
        }.distinctUntilChanged().flowOn(io)
    }

    fun observeEnvironment(packageName: String): Flow<WakeAppEnvironment> {
        val targets = listOf(packageName)
        return combine(history.observeExemptions(targets), history.observeSpecialBindings(targets)) { exemptions, bindings ->
            val exemption = exemptions.singleOrNull()
            val types = exemption?.idleWhitelist?.split(',').orEmpty()
            WakeAppEnvironment(
                userIdleAllowlisted = "user" in types,
                systemIdleAllowlisted = "system" in types || "system-excidle" in types,
                standbyBucket = exemption?.standbyBucket,
                specialAccess = bindings.mapNotNullTo(mutableSetOf()) { it.specialAccess() },
            )
        }.distinctUntilChanged().flowOn(io)
    }

    private fun WakeRecord.specialAccess(): WakeSpecialAccess? = when (kind) {
        "SystemBinding" -> when (action) {
            "ACCESSIBILITY" -> WakeSpecialAccess.ACCESSIBILITY
            "LISTENERS" -> WakeSpecialAccess.NOTIFICATION_LISTENER
            "VPN" -> WakeSpecialAccess.ALWAYS_ON_VPN
            "INPUT" -> WakeSpecialAccess.INPUT_METHOD
            else -> null
        }

        "WallpaperBinding" -> WakeSpecialAccess.LIVE_WALLPAPER

        "CompanionAssociation" -> WakeSpecialAccess.COMPANION_DEVICE

        WAKE_DEVICE_ADMIN -> WakeSpecialAccess.DEVICE_ADMIN

        "WidgetProvider" -> WakeSpecialAccess.WIDGET

        "SyncAdapter" -> WakeSpecialAccess.SYNC_ADAPTER

        else -> null
    }

    private fun resolveComponentIds(paths: List<WakePath>): Map<WakePath, List<ComponentId>> {
        val byAction = mutableMapOf<Pair<String, String>, List<ComponentId>>()
        return paths.asSequence().filter { it.blockMethod == WakeBlockMethod.COMPONENT || it.supportsLegacyComponentBlock || it.needsSelfComponentType }.distinct().associateWith { path ->
            val component = path.component
            val action = path.action
            when {
                component != null -> listOf(ComponentId(path.target, component))

                !action.isNullOrBlank() -> byAction.getOrPut(path.target to action) {
                    receivers.resolve(path.target, action).map { it.id }
                }

                else -> emptyList()
            }
        }
    }

    private fun observeComponents(ids: Collection<List<ComponentId>>): Flow<Map<ComponentId, ComponentStatus>> {
        val statuses = ids.flatten().groupBy { it.packageName }.map { (target, targetIds) ->
            val needed = targetIds.toSet()
            components.components(AppKey(target, UserId.SYSTEM)).map { components ->
                components.filter { it.declaration.id in needed }.associateBy { it.declaration.id }
            }.distinctUntilChanged()
        }
        if (statuses.isEmpty()) return flowOf(emptyMap())
        return combine(statuses) { byTarget -> buildMap { byTarget.forEach { putAll(it) } } }
    }

    private fun observeBackgroundUsage(targets: List<String>): Flow<Map<String, BackgroundUsage?>> {
        if (targets.isEmpty()) return flowOf(emptyMap())
        return combine(targets.map { backgroundUsage.observe(AppKey(it, UserId.SYSTEM)) }) { targets.zip(it.asList()).toMap() }
    }

    private fun state(
        activity: AppWakeActivity,
        blockable: List<WakePath>,
        blocks: WakeBlockIndex,
        automatic: List<AutomaticWakeBlock>,
        backgroundStates: Map<String, BackgroundUsage?>,
        owned: Set<ComponentId>,
        componentStatuses: (WakePath) -> List<ComponentStatus?>,
    ): AppWakeState {
        val protections = AutomaticWakeBlockIndex(automatic)
        val matches = activity.allPaths().filter { it.blockMethod != WakeBlockMethod.BACKGROUND_RESTRICTION }.associateWith(protections::matching)
        val paths = blockable.mapNotNull { original ->
            val path = if (original.needsSelfComponentType) {
                original.resolveSelfComponent(componentStatuses(original).singleOrNull()?.declaration?.type, blocks)
            } else {
                original
            }
            if (!path.isBlockable) return@mapNotNull null
            if (path.blockMethod == WakeBlockMethod.BACKGROUND_RESTRICTION) {
                val block = if (backgroundStates[path.target]?.allowed == false) WakePathBlock.USER else WakePathBlock.NONE
                return@mapNotNull path.pathKey to WakePathState(path, block, blockedAtMillis = null, seenSinceBlock = false)
            }
            val saved = blocks.savedFor(path)
            val method = saved?.method ?: path.blockMethod
            val statuses = if (method == WakeBlockMethod.COMPONENT) componentStatuses(original) else emptyList()
            val userBlocked = when (method) {
                WakeBlockMethod.FIREWALL_RULE -> saved != null

                WakeBlockMethod.COMPONENT -> statuses.isNotEmpty() && statuses.all { status ->
                    status?.isUserWakeBlocked(status.declaration.id in owned) == true
                }

                else -> false
            }
            val block = when {
                userBlocked -> WakePathBlock.USER
                matches.getValue(original).any { it.active } -> WakePathBlock.AUTOMATIC
                else -> WakePathBlock.NONE
            }
            val blockedAt = saved?.blockedAtMillis?.takeIf { userBlocked }
            val reEnabled = saved != null && !userBlocked && statuses.any { it != null && it.state.pm != PmSetting.UNKNOWN && it.isWakeSwitchOn }
            path.pathKey to WakePathState(
                if (method == path.blockMethod) path else path.copy(blockMethod = method),
                block,
                blockedAt,
                blockedAt != null && path.lastSeenMillis > blockedAt,
                reEnabled,
            )
        }.toMap()
        val matchedIds = matches.values.asSequence().flatten().mapTo(mutableSetOf()) { it.pathId }
        val unmatched = automatic.filterNot { it.pathId in matchedIds }
        val hasUnblockable = activity.allPaths().any { it.pathKey !in paths }
        val allBlocked = !hasUnblockable && (paths.isNotEmpty() || unmatched.isNotEmpty()) &&
            paths.values.all { it.block != WakePathBlock.NONE } && unmatched.all { it.active }
        val own = activity.own.map { method ->
            method.copy(paths = method.paths.map { paths[it.pathKey]?.path ?: it })
        }
        return AppWakeState(activity.copy(own = own), paths, unmatched, allBlocked)
    }
}

private fun List<AutomaticWakeBlock>.groupByApp(): Map<String, List<AutomaticWakeBlock>> = buildMap<String, MutableList<AutomaticWakeBlock>> {
    for (block in this@groupByApp) {
        getOrPut(block.target, ::mutableListOf) += block
        if (block.caller != block.target) getOrPut(block.caller, ::mutableListOf) += block
    }
}

// Wake broadcasts can be implicit. For receivers, the firewall state tells nothing about delivery.
internal val ComponentStatus.wakeFirewallBlock: IfwBlock
    get() = if (declaration.type == ComponentType.RECEIVER) IfwBlock.NOT_BLOCKED else state.ifw

internal val ComponentStatus.isWakeSwitchOn: Boolean
    get() = if (declaration.type == ComponentType.RECEIVER) {
        declaration.availability(state.copy(ifw = IfwBlock.NOT_BLOCKED)) !is Availability.Blocked
    } else {
        isSwitchOn
    }

internal fun ComponentStatus.isUserWakeBlocked(owned: Boolean) = !isWakeSwitchOn && (!owned || wakeFirewallBlock == IfwBlock.BLOCKED)

internal fun AppWakeActivity.outboundPaths(): Sequence<WakePath> = peers.asSequence().flatMap { it.outbound }
private fun AppWakeActivity.allPaths(): Sequence<WakePath> = outboundPaths() + peers.asSequence().flatMap { it.inbound } + own.asSequence().flatMap { it.paths }

private val WakePath.isBlockable get() = blockMethod != WakeBlockMethod.NONE

private val WakePath.needsSelfComponentType get() = trigger == ReviveTrigger.SELF_PROCESS && component != null

private fun WakePath.resolveSelfComponent(type: ComponentType?, blocks: WakeBlockIndex): WakePath {
    val saved = blocks.exact(pathKey)
    val method = saved?.method ?: when (type) {
        ComponentType.SERVICE -> WakeBlockMethod.FIREWALL_RULE
        ComponentType.RECEIVER, ComponentType.PROVIDER -> WakeBlockMethod.COMPONENT
        else -> WakeBlockMethod.NONE
    }
    return copy(componentType = type ?: saved?.componentType ?: componentType, blockMethod = method)
}

// These paths used PackageManager before the user firewall file supported their component types.
private val WakePath.supportsLegacyComponentBlock get() = blockMethod == WakeBlockMethod.FIREWALL_RULE &&
    trigger == ReviveTrigger.PEER_ACTIVITY

private class WakeBlockIndex(blocks: List<WakeBlock>) {
    private val byPath = blocks.associateBy { it.pathKey }
    private val byComponent = blocks.asSequence()
        .filter { it.method == WakeBlockMethod.COMPONENT && it.component != null && it.isDormant }
        .sortedBy { it.blockedAtMillis }
        .associateBy { it.target to it.component }

    fun exact(pathKey: String): WakeBlock? = byPath[pathKey]

    fun savedFor(path: WakePath): WakeBlock? {
        val direct = exact(path.pathKey)
        if (direct?.method == path.blockMethod) return direct
        if (path.blockMethod != WakeBlockMethod.COMPONENT && !path.supportsLegacyComponentBlock) return null
        return direct?.takeIf { it.method == WakeBlockMethod.COMPONENT } ?: byComponent[path.target to path.component]
    }
}
