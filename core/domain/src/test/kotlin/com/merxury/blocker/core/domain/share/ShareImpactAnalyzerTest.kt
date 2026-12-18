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

package com.merxury.blocker.core.domain.share

import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.manifest.ActivityActionMask
import com.merxury.blocker.core.model.manifest.ActivityCategoryMask
import com.merxury.blocker.core.model.manifest.ActivityFilterSummary
import com.merxury.blocker.core.model.manifest.ActivityIntentSummary
import com.merxury.blocker.core.model.manifest.DeclarationCoverage
import com.merxury.blocker.core.model.share.ShareImpact
import com.merxury.blocker.core.model.share.ShareImpactAnalyzer
import com.merxury.blocker.core.model.share.ShareRiskReason
import com.merxury.blocker.core.model.share.WriteAccess
import org.junit.Test

class ShareImpactAnalyzerTest {

    @Test
    fun givenDedicatedShareAliasTargetingLauncherMain_whenAnalyzingBoth_thenAliasIsDedicatedAndMainIsProtected() {
        val pkg = "com.example.chat"
        val mainId = ComponentId(pkg, "$pkg.MainActivity")
        val shareAliasId = ComponentId(pkg, "$pkg.ShareAlias")
        val launcherAliasId = ComponentId(pkg, "$pkg.LauncherAlias")

        val main = summary(
            id = mainId,
            filters = listOf(sendFilter()),
        )
        val launcherAlias = summary(
            id = launcherAliasId,
            targetActivity = mainId,
            filters = listOf(launcherFilter()),
        )
        val shareAlias = summary(
            id = shareAliasId,
            targetActivity = mainId,
            filters = listOf(sendFilter()),
        )
        val all = listOf(main, launcherAlias, shareAlias)

        // Disabling ShareAlias does NOT affect MainActivity or LauncherAlias -> DEDICATED.
        val aliasAssessment = ShareImpactAnalyzer.analyze(
            id = shareAliasId,
            declaration = shareAlias,
            coverage = DeclarationCoverage.COMPLETE,
            packageActivities = all,
            isSystemApp = false,
            selfPackageName = SELF,
            writeAccess = WriteAccess.ALLOWED,
        )
        assertThat(aliasAssessment.impact).isEqualTo(ShareImpact.DEDICATED)

        // Disabling MainActivity breaks LauncherAlias -> PROTECTED!
        val mainAssessment = ShareImpactAnalyzer.analyze(
            id = mainId,
            declaration = main,
            coverage = DeclarationCoverage.COMPLETE,
            packageActivities = all,
            isSystemApp = false,
            selfPackageName = SELF,
            writeAccess = WriteAccess.ALLOWED,
        )
        assertThat(mainAssessment.impact).isEqualTo(ShareImpact.PROTECTED)
        assertThat(mainAssessment.reasons).containsAtLeast(
            ShareRiskReason.LAUNCHER_ENTRY,
            ShareRiskReason.INCOMING_ALIAS_DEPENDENCY,
        )
    }

    @Test
    fun givenSeparateMainDefaultAndSendLauncherFilters_whenAnalyzing_thenPreservesFilterBoundaries() {
        val pkg = "com.example.boundary"
        val splitBoundaryId = ComponentId(pkg, "$pkg.SplitBoundary")
        val realLauncherId = ComponentId(pkg, "$pkg.RealLauncher")

        val splitBoundary = summary(
            id = splitBoundaryId,
            filters = listOf(
                ActivityFilterSummary(
                    actions = setOf("android.intent.action.MAIN"),
                    categories = setOf("android.intent.category.DEFAULT"),
                ),
                ActivityFilterSummary(
                    actions = setOf("android.intent.action.SEND"),
                    categories = setOf("android.intent.category.LAUNCHER"),
                ),
            ),
        )
        val realLauncher = summary(
            id = realLauncherId,
            filters = listOf(launcherFilter(), sendFilter()),
        )

        val splitAssessment = ShareImpactAnalyzer.analyze(
            id = splitBoundaryId,
            declaration = splitBoundary,
            coverage = DeclarationCoverage.COMPLETE,
            packageActivities = listOf(splitBoundary),
            isSystemApp = false,
            selfPackageName = SELF,
            writeAccess = WriteAccess.ALLOWED,
        )
        assertThat(splitAssessment.impact).isEqualTo(ShareImpact.SHARED)
        assertThat(splitAssessment.reasons).doesNotContain(ShareRiskReason.LAUNCHER_ENTRY)

        val launcherAssessment = ShareImpactAnalyzer.analyze(
            id = realLauncherId,
            declaration = realLauncher,
            coverage = DeclarationCoverage.COMPLETE,
            packageActivities = listOf(realLauncher),
            isSystemApp = false,
            selfPackageName = SELF,
            writeAccess = WriteAccess.ALLOWED,
        )
        assertThat(launcherAssessment.impact).isEqualTo(ShareImpact.PROTECTED)
        assertThat(launcherAssessment.reasons).contains(ShareRiskReason.LAUNCHER_ENTRY)
    }

