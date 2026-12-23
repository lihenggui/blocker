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

package com.merxury.blocker.core.domain.rule

import android.icu.lang.UCharacter
import com.merxury.blocker.core.data.device.ComponentStatusRepository
import com.merxury.blocker.core.data.device.InstalledAppRepository
import com.merxury.blocker.core.data.device.SdkCodeRepository
import com.merxury.blocker.core.data.device.SdkManifestCatalog
import com.merxury.blocker.core.data.device.SelectedUserRepository
import com.merxury.blocker.core.data.repository.generalrule.GeneralRuleRepository
import com.merxury.blocker.core.data.repository.userdata.UserDataRepository
import com.merxury.blocker.core.di.AppPackageName
import com.merxury.blocker.core.di.ApplicationScope
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.DEFAULT
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.domain.readAtMostEvery
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentStatus
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.normalizeGeneralRuleId
import com.merxury.blocker.core.model.system.InstalledApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.TimeSource

/**
 * Matches the unified catalog rules (SDK products and uncovered legacy rules) against one user's
 * installed apps, as the rule list, a rule's detail, and search show them.
 *
 * Matching combines two stages:
 * 1. Immediate component matching from cached declarations: SDK-exclusive manifest declarations
 *    map directly to their owning SDK ID, while unreserved components match legacy keywords
 *    literally (ignoring case) and supplement linked SDKs or uncovered legacy rules.
 * 2. Incremental DEX enrichment from [SdkIndex]: previously cached and newly scanned DEX matches
 *    add app-level SDK detections, including SDKs with zero declared manifest components.
 *
 * Apps that are not cached as installed for the user are left out, as are system apps while the
 * user hides them. Blocker is excluded in the user it runs in to prevent rules from breaking the
 * app in use.
 */
