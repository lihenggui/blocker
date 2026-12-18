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
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ComponentOutcome
import com.merxury.blocker.core.model.manifest.ActivityIntentSummary
import com.merxury.blocker.core.model.manifest.DeclarationCoverage
import kotlin.time.Instant

/**
 * The fixed set of standard Android share intent probes executed against PackageManager.
 *
 * These four probes cover broad single-item and multi-item shares plus the two highest-frequency
 * concrete MIME types without exploding Binder queries.
 */
enum class ShareProbe(
    val action: String,
    val mimeType: String,
) {
    SEND_ANY("android.intent.action.SEND", "*/*"),
    SEND_MULTIPLE_ANY("android.intent.action.SEND_MULTIPLE", "*/*"),
    SEND_TEXT("android.intent.action.SEND", "text/plain"),
    SEND_IMAGE("android.intent.action.SEND", "image/*"),
}

/** Three-valued boolean fact distinguishing explicit absence from unreadability. */
enum class Fact {
    YES,
    NO,
    UNKNOWN,
}

/** Accessibility of the target Android user or profile. */
enum class ProfileAccess {
    AVAILABLE,
    LOCKED,
    QUIET,
    STOPPED,
    UNREACHABLE,
    UNKNOWN,
}

/** Orthogonal availability facts for an app in a specific user. */
data class AppAvailability(
    val installed: Fact,
    val enabled: Fact,
    val suspended: Fact,
    val hidden: Fact,
) {
    val isExplicitlyUnavailable: Boolean
        get() = installed == Fact.NO || enabled == Fact.NO || suspended == Fact.YES || hidden == Fact.YES
}

/** Effective PackageManager-layer availability of a component, independent of IFW and app state. */
enum class PmAvailability {
    ENABLED,
    DISABLED_OVERRIDE,
    DISABLED_BY_MANIFEST,
    UNKNOWN,
}

/** Derives [PmAvailability] strictly from manifest default and PackageManager override. */
fun pmAvailability(
    manifestEnabled: Boolean?,
    pm: PmSetting,
): PmAvailability = when (pm) {
    PmSetting.ENABLED -> PmAvailability.ENABLED

    PmSetting.DISABLED -> PmAvailability.DISABLED_OVERRIDE

    PmSetting.DEFAULT -> when (manifestEnabled) {
        true -> PmAvailability.ENABLED
        false -> PmAvailability.DISABLED_BY_MANIFEST
        null -> PmAvailability.UNKNOWN
    }

    PmSetting.UNKNOWN -> PmAvailability.UNKNOWN
}

/** Whether Blocker holds a valid, verifiable PackageManager disable claim for a component. */
sealed interface PmOwnership {
    /** No active Blocker PM block record exists for this component. */
    data object None : PmOwnership

    /** Confirmed Blocker claim matching the current installation with exact prior PM setting. */
    data class Confirmed(
        val previous: PmSetting,
        val token: String,
    ) : PmOwnership

    /** Pre-v2 Blocker claim whose original PM setting before blocking is unknown. */
    data object Legacy : PmOwnership

    /** Prepared write whose completion was never confirmed (e.g. interrupted by process death). */
    data object Unconfirmed : PmOwnership

    /** Claim belongs to a prior installation of the same package name (reinstalled). */
    data object Stale : PmOwnership

    /** Claim exists but installation continuity could not be verified. */
    data object Unknown : PmOwnership
}

/** Which PackageManager execution path performed an activity resolution query. */
enum class ResolutionContext {
    LOCAL_PM,
    PRIVILEGED_PM,
}

/** Evidence recorded from running [ShareProbe] queries for a component. */
data class ResolutionEvidence(
    val matched: Set<ShareProbe>,
    val attempted: Set<ShareProbe>,
    val failed: Set<ShareProbe>,
    val queriedAt: Instant,
    val context: ResolutionContext,
    val isStale: Boolean = false,
) {
    val status: ResolutionStatus
        get() = when {
            isStale -> ResolutionStatus.STALE
            attempted.isEmpty() -> ResolutionStatus.NOT_QUERIED
            matched.isNotEmpty() -> ResolutionStatus.MATCHED
            failed.isNotEmpty() -> ResolutionStatus.INCONCLUSIVE
            else -> ResolutionStatus.NO_MATCH_IN_PROBES
        }
}

