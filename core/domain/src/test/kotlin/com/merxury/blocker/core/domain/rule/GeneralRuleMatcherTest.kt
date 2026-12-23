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

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.data.device.SdkManifestCatalog
import com.merxury.blocker.core.data.repository.catalog.SdkCatalogVersion
import com.merxury.blocker.core.data.repository.generalrule.GeneralRuleRepository
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.data.GeneralRule
import com.merxury.blocker.core.model.data.legacyGeneralRuleId
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.testing.controller.FakePrivilegedChannel
import com.merxury.blocker.core.testing.repository.TestGeneralRuleRepository
import com.merxury.blocker.core.testing.repository.TestUserDataRepository
import com.merxury.blocker.core.testing.repository.defaultUserData
import com.merxury.blocker.core.testing.repository.device.FakeComponentStatusRepository
import com.merxury.blocker.core.testing.repository.device.FakeInstalledAppRepository
import com.merxury.blocker.core.testing.repository.device.FakeSdkCodeRepository
import com.merxury.blocker.core.testing.repository.device.FakeSelectedUserRepository
import com.merxury.blocker.core.testing.util.MainDispatcherRule
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import timber.log.Timber

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class GeneralRuleMatcherTest {
    @get:Rule
    val dispatcherRule = MainDispatcherRule()

    private val components = FakeComponentStatusRepository()
    private val apps = FakeInstalledAppRepository()
    private val rules = TestGeneralRuleRepository().apply { sendRuleList(listOf(TRACKER)) }
    private val sdkCode = FakeSdkCodeRepository()
    private val userData = TestUserDataRepository().apply { sendUserData(defaultUserData) }

    private fun TestScope.sdkIndex() = SdkIndex(
        installedApps = apps,
        sdkCode = sdkCode,
        userData = userData,
        channel = FakePrivilegedChannel(ChannelState.Ready(PrivilegedIdentity.ROOT)),
        selectedUsers = FakeSelectedUserRepository(OWNER),
        appPackageName = SELF_PACKAGE,
        ioDispatcher = dispatcherRule.testDispatcher,
        scope = backgroundScope,
    )

    private fun TestScope.matcher(
        generalRules: GeneralRuleRepository = rules,
        index: SdkIndex = sdkIndex(),
    ) = GeneralRuleMatcher(
        componentStatuses = components,
        installedApps = apps,
        generalRules = generalRules,
        sdkCode = sdkCode,
        sdkIndex = index,
        userData = userData,
        selectedUsers = FakeSelectedUserRepository(OWNER),
        appPackageName = SELF_PACKAGE,
        cpuDispatcher = dispatcherRule.testDispatcher,
        scope = backgroundScope,
    )

    @Test
    fun givenBlockerInItsOwnUser_whenMatching_thenLeavesItOut() = runTest {
        apps.sendApps(listOf(installedApp(SELF_PACKAGE), installedApp("com.alpha")))
        components.sendComponents(OWNER, listOf(status(SELF_PACKAGE, "com.tracker.Self"), status("com.alpha", "com.tracker.Alpha")))

        val matches = matcher().matches(OWNER).first()

        assertThat(matches.appCountOf(TRACKER.id)).isEqualTo(1)
        assertThat(matches.componentsOf(TRACKER.id).map { it.declaration.id.packageName }).containsExactly("com.alpha")
    }

    @Test
    fun givenBlockerInAnotherUser_whenMatching_thenMatchesIt() = runTest {
        apps.sendApps(listOf(installedApp(SELF_PACKAGE, WORK)))
        components.sendComponents(WORK, listOf(status(SELF_PACKAGE, "com.tracker.Self")))

        assertThat(matcher().matches(WORK).first().appCountOf(TRACKER.id)).isEqualTo(1)
    }

    @Test
    fun givenTwoUsers_whenMatchingOne_thenOnlyItsAppsCount() = runTest {
        apps.sendApps(listOf(installedApp("com.alpha"), installedApp("com.alpha", WORK), installedApp("com.beta", WORK)))
        components.sendComponents(OWNER, listOf(status("com.alpha", "com.tracker.A")))
        components.sendComponents(WORK, listOf(status("com.alpha", "com.tracker.A"), status("com.beta", "com.tracker.B")))
        val matcher = matcher()

        assertThat(matcher.matches(OWNER).first().appCountOf(TRACKER.id)).isEqualTo(1)
        assertThat(matcher.matches(WORK).first().appCountOf(TRACKER.id)).isEqualTo(2)
    }

    @Test
    fun givenComponentsOfAnAppNotInstalled_whenMatching_thenLeavesThemOut() = runTest {
        apps.sendApps(listOf(installedApp("com.alpha")))
        components.sendComponents(OWNER, listOf(status("com.alpha", "com.tracker.A"), status("com.gone", "com.tracker.B")))

        assertThat(matcher().matches(OWNER).first().allComponents.map { it.declaration.id.packageName }).containsExactly("com.alpha")
    }

    @Test
    fun givenRuleObserved_whenAnAppIsInstalledAndUpdated_thenMatchCountsFollowTheCache() = runTest {
        val packageName = "com.alpha"

        matcher().matches(OWNER).test {
            assertThat(awaitItem().appCountOf(TRACKER.id)).isEqualTo(0)

            apps.sendApps(listOf(installedApp(packageName)))
            components.sendComponents(OWNER, listOf(status(packageName, "com.tracker.Replacement")))
            assertThat(awaitItem().appCountOf(TRACKER.id)).isEqualTo(1)

            components.sendComponents(OWNER, listOf(status(packageName, "com.alpha.Main")))
            assertThat(awaitItem().appCountOf(TRACKER.id)).isEqualTo(0)
        }
    }

    @Test
    fun givenMatches_whenTheCacheStateChanges_thenEmitsTheNewState() = runTest {
        apps.sendApps(listOf(installedApp("com.alpha")))
        components.sendComponents(OWNER, listOf(status("com.alpha", "com.tracker.A")))

        matcher().matches(OWNER).test {
            assertThat(awaitItem().componentsOf(TRACKER.id).single().state.pm).isEqualTo(PmSetting.DEFAULT)
            components.sendComponents(OWNER, listOf(status("com.alpha", "com.tracker.A", pm = PmSetting.DISABLED)))
            assertThat(awaitItem().componentsOf(TRACKER.id).single().state.pm).isEqualTo(PmSetting.DISABLED)
        }
    }

    @Test
    fun givenMatches_whenTheKeywordsChange_thenMatchesAgain() = runTest {
        apps.sendApps(listOf(installedApp("com.alpha")))
        components.sendComponents(OWNER, listOf(status("com.alpha", "com.tracker.A"), status("com.alpha", "com.ads.B")))

        matcher().matches(OWNER).test {
            assertThat(awaitItem().componentsOf(TRACKER.id).map { it.declaration.id.className }).containsExactly("com.tracker.A")
            rules.sendRuleList(listOf(TRACKER.copy(searchKeyword = listOf("com.ads."))))
            assertThat(awaitItem().componentsOf(TRACKER.id).map { it.declaration.id.className }).containsExactly("com.ads.B")
        }
    }

    @Test
    fun givenSystemApps_whenTheUserShowsThem_thenTheyAreMatched() = runTest {
        apps.sendApps(listOf(installedApp("com.system", isSystem = true)))
        components.sendComponents(OWNER, listOf(status("com.system", "com.tracker.S")))

        matcher().matches(OWNER).test {
            assertThat(awaitItem().appCountOf(TRACKER.id)).isEqualTo(0)
            userData.sendUserData(defaultUserData.copy(showSystemApps = true))
            assertThat(awaitItem().appCountOf(TRACKER.id)).isEqualTo(1)
        }
    }

    @Test
    fun givenSeveralKeywords_whenMatching_thenEachAppListsItsComponentsAsTheOldRuleDetailDid() = runTest {
        rules.sendRuleList(listOf(TRACKER.copy(searchKeyword = listOf("com.second.", "com.first.", "Both"))))
        apps.sendApps(listOf(installedApp("com.alpha")))
        components.sendComponents(
            OWNER,
            listOf(
                status("com.alpha", "com.first.Activity", ComponentType.ACTIVITY),
                status("com.alpha", "com.first.Both", ComponentType.RECEIVER),
                status("com.alpha", "com.second.Provider", ComponentType.PROVIDER),
                status("com.alpha", "com.second.Receiver", ComponentType.RECEIVER),
                status("com.alpha", "com.second.Service", ComponentType.SERVICE),
                status("com.alpha", "com.second.ZActivity", ComponentType.ACTIVITY),
                status("com.alpha", "com.third.Both", ComponentType.ACTIVITY),
            ),
        )

        val names = matcher().matches(OWNER).first().componentsOf(TRACKER.id).map { it.declaration.id.className }

        // By the first keyword that matches, then activities, services, receivers and providers.
        assertThat(names).containsExactly(
            "com.second.ZActivity",
            "com.second.Service",
            "com.second.Receiver",
            "com.second.Provider",
            "com.first.Activity",
            "com.first.Both",
            "com.third.Both",
        ).inOrder()
    }

    @Test
    fun givenAnAppUpdateChangesItsComponents_whenMatching_thenThatPackageIsMatchedAgain() = runTest {
        apps.sendApps(listOf(installedApp("com.alpha"), installedApp("com.beta")))
        components.sendComponents(OWNER, listOf(status("com.alpha", "com.tracker.Old"), status("com.beta", "com.tracker.B")))

        matcher().matches(OWNER).test {
            assertThat(awaitItem().componentsOf(TRACKER.id).map { it.declaration.id.className }).containsExactly("com.tracker.Old", "com.tracker.B")
            components.sendComponents(
                OWNER,
                listOf(status("com.alpha", "com.tracker.New"), status("com.alpha", "com.other.Gone"), status("com.beta", "com.tracker.B")),
            )
            assertThat(awaitItem().componentsOf(TRACKER.id).map { it.declaration.id.className }).containsExactly("com.tracker.New", "com.tracker.B")
        }
    }

    @Test
    fun givenOverlappingKeywords_whenMatching_thenEachIsFoundWhereverItOccurs() = runTest {
        val keywords = listOf("com.ads", "com.ads.sdk.", "ads.sdk", ".sdk.Main", "Main", "com.ads.sdk.Other", "sdk.sdk")
        val overlapping = keywords.mapIndexed { index, keyword ->
            GeneralRule(id = legacyGeneralRuleId(index + 1), legacyRuleId = index + 1, name = keyword, searchKeyword = listOf(keyword))
        }
        rules.sendRuleList(overlapping)
        apps.sendApps(listOf(installedApp("com.alpha")))
        components.sendComponents(OWNER, listOf(status("com.alpha", "com.ads.sdk.Main"), status("com.alpha", "com.com.ads.Sdk.sdk.sdk")))

        val matches = matcher().matches(OWNER).first()

        assertThat(overlapping.associate { rule -> rule.name to matches.componentsOf(rule.id).map { it.declaration.id.className } }).containsExactly(
            "com.ads",
            listOf("com.ads.sdk.Main", "com.com.ads.Sdk.sdk.sdk"),
            "com.ads.sdk.",
            listOf("com.ads.sdk.Main", "com.com.ads.Sdk.sdk.sdk"),
            "ads.sdk",
            listOf("com.ads.sdk.Main", "com.com.ads.Sdk.sdk.sdk"),
            ".sdk.Main",
            listOf("com.ads.sdk.Main"),
            "Main",
            listOf("com.ads.sdk.Main"),
            "com.ads.sdk.Other",
            emptyList<String>(),
            "sdk.sdk",
            listOf("com.com.ads.Sdk.sdk.sdk"),
        )
    }

    @Test
    fun givenMatchingStopped_whenCollectedAgain_thenOnlyChangedPackagesAreMatchedAgain() = runTest {
        val passes = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                if (message.startsWith("Matched ")) passes += message.substringAfterLast(", ")
            }
        }
        apps.sendApps(listOf(installedApp("com.alpha"), installedApp("com.beta")))
        components.sendComponents(OWNER, listOf(status("com.alpha", "com.tracker.Old"), status("com.beta", "com.tracker.B")))
        val matcher = matcher()
        Timber.plant(tree)
        try {
            matcher.matches(OWNER).first()
            advanceTimeBy(GeneralRuleMatcher.KEEP_MATCHING_MILLIS + 1_000)
            components.sendComponents(OWNER, listOf(status("com.alpha", "com.tracker.New"), status("com.beta", "com.tracker.B")))

            val updated = matcher.matches(OWNER).first()
            assertThat(updated.componentsOf(TRACKER.id).map { it.declaration.id.className }).containsExactly("com.tracker.New", "com.tracker.B")
            assertThat(passes).containsExactly("0 unchanged", "1 unchanged").inOrder()

            advanceTimeBy(GeneralRuleMatcher.KEEP_MATCHING_MILLIS + 1_000)
            rules.sendRuleList(listOf(TRACKER.copy(searchKeyword = listOf(".New"))))
            val changedRules = matcher.matches(OWNER).first()
            assertThat(changedRules.componentsOf(TRACKER.id).map { it.declaration.id.className }).containsExactly("com.tracker.New")
            assertThat(passes.last()).isEqualTo("0 unchanged")
        } finally {
            Timber.uproot(tree)
        }
    }

    @Test
    fun givenRulesThatCannotBeRead_whenMatching_thenTheFailureIsThrownAndTheMatchingRecovers() = runTest {
        apps.sendApps(listOf(installedApp("com.alpha")))
        components.sendComponents(OWNER, listOf(status("com.alpha", "com.tracker.A")))
        var broken = true
        val failing = object : GeneralRuleRepository by rules {
            override fun getGeneralRules(): Flow<List<GeneralRule>> = flow {
                check(!broken) { "The rule file is damaged" }
                emitAll(rules.getGeneralRules())
            }
        }
        val matcher = matcher(generalRules = failing)
        val failures = mutableListOf<Throwable>()
        val counts = mutableListOf<Int>()
        backgroundScope.launch {
            matcher.matches(OWNER)
                .retryWhen { cause, _ ->
                    failures += cause
                    delay(1_000)
                    true
                }
                .collect { counts += it.appCountOf(TRACKER.id) }
        }
        runCurrent()
        assertThat(failures.first()).hasMessageThat().isEqualTo("The rule file is damaged")
        assertThat(counts).isEmpty()

        broken = false
        advanceTimeBy(GeneralRuleMatcher.RETRY_MILLIS + 1_000)

        assertThat(counts).containsExactly(1)
    }

    @Test
    fun givenOneRule_whenOnlyItIsMatched_thenTheCatalogIsNotRead() = runTest {
        apps.sendApps(listOf(installedApp("com.alpha")))
        components.sendComponents(OWNER, listOf(status("com.alpha", "com.tracker.A"), status("com.alpha", "com.ads.B")))
        val other = GeneralRule(id = legacyGeneralRuleId(2), legacyRuleId = 2, name = "Ads", searchKeyword = listOf("com.ads."))
        rules.sendRuleList(listOf(TRACKER, other))
        var catalogReads = 0
        val counting = object : GeneralRuleRepository by rules {
            override fun getGeneralRules(): Flow<List<GeneralRule>> = rules.getGeneralRules().onStart { catalogReads++ }
        }

        val matched = matcher(generalRules = counting).matches(OWNER, other.id).first()

        assertThat(matched.map { it.declaration.id.className }).containsExactly("com.ads.B")
        assertThat(catalogReads).isEqualTo(0)
    }

    @Test
    fun givenExclusiveSdkManifestAndReservedComponent_whenMatching_thenAttributesToSdkAndProtectsFromLegacyKeywords() = runTest {
        val standalone = GeneralRule(id = "com.example.ads", name = "Example Ads")
        val legacyOverlap = GeneralRule(id = legacyGeneralRuleId(2), legacyRuleId = 2, name = "Overlap", searchKeyword = listOf("com.example.ads."))
        rules.sendRuleList(listOf(standalone, legacyOverlap))
        sdkCode.manifestSnapshot = SdkManifestCatalog(
            catalogRevision = "sdk-scanner/3:rev1",
            exclusiveComponentOwners = mapOf("component:activity:com.example.ads.BannerActivity" to standalone.id),
            reservedComponentClasses = setOf("com.example.ads.BannerActivity", "com.example.ads.SharedHelper"),
        )
        apps.sendApps(listOf(installedApp("com.alpha")))
        components.sendComponents(
            OWNER,
            listOf(
                status("com.alpha", "com.example.ads.BannerActivity", ComponentType.ACTIVITY),
                status("com.alpha", "com.example.ads.SharedHelper", ComponentType.SERVICE),
                status("com.alpha", "com.example.ads.UnreservedReceiver", ComponentType.RECEIVER),
            ),
        )

        val matches = matcher().matches(OWNER).first()

        assertThat(matches.appCountOf(standalone.id)).isEqualTo(1)
        assertThat(matches.componentsOf(standalone.id).map { it.declaration.id.className })
            .containsExactly("com.example.ads.BannerActivity")
        assertThat(matches.componentsOf(legacyOverlap.id).map { it.declaration.id.className })
            .containsExactly("com.example.ads.UnreservedReceiver")
    }

    @Test
    fun givenDexOnlySdkWithZeroComponents_whenCachedDexMatchesExist_thenCountsAppWithEmptyComponents() = runTest {
        val posthog = GeneralRule(id = "com.posthog.posthog.android", name = "PostHog")
        rules.sendRuleList(listOf(posthog))
        sdkCode.sendCatalogVersion(SdkCatalogVersion("sdk-scanner/3:rev1", fresh = true))
        sdkCode.cachedDexMatches[AppKey("com.alpha", OWNER)] = setOf(posthog.id)
        apps.sendApps(listOf(installedApp("com.alpha")))
        components.sendComponents(OWNER, emptyList())

        val matches = matcher().matches(OWNER).first { it.appCountOf(posthog.id) > 0 }

        assertThat(matches.appCountOf(posthog.id)).isEqualTo(1)
        assertThat(matches.appsOf(posthog.id)).containsExactly(RuleAppMatch(AppKey("com.alpha", OWNER), emptyList()))
        assertThat(matches.componentsOf(posthog.id)).isEmpty()
        assertThat(matches.allComponents).isEmpty()
        assertThat(sdkCode.scannedDexApps).isEmpty()
    }

    private companion object {
        val TRACKER = GeneralRule(id = legacyGeneralRuleId(1), legacyRuleId = 1, name = "Tracker", searchKeyword = listOf("com.tracker."))
    }
}