    @Test
    fun givenProtectedSystemOrSelfTargetWithPartialCoverage_whenAnalyzing_thenProtectedTakesPrecedenceOverUnverified() {
        val resolverId = ComponentId("com.android.intentresolver", "com.android.intentresolver.ChooserActivity")
        val selfId = ComponentId(SELF, "$SELF.ShareActivity")

        val resolverAssessment = ShareImpactAnalyzer.analyze(
            id = resolverId,
            declaration = null,
            coverage = DeclarationCoverage.UNAVAILABLE,
            packageActivities = emptyList(),
            isSystemApp = true,
            selfPackageName = SELF,
            writeAccess = WriteAccess.ALLOWED,
        )
        assertThat(resolverAssessment.impact).isEqualTo(ShareImpact.PROTECTED)
        assertThat(resolverAssessment.reasons).contains(ShareRiskReason.PROTECTED_SYSTEM_COMPONENT)

        val selfAssessment = ShareImpactAnalyzer.analyze(
            id = selfId,
            declaration = null,
            coverage = DeclarationCoverage.PARTIAL,
            packageActivities = emptyList(),
            isSystemApp = false,
            selfPackageName = SELF,
            writeAccess = WriteAccess.ALLOWED,
        )
        assertThat(selfAssessment.impact).isEqualTo(ShareImpact.PROTECTED)
        assertThat(selfAssessment.reasons).contains(ShareRiskReason.SELF_PACKAGE)
    }

    @Test
    fun givenSharedViewOrProcessTextOrUnsupportedFilter_whenAnalyzing_thenClassifiesAccurately() {
        val pkg = "com.example.notes"
        val sharedId = ComponentId(pkg, "$pkg.ViewAndShare")
        val unsupportedId = ComponentId(pkg, "$pkg.WeirdShare")
        val filterlessId = ComponentId(pkg, "$pkg.NoShareFilter")

        val shared = summary(
            id = sharedId,
            filters = listOf(
                sendFilter(hasMimeGroup = true),
                ActivityFilterSummary(
                    actions = setOf("android.intent.action.VIEW", "android.intent.action.PROCESS_TEXT"),
                    categories = setOf("android.intent.category.DEFAULT", "android.intent.category.BROWSABLE"),
                ),
            ),
            hasShortcutMetadata = true,
        )
        val sharedAssessment = ShareImpactAnalyzer.analyze(
            id = sharedId,
            declaration = shared,
            coverage = DeclarationCoverage.COMPLETE,
            packageActivities = listOf(shared),
            isSystemApp = false,
            selfPackageName = SELF,
            writeAccess = WriteAccess.ALLOWED,
        )
        assertThat(sharedAssessment.impact).isEqualTo(ShareImpact.SHARED)
        assertThat(sharedAssessment.reasons).containsAtLeast(
            ShareRiskReason.DEEP_LINK_OR_VIEW,
            ShareRiskReason.PROCESS_TEXT_HANDLER,
            ShareRiskReason.DYNAMIC_MIME_GROUP,
            ShareRiskReason.DIRECT_SHARE_METADATA,
        )

        val unsupported = summary(
            id = unsupportedId,
            filters = listOf(sendFilter(hasUnsupportedAttributes = true)),
        )
        val unsupportedAssessment = ShareImpactAnalyzer.analyze(
            id = unsupportedId,
            declaration = unsupported,
            coverage = DeclarationCoverage.COMPLETE,
            packageActivities = listOf(unsupported),
            isSystemApp = false,
            selfPackageName = SELF,
            writeAccess = WriteAccess.ALLOWED,
        )
        assertThat(unsupportedAssessment.impact).isEqualTo(ShareImpact.UNVERIFIED)
        assertThat(unsupportedAssessment.reasons).contains(ShareRiskReason.UNSUPPORTED_FILTER_ATTRIBUTES)

        val filterless = summary(id = filterlessId, filters = emptyList())
        val filterlessAssessment = ShareImpactAnalyzer.analyze(
            id = filterlessId,
            declaration = filterless,
            coverage = DeclarationCoverage.COMPLETE,
            packageActivities = listOf(filterless),
            isSystemApp = false,
            selfPackageName = SELF,
            writeAccess = WriteAccess.ALLOWED,
        )
        assertThat(filterlessAssessment.impact).isEqualTo(ShareImpact.UNVERIFIED)
    }