@Singleton
class GeneralRuleMatcher @Inject constructor(
    private val componentStatuses: ComponentStatusRepository,
    private val installedApps: InstalledAppRepository,
    private val generalRules: GeneralRuleRepository,
    private val sdkCode: SdkCodeRepository,
    private val sdkIndex: SdkIndex,
    private val userData: UserDataRepository,
    selectedUsers: SelectedUserRepository,
    @AppPackageName appPackageName: String,
    @Dispatcher(DEFAULT) private val cpuDispatcher: CoroutineDispatcher,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private val self = AppKey(appPackageName, selectedUsers.ownUser)
    private val shared = ConcurrentHashMap<UserId, Flow<Result<GeneralRuleMatches>>>()

    /**
     * What every rule matches among the cached apps of [user]. The first value comes once the
     * cache has been matched, then a new one after each change. Collectors of the same user share
     * one matching. Throws what kept the rules or the cache from being read; collecting again
     * later gets the matching that started over.
     */
    fun matches(user: UserId): Flow<GeneralRuleMatches> = shared.computeIfAbsent(user) {
        val memo = MatchMemo()
        matching(it, generalRules.getGeneralRules()) { memo }.shareIn(
            scope,
            SharingStarted.WhileSubscribed(KEEP_MATCHING_MILLIS, replayExpirationMillis = 0),
            replay = 1,
        )
    }.map { it.getOrThrow() }

    /**
     * The apps and controllable components that [ruleId] matches among the cached apps of [user],
     * including DEX-detected apps with zero controllable components. Only that rule is matched,
     * so it comes quicker than [matches] the first time. Throws as [matches] does.
     */
    fun matchedApps(user: UserId, ruleId: String): Flow<List<RuleAppMatch>> {
        val canonicalId = normalizeGeneralRuleId(ruleId)
        return matching(user, generalRules.getGeneralRule(canonicalId).map(::listOf), ::MatchMemo)
            .map { it.getOrThrow().appsOf(canonicalId) }
            .distinctUntilChanged()
    }

    /**
     * The controllable components [ruleId] matches among the cached apps of [user], in the order
     * of [GeneralRuleMatches.componentsOf]. Throws as [matches] does.
     */
    fun matches(user: UserId, ruleId: String): Flow<List<ComponentStatus>> = matchedApps(user, ruleId)
        .map { apps -> apps.flatMap { it.components } }
        .distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun matching(user: UserId, rules: Flow<List<GeneralRule>>, memoFor: () -> MatchMemo): Flow<Result<GeneralRuleMatches>> = flow {
        val memo = memoFor()
        val manifestCatalogFlow = combine(
            rules,
            sdkCode.catalogVersion.map { it?.revision }.distinctUntilChanged(),
        ) { currentRules, _ ->
            currentRules to sdkCode.manifestCatalog()
        }
        val stageAInput = combine(
            manifestCatalogFlow,
            componentStatuses.allComponents(user).readAtMostEvery(CACHE_READ_PERIOD_MILLIS),
            installedApps.apps(user),
            userData.userData.map { it.showSystemApps }.distinctUntilChanged(),
        ) { (currentRules, manifestCatalog), components, apps, showSystemApps ->
            StageAInput(
                user = user,
                rules = currentRules,
                manifestCatalog = manifestCatalog,
                components = components,
                shownApps = apps.filter { it.isShown(showSystemApps) },
            )
        }
        // Stage A runs only when rules, manifest ownership, components, or shown apps change;
        // Stage B DEX updates merge into the Stage A result without re-running component matching.
        val stageA = stageAInput.mapLatest { memo.matchStageA(it) }
        emitAll(
            combine(stageA, sdkIndex.snapshot(user)) { componentMatches, dexSnapshot ->
                Result.success(mergeDexMatches(componentMatches, dexSnapshot))
            },
        )
    }
        .retryWhen { cause, _ ->
            if (cause is CancellationException) return@retryWhen false
            Timber.e(cause, "Cannot match the general rules for user ${user.value}")
            emit(Result.failure(cause))
            delay(RETRY_MILLIS)
            true
        }
        .distinctUntilChanged()
        .flowOn(cpuDispatcher)

    private fun mergeDexMatches(stageA: StageAResult, dexSnapshot: SdkDexSnapshot): GeneralRuleMatches {
        val dexMatches = if (stageA.catalogRevision != null && dexSnapshot.catalogRevision == stageA.catalogRevision) {
            dexSnapshot.matchesByPackage
        } else {
            emptyMap()
        }
        if (dexMatches.isEmpty()) return stageA.matches
        val merged = HashMap<String, MutableMap<String, List<ComponentStatus>>>(stageA.byRule.size)
        stageA.byRule.forEach { (ruleId, apps) ->
            merged[ruleId] = LinkedHashMap(apps)
        }
        var addedAny = false
        dexMatches.forEach { (packageName, sdkIds) ->
            if (packageName !in stageA.shownPackages) return@forEach
            sdkIds.forEach { sdkId ->
                if (sdkId in stageA.ruleIds) {
                    val appMap = merged.getOrPut(sdkId) { LinkedHashMap() }
                    if (packageName !in appMap) {
                        appMap[packageName] = emptyList()
                        addedAny = true
                    }
                }
            }
        }
        if (!addedAny) return stageA.matches
        return GeneralRuleMatches(
            merged.mapValues { (_, appMap) ->
                appMap.entries
                    .sortedBy { it.key }
                    .map { (packageName, components) -> RuleAppMatch(AppKey(packageName, stageA.user), components) }
            },
        )
    }

    private fun InstalledApp.isShown(showSystemApps: Boolean): Boolean = key != self && (showSystemApps || !isSystem)

    private class StageAInput(
        val user: UserId,
        val rules: List<GeneralRule>,
        val manifestCatalog: SdkManifestCatalog,
        val components: List<ComponentStatus>,
        val shownApps: List<InstalledApp>,
    )

    private class StageAResult(
        val user: UserId,
        val catalogRevision: String?,
        val ruleIds: Set<String>,
        val shownPackages: Set<String>,
        val byRule: Map<String, Map<String, List<ComponentStatus>>>,
        val matches: GeneralRuleMatches,
    )

    /** The matches of each package by its component declarations, valid while rules and manifest catalog stay the same. */
    private class MatchMemo {
        private var keywords: List<Pair<String, List<String>>>? = null
        private var manifestCatalog: SdkManifestCatalog? = null
        private var ruleIds: Set<String> = emptySet()

        private var keywordTree = KeywordNode()
        private val packages = HashMap<String, PackageMatch>()

        suspend fun matchStageA(input: StageAInput): StageAResult {
            val started = TimeSource.Monotonic.markNow()
            val ruleKeywords = input.rules.map { normalizeGeneralRuleId(it.id) to it.searchKeyword }
            if (ruleKeywords != keywords || input.manifestCatalog != manifestCatalog) {
                ruleIds = input.rules.mapTo(HashSet(input.rules.size)) { normalizeGeneralRuleId(it.id) }
                keywordTree = keywordTreeOf(input.rules)
                packages.clear()
                keywords = ruleKeywords
                manifestCatalog = input.manifestCatalog
            }
            val shown = input.shownApps.mapTo(HashSet(input.shownApps.size)) { it.key.packageName }
            // ruleId -> (packageName -> matched (ComponentStatus, priority))
            val byRule = HashMap<String, MutableMap<String, MutableList<Pair<ComponentStatus, Int>>>>()
            var reused = 0
            val byPackage = input.components.groupBy { it.declaration.id.packageName }
            byPackage.forEach { (packageName, statuses) ->
                if (packageName !in shown) return@forEach
                currentCoroutineContext().ensureActive()
                val keys = statuses.map { it.declaration.manifestFact() }
                val known = packages[packageName]?.takeIf { it.facts == keys }
                val match = known ?: PackageMatch(
                    facts = keys,
                    rules = statuses.map { rulesOf(it.declaration, input.manifestCatalog) },
                ).also { packages[packageName] = it }
                if (known != null) reused++
                statuses.forEachIndexed { index, status ->
                    match.rules[index].forEach { (ruleId, priority) ->
                        val appMap = byRule.getOrPut(ruleId) { HashMap() }
                        appMap.getOrPut(packageName) { mutableListOf() } += status to priority
                    }
                }
            }
            packages.keys.retainAll(byPackage.keys)
            Timber.v("Matched ${input.rules.size} rules against ${input.components.size} components in ${started.elapsedNow()}, ${byPackage.size} packages, $reused unchanged")
            val sortedByRule = byRule.mapValues { (_, appMap) ->
                val ordered = LinkedHashMap<String, List<ComponentStatus>>(appMap.size)
                appMap.entries.sortedBy { it.key }.forEach { (packageName, matched) ->
                    ordered[packageName] = matched
                        .sortedWith(OLD_SCREEN_ORDER)
                        .map { it.first }
                        .distinctBy { it.declaration.id }
                }
                ordered
            }
            val matches = GeneralRuleMatches(
                sortedByRule.mapValues { (_, appMap) ->
                    appMap.map { (packageName, components) -> RuleAppMatch(AppKey(packageName, input.user), components) }
                },
            )
            return StageAResult(
                user = input.user,
                catalogRevision = input.manifestCatalog.catalogRevision,
                ruleIds = ruleIds,
                shownPackages = shown,
                byRule = sortedByRule,
                matches = matches,
            )
        }

        /**
         * The rules that match [declaration], each with its ordering priority:
         * `-1` for an exclusive SDK manifest declaration, or the position of the first matching
         * legacy keyword for unreserved components.
         */
        private fun rulesOf(declaration: ComponentDeclaration, catalog: SdkManifestCatalog): Map<String, Int> {
            val matched = LinkedHashMap<String, Int>()
            val exclusiveOwner = catalog.exclusiveComponentOwners[declaration.manifestFact()]
            if (exclusiveOwner != null && exclusiveOwner in ruleIds) {
                matched[exclusiveOwner] = EXCLUSIVE_PRIORITY
            }
            if (declaration.id.className !in catalog.reservedComponentClasses) {
                keywordTree.forEachIn(declaration.id.className.foldKeywordCase()) {
                    matched.merge(it.ruleId, it.position, ::minOf)
                }
            }
            return matched
        }

        private fun keywordTreeOf(rules: List<GeneralRule>): KeywordNode {
            val root = KeywordNode()
            rules.forEach { rule ->
                val canonicalId = normalizeGeneralRuleId(rule.id)
                rule.searchKeyword.forEachIndexed { position, keyword ->
                    root.add(keyword.foldKeywordCase(), KeywordOf(canonicalId, position))
                }
            }
            return root
        }
    }

    /** The rules that match each of [facts], in the same order, see [MatchMemo.rulesOf]. */
    private class PackageMatch(val facts: List<String>, val rules: List<Map<String, Int>>)

    private class KeywordNode {
        private val next = HashMap<Char, KeywordNode>()
        private val rules = mutableListOf<KeywordOf>()

        fun add(keyword: String, rule: KeywordOf) {
            keyword.fold(this) { node, char -> node.next.getOrPut(char, ::KeywordNode) }.rules += rule
        }

        inline fun forEachIn(text: String, action: (KeywordOf) -> Unit) {
            rules.forEach(action)
            for (start in text.indices) {
                var node = this
                for (index in start until text.length) {
                    node = node.next[text[index]] ?: break
                    node.rules.forEach(action)
                }
            }
        }
    }

    /** A rule that lists a keyword, at [position] among its keywords. */
    private data class KeywordOf(val ruleId: String, val position: Int)

    internal companion object {
        /** Priority assigned to SDK-exclusive manifest declarations so they precede keyword matches. */
        private const val EXCLUSIVE_PRIORITY = -1

        /** How long a matching keeps running without collectors, as while a screen is recreated. */
        const val KEEP_MATCHING_MILLIS = 5_000L

        /** The shortest time between two reads of the cache, which an indexing writes to many times a second. */
        const val CACHE_READ_PERIOD_MILLIS = 300L

        /** How long a matching that failed waits before it starts over. */
        const val RETRY_MILLIS = 5_000L

        /** The order the old component table filled its rows in: one app's activities, services, receivers, then providers. */
        private val TYPE_ORDER = listOf(ComponentType.ACTIVITY, ComponentType.SERVICE, ComponentType.RECEIVER, ComponentType.PROVIDER)

        /**
         * The order the rule detail listed an app's matched components in before it read the cache:
         * exclusive SDK components first, then the components of the rule's first keyword, each in
         * type order and then by class name.
         */
        private val OLD_SCREEN_ORDER: Comparator<Pair<ComponentStatus, Int>> = compareBy<Pair<ComponentStatus, Int>>(
            { it.first.declaration.id.packageName },
            { it.second },
            { TYPE_ORDER.indexOf(it.first.declaration.type) },
            { it.first.declaration.id.className },
        )
    }
}

