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

package com.merxury.blocker.core.model.share

import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.manifest.ActivityFilterSummary
import com.merxury.blocker.core.model.manifest.ActivityIntentSummary
import com.merxury.blocker.core.model.manifest.DeclarationCoverage

/**
 * Pure domain analyzer that evaluates the blast radius of disabling a single `<activity>` or
 * `<activity-alias>` via PackageManager.
 *
 * Key invariants:
 * - Preserves per-`<intent-filter>` boundaries (actions and categories from separate filters are
 *   never mixed).
 * - Respects directional `<activity-alias>` dependencies: disabling a dedicated `ShareAlias` does
 *   not affect its `targetActivity` or sibling aliases, whereas disabling a concrete activity
 *   breaks every `<activity-alias>` targeting it.
 * - Fails closed to [ShareImpact.UNVERIFIED] whenever declaration coverage is incomplete or a
 *   filter contains unsupported attributes, while always keeping [ShareImpact.PROTECTED] highest
 *   priority.
 */
object ShareImpactAnalyzer {

    val PROTECTED_SYSTEM_PACKAGES = setOf(
        "android",
        "com.android.intentresolver",
        "com.android.systemui",
    )

    val SHARE_ACTIONS = setOf(
        "android.intent.action.SEND",
        "android.intent.action.SEND_MULTIPLE",
    )

    private const val ACTION_MAIN = "android.intent.action.MAIN"
    private const val ACTION_VIEW = "android.intent.action.VIEW"
    private const val ACTION_CHOOSER = "android.intent.action.CHOOSER"
    private const val ACTION_PROCESS_TEXT = "android.intent.action.PROCESS_TEXT"
    private val DOCUMENT_OR_PICKER_ACTIONS = setOf(
        "android.intent.action.PICK",
        "android.intent.action.GET_CONTENT",
        "android.intent.action.OPEN_DOCUMENT",
        "android.intent.action.CREATE_DOCUMENT",
        "android.intent.action.OPEN_DOCUMENT_TREE",
    )
    private val EDIT_OR_SENDTO_ACTIONS = setOf(
        "android.intent.action.EDIT",
        "android.intent.action.SENDTO",
        "android.intent.action.WEB_SEARCH",
        "android.intent.action.ASSIST",
        "android.intent.action.SEARCH",
    )

    private const val CATEGORY_LAUNCHER = "android.intent.category.LAUNCHER"
    private const val CATEGORY_LEANBACK_LAUNCHER = "android.intent.category.LEANBACK_LAUNCHER"
    private const val CATEGORY_HOME = "android.intent.category.HOME"
    private val SAFE_SHARE_CATEGORIES = setOf(
        "android.intent.category.DEFAULT",
        "android.intent.category.ALTERNATIVE",
        "android.intent.category.SELECTED_ALTERNATIVE",
    )

    private val PROTECTED_SYSTEM_CLASS_SUFFIXES = setOf(
        ".ResolverActivity",
        ".ChooserActivity",
        ".IntentForwarderActivity",
        ".CrossProfileIntentForwarderActivity",
    )

    private val PROTECTED_REASONS = setOf(
        ShareRiskReason.SELF_PACKAGE,
        ShareRiskReason.PROTECTED_SYSTEM_COMPONENT,
        ShareRiskReason.LAUNCHER_ENTRY,
        ShareRiskReason.HOME_ENTRY,
        ShareRiskReason.CHOOSER_OR_RESOLVER,
    )

    private val UNVERIFIED_REASONS = setOf(
        ShareRiskReason.DECLARATION_INCOMPLETE,
        ShareRiskReason.UNSUPPORTED_FILTER_ATTRIBUTES,
    )

    private val SHARED_REASONS = setOf(
        ShareRiskReason.DEEP_LINK_OR_VIEW,
        ShareRiskReason.PROCESS_TEXT_HANDLER,
        ShareRiskReason.DOCUMENT_OR_PICKER,
        ShareRiskReason.EDIT_OR_SENDTO_HANDLER,
        ShareRiskReason.OTHER_NON_SHARE_FILTER,
        ShareRiskReason.INCOMING_ALIAS_DEPENDENCY,
    )