    @Test
    fun givenBrowsableCategoryOnShareFilter_whenAnalyzing_thenClassifiesAsShared() {
        val pkg = "com.example.browsable"
        val id = ComponentId(pkg, "$pkg.BrowsableShare")
        val entry = summary(
            id = id,
            filters = listOf(
                ActivityFilterSummary(
                    actions = setOf("android.intent.action.SEND"),
                    categories = setOf("android.intent.category.DEFAULT", "android.intent.category.BROWSABLE"),
                    mimeTypes = setOf("text/plain"),
                ),
            ),
        )

        val assessment = ShareImpactAnalyzer.analyze(
            id = id,
            declaration = entry,
            coverage = DeclarationCoverage.COMPLETE,
            packageActivities = listOf(entry),
            isSystemApp = false,
            selfPackageName = SELF,
            writeAccess = WriteAccess.ALLOWED,
        )

        assertThat(assessment.impact).isEqualTo(ShareImpact.SHARED)
        assertThat(assessment.reasons).contains(ShareRiskReason.OTHER_NON_SHARE_FILTER)
    }

    @Test
    fun givenViewOnlyActivityWithoutShareFilter_whenAnalyzing_thenClassifiesAsUnverifiedNotShared() {
        val pkg = "com.example.viewer"
        val id = ComponentId(pkg, "$pkg.ViewerActivity")
        val entry = summary(
            id = id,
            filters = listOf(
                ActivityFilterSummary(
                    actions = setOf("android.intent.action.VIEW"),
                    categories = setOf("android.intent.category.DEFAULT", "android.intent.category.BROWSABLE"),
                ),
            ),
        )

        val assessment = ShareImpactAnalyzer.analyze(
            id = id,
            declaration = entry,
            coverage = DeclarationCoverage.COMPLETE,
            packageActivities = listOf(entry),
            isSystemApp = false,
            selfPackageName = SELF,
            writeAccess = WriteAccess.ALLOWED,
        )

        assertThat(assessment.impact).isEqualTo(ShareImpact.UNVERIFIED)
        assertThat(assessment.reasons).contains(ShareRiskReason.DECLARATION_INCOMPLETE)
    }

    private fun sendFilter(
        hasMimeGroup: Boolean = false,
        hasUnsupportedAttributes: Boolean = false,
    ) = ActivityFilterSummary(
        actions = setOf("android.intent.action.SEND"),
        categories = setOf("android.intent.category.DEFAULT"),
        mimeTypes = setOf("text/plain"),
        hasMimeGroup = hasMimeGroup,
        hasUnsupportedAttributes = hasUnsupportedAttributes,
    )

    private fun launcherFilter() = ActivityFilterSummary(
        actions = setOf("android.intent.action.MAIN"),
        categories = setOf("android.intent.category.LAUNCHER"),
    )

    private fun summary(
        id: ComponentId,
        targetActivity: ComponentId? = null,
        filters: List<ActivityFilterSummary> = emptyList(),
        hasShortcutMetadata: Boolean = false,
    ) = ActivityIntentSummary(
        id = id,
        targetActivity = targetActivity,
        exported = true,
        enabledInManifest = true,
        permission = null,
        actionMask = ActivityActionMask.fromActions(filters.flatMap { it.actions }),
        categoryMask = ActivityCategoryMask.fromCategories(filters.flatMap { it.categories }),
        filters = filters,
        hasShortcutMetadata = hasShortcutMetadata,
        hasChooserTargetService = false,
        coverage = DeclarationCoverage.COMPLETE,
    )

    private companion object {
        const val SELF = "com.merxury.blocker"
    }
}