/** Summary status derived from [ResolutionEvidence]. */
enum class ResolutionStatus {
    MATCHED,
    NO_MATCH_IN_PROBES,
    NOT_QUERIED,
    INCONCLUSIVE,
    STALE,
}

/** Blast-radius classification of disabling a share component via PackageManager. */
enum class ShareImpact {
    /** Dedicated share entry; disabling affects only this share target. */
    DEDICATED,

    /** Shares non-share responsibilities (e.g. VIEW, PROCESS_TEXT, or incoming aliases). */
    SHARED,

    /** Launcher, Home, system resolver/chooser, or Blocker itself; never hidable. */
    PROTECTED,

    /** Declaration coverage is incomplete or contains unsupported filter constructs. */
    UNVERIFIED,
}

/** Specific evidence explaining a [ShareAssessment]. */
enum class ShareRiskReason {
    LAUNCHER_ENTRY,
    HOME_ENTRY,
    DEEP_LINK_OR_VIEW,
    PROCESS_TEXT_HANDLER,
    DOCUMENT_OR_PICKER,
    EDIT_OR_SENDTO_HANDLER,
    CHOOSER_OR_RESOLVER,
    OTHER_NON_SHARE_FILTER,
    INCOMING_ALIAS_DEPENDENCY,
    DYNAMIC_MIME_GROUP,
    URI_CONSTRAINED_SHARE_FILTER,
    DIRECT_SHARE_METADATA,
    SELF_PACKAGE,
    PROTECTED_SYSTEM_COMPONENT,
    DECLARATION_INCOMPLETE,
    UNSUPPORTED_FILTER_ATTRIBUTES,
    PERMISSION_GUARDED,
}

/** Whether the active privileged channel can write PM settings for this target. */
enum class WriteAccess {
    ALLOWED,
    NO_PRIVILEGE,
    SHELL_ONLY_LIMITED,
    PROFILE_UNAVAILABLE,
    UNKNOWN,
}

/** Risk and write-permission assessment for one share candidate. */
data class ShareAssessment(
    val impact: ShareImpact,
    val reasons: Set<ShareRiskReason>,
    val writeAccess: WriteAccess,
)

/** Allowed domain actions on a projected share target. */
enum class ShareAction {
    /** Safe single or batch hide via PackageManager `DISABLED`. */
    HIDE,

    /** Single-item hide requiring explicit user acknowledgement of shared impact; forbidden in batch. */
    HIDE_WITH_SHARED_IMPACT,

    /** Exact restore back to Blocker's recorded prior PM setting (`DEFAULT` or `ENABLED`). */
    RESTORE_EXACT,
}

/** Domain classification bucket of a share target. */
enum class InventoryScope {
    CURRENT,
    RESTORABLE,
    DIAGNOSTIC,
    EXCLUDED,
}

/** Explains why a share target is read-only or excluded from actions. */
enum class ShareRestriction {
    PROTECTED_TARGET,
    UNVERIFIED_DECLARATION,
    NO_WRITE_ACCESS,
    PROFILE_UNAVAILABLE,
    APP_UNAVAILABLE,
    PM_STATE_UNKNOWN,
    UNCONFIRMED_CLAIM,
    LEGACY_CLAIM_NO_PREVIOUS,
    STALE_CLAIM,
    NO_BLOCKER_CLAIM,
    NOT_MATCHED_IN_PROBES,
    RESTORE_REQUIRES_REVERIFICATION,
}

/** Unified domain decision computed from [ShareTargetFacts]. */
data class ShareDecision(
    val scope: InventoryScope,
    val actions: Set<ShareAction>,
    val restrictions: Set<ShareRestriction>,
)