/** One app matched by a rule, with any controllable components of that rule declared in the app. */
data class RuleAppMatch(
    val app: AppKey,
    val components: List<ComponentStatus>,
)

/**
 * What the general rules match among one user's apps.
 *
 * @property byRule matched apps of each rule that matches any, by canonical rule id, sorted by
 * package name; each app's components follow screen order and may be empty when detected via DEX
 */
data class GeneralRuleMatches(private val byRule: Map<String, List<RuleAppMatch>>) {
    /** Apps matched by [ruleId], sorted by package name, including DEX-only apps with zero components. */
    fun appsOf(ruleId: String): List<RuleAppMatch> = byRule[normalizeGeneralRuleId(ruleId)].orEmpty()

    /** The controllable components the rule with [ruleId] matches, by package, in screen order. */
    fun componentsOf(ruleId: String): List<ComponentStatus> = appsOf(ruleId).flatMap { it.components }

    /** How many distinct apps match [ruleId], including DEX-only apps with zero components. */
    fun appCountOf(ruleId: String): Int = appsOf(ruleId).size

    /** Every controllable component any rule matches, each once. */
    val allComponents: List<ComponentStatus>
        get() = byRule.values.asSequence()
            .flatMap { it.asSequence() }
            .flatMap { it.components.asSequence() }
            .distinctBy { it.declaration.id }
            .toList()
}

private fun ComponentDeclaration.manifestFact(): String = "component:${type.name.lowercase()}:${id.className}"

private fun String.foldKeywordCase(): String {
    if (all { it.code < 128 }) {
        if (none { it in 'A'..'Z' }) return this
        return buildString(length) {
            for (char in this@foldKeywordCase) append(if (char in 'A'..'Z') char + ('a' - 'A') else char)
        }
    }
    // Preserve the simple Unicode case folding used for literal keywords.
    return buildString(length) {
        var index = 0
        while (index < this@foldKeywordCase.length) {
            val codePoint = this@foldKeywordCase.codePointAt(index)
            appendCodePoint(UCharacter.foldCase(codePoint, true))
            index += Character.charCount(codePoint)
        }
    }
}