    fun analyze(
        id: ComponentId,
        declaration: ActivityIntentSummary?,
        coverage: DeclarationCoverage,
        packageActivities: List<ActivityIntentSummary>,
        isSystemApp: Boolean,
        selfPackageName: String,
        writeAccess: WriteAccess,
    ): ShareAssessment {
        val reasons = LinkedHashSet<ShareRiskReason>()

        // 1. Package/system protection checks (always evaluated even when declaration is unavailable).
        if (id.packageName == selfPackageName) {
            reasons += ShareRiskReason.SELF_PACKAGE
        }
        if (
            id.packageName in PROTECTED_SYSTEM_PACKAGES ||
            (isSystemApp && PROTECTED_SYSTEM_CLASS_SUFFIXES.any { id.className.endsWith(it) })
        ) {
            reasons += ShareRiskReason.PROTECTED_SYSTEM_COMPONENT
        }

        // 2. Coverage & unsupported-attribute checks.
        if (declaration == null || coverage != DeclarationCoverage.COMPLETE || declaration.coverage != DeclarationCoverage.COMPLETE) {
            reasons += ShareRiskReason.DECLARATION_INCOMPLETE
        }

        if (declaration != null) {
            inspectFilters(declaration.filters, reasons)
            if (!declaresShareFilter(declaration)) {
                reasons += ShareRiskReason.DECLARATION_INCOMPLETE
            }
            if (declaration.hasShortcutMetadata || declaration.hasChooserTargetService) {
                reasons += ShareRiskReason.DIRECT_SHARE_METADATA
            }
            if (!declaration.permission.isNullOrBlank()) {
                reasons += ShareRiskReason.PERMISSION_GUARDED
            }

            // 3. Directional alias graph: only a concrete activity can have incoming aliases.
            if (!declaration.isAlias) {
                val incomingAliases = packageActivities.filter { it.targetActivity == id }
                if (incomingAliases.isNotEmpty()) {
                    reasons += ShareRiskReason.INCOMING_ALIAS_DEPENDENCY
                    for (alias in incomingAliases) {
                        if (alias.coverage != DeclarationCoverage.COMPLETE) {
                            reasons += ShareRiskReason.DECLARATION_INCOMPLETE
                        }
                        inspectFilters(alias.filters, reasons)
                    }
                }
            }
        }

        val impact = when {
            reasons.any { it in PROTECTED_REASONS } -> ShareImpact.PROTECTED
            reasons.any { it in UNVERIFIED_REASONS } -> ShareImpact.UNVERIFIED
            reasons.any { it in SHARED_REASONS } -> ShareImpact.SHARED
            else -> ShareImpact.DEDICATED
        }

        return ShareAssessment(
            impact = impact,
            reasons = reasons,
            writeAccess = writeAccess,
        )
    }

    /** Whether [declaration] currently declares at least one standard SEND / SEND_MULTIPLE filter. */
    fun declaresShareFilter(declaration: ActivityIntentSummary?): Boolean = declaration?.filters?.any { filter ->
        filter.actions.any { it in SHARE_ACTIONS }
    } == true

    private fun inspectFilters(
        filters: List<ActivityFilterSummary>,
        reasons: MutableSet<ShareRiskReason>,
    ) {
        for (filter in filters) {
            if (filter.hasUnsupportedAttributes) {
                reasons += ShareRiskReason.UNSUPPORTED_FILTER_ATTRIBUTES
            }
            val actions = filter.actions
            val categories = filter.categories

            if (ACTION_CHOOSER in actions) {
                reasons += ShareRiskReason.CHOOSER_OR_RESOLVER
            }
            if (ACTION_MAIN in actions && (CATEGORY_LAUNCHER in categories || CATEGORY_LEANBACK_LAUNCHER in categories)) {
                reasons += ShareRiskReason.LAUNCHER_ENTRY
            }
            if (ACTION_MAIN in actions && CATEGORY_HOME in categories) {
                reasons += ShareRiskReason.HOME_ENTRY
            }

            val hasShareAction = actions.any { it in SHARE_ACTIONS }
            if (hasShareAction) {
                if (filter.hasMimeGroup) {
                    reasons += ShareRiskReason.DYNAMIC_MIME_GROUP
                }
                if (filter.hasUriConstraints) {
                    reasons += ShareRiskReason.URI_CONSTRAINED_SHARE_FILTER
                }
            }

            // Inspect every non-share action inside this filter boundary.
            for (action in actions) {
                if (action in SHARE_ACTIONS) continue
                when {
                    action == ACTION_CHOOSER -> reasons += ShareRiskReason.CHOOSER_OR_RESOLVER

                    action == ACTION_VIEW -> reasons += ShareRiskReason.DEEP_LINK_OR_VIEW

                    action == ACTION_PROCESS_TEXT -> reasons += ShareRiskReason.PROCESS_TEXT_HANDLER

                    action in DOCUMENT_OR_PICKER_ACTIONS -> reasons += ShareRiskReason.DOCUMENT_OR_PICKER

                    action in EDIT_OR_SENDTO_ACTIONS -> reasons += ShareRiskReason.EDIT_OR_SENDTO_HANDLER

                    action == ACTION_MAIN && (
                        CATEGORY_LAUNCHER in categories ||
                            CATEGORY_LEANBACK_LAUNCHER in categories ||
                            CATEGORY_HOME in categories
                        ) -> Unit

                    // Already classified as LAUNCHER_ENTRY / HOME_ENTRY above.

                    else -> reasons += ShareRiskReason.OTHER_NON_SHARE_FILTER
                }
            }

            // Any category outside SAFE_SHARE_CATEGORIES (including BROWSABLE, LAUNCHER, HOME, or
            // custom categories) on a share filter has non-standard semantics; classify as SHARED.
            if (hasShareAction && categories.any { it !in SAFE_SHARE_CATEGORIES }) {
                reasons += ShareRiskReason.OTHER_NON_SHARE_FILTER
            }
        }
    }
}