/** Orthogonal 6-dimension fact bundle for one share target candidate. */
data class ShareTargetFacts(
    val key: ComponentKey,
    val declaration: ActivityIntentSummary?,
    val coverage: DeclarationCoverage,
    val profile: ProfileAccess,
    val app: AppAvailability,
    val control: ControlState,
    val ownership: PmOwnership,
    val resolution: ResolutionEvidence?,
    val assessment: ShareAssessment,
) {
    val pmAvailability: PmAvailability
        get() = pmAvailability(declaration?.enabledInManifest, control.pm)

    val resolutionStatus: ResolutionStatus
        get() = resolution?.status ?: ResolutionStatus.NOT_QUERIED
}

/** Package revision captured at probe time to detect staleness after app updates. */
data class SharePackageRevision(
    val versionCode: Long,
    val lastUpdateTime: Instant,
)

/** Projected share target pairing orthogonal facts, domain decision, and package revision context. */
data class ShareTarget(
    val facts: ShareTargetFacts,
    val decision: ShareDecision,
    val label: String?,
    val appLabel: String?,
    val versionCode: Long?,
    val lastUpdateTime: Instant?,
    val apkSetStamp: String?,
)

/** Complete projected share cleaner inventory for one user. */
data class ShareInventory(
    val user: UserId,
    val profile: ProfileAccess,
    val writeAccess: WriteAccess,
    val targets: List<ShareTarget>,
) {
    val current: List<ShareTarget> get() = targets.filter { it.decision.scope == InventoryScope.CURRENT }
    val restorable: List<ShareTarget> get() = targets.filter { it.decision.scope == InventoryScope.RESTORABLE }
    val diagnostic: List<ShareTarget> get() = targets.filter { it.decision.scope == InventoryScope.DIAGNOSTIC }
}

/** One validated PM hide operation bound to expected live state and package revision. */
data class ShareHideItem(
    val key: ComponentKey,
    val expectedPm: PmSetting,
    val versionCode: Long,
    val lastUpdateTime: Instant,
    val apkSetStamp: String,
    val exported: Boolean,
    val enabledInManifest: Boolean,
    val isSharedImpact: Boolean = false,
)

/** One validated exact PM restore operation bound to claim identity and package revision. */
data class ShareRestoreItem(
    val key: ComponentKey,
    val restoreTo: PmSetting,
    val expectedClaimToken: String,
    val versionCode: Long,
    val lastUpdateTime: Instant,
    val apkSetStamp: String,
    val exported: Boolean,
    val enabledInManifest: Boolean,
)

/** Reason a requested item could not be included in a [ShareChangePlan]. */
enum class SharePlanRejectionReason {
    WRONG_USER,
    DUPLICATE_TARGET,
    ACTION_NOT_ALLOWED,
    SHARED_IMPACT_FORBIDDEN_IN_BATCH,
    MISSING_REVISION_EVIDENCE,
    INVALID_EXPECTED_PM,
    MISSING_CONFIRMED_CLAIM,
}

/** One item rejected during planning before any system write occurs. */
data class SharePlanRejection(
    val key: ComponentKey,
    val reason: SharePlanRejectionReason,
)

/** Executable PM-only share cleaner plan produced by the domain planner. */
data class ShareChangePlan(
    val user: UserId,
    val hides: List<ShareHideItem> = emptyList(),
    val restores: List<ShareRestoreItem> = emptyList(),
    val rejected: List<SharePlanRejection> = emptyList(),
) {
    val isEmpty: Boolean get() = hides.isEmpty() && restores.isEmpty()
}

/** Outcome of executing a [ShareChangePlan] through PackageManager. */
data class ShareApplyResult(
    val outcomes: List<ComponentOutcome>,
    val rejected: List<SharePlanRejection> = emptyList(),
    val skippedByGuard: Set<ComponentId> = emptySet(),
)
