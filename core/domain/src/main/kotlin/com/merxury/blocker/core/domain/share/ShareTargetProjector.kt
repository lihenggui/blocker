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

import com.merxury.blocker.core.data.device.ShareUserDataSnapshot
import com.merxury.blocker.core.data.device.resolveProfileAccess
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.manifest.ActivityActionMask
import com.merxury.blocker.core.model.manifest.DeclarationCoverage
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.privileged.UnavailableReason
import com.merxury.blocker.core.model.share.AppAvailability
import com.merxury.blocker.core.model.share.Fact
import com.merxury.blocker.core.model.share.InventoryScope
import com.merxury.blocker.core.model.share.PmAvailability
import com.merxury.blocker.core.model.share.PmOwnership
import com.merxury.blocker.core.model.share.ProfileAccess
import com.merxury.blocker.core.model.share.ResolutionEvidence
import com.merxury.blocker.core.model.share.ResolutionStatus
import com.merxury.blocker.core.model.share.ShareAction
import com.merxury.blocker.core.model.share.ShareDecision
import com.merxury.blocker.core.model.share.ShareImpact
import com.merxury.blocker.core.model.share.ShareImpactAnalyzer
import com.merxury.blocker.core.model.share.ShareInventory
import com.merxury.blocker.core.model.share.ShareRestriction
import com.merxury.blocker.core.model.share.ShareTarget
import com.merxury.blocker.core.model.share.ShareTargetFacts
import com.merxury.blocker.core.model.share.WriteAccess

/**
 * Pure domain projector mapping raw observed evidence ([ShareUserDataSnapshot]) into orthogonal
 * [ShareTargetFacts] and unified [ShareDecision]s.
 *
 * Key invariants:
 * - Strictly ignores `ControlState.ifw` when computing hide/restore eligibility (Share Cleaner
 *   operates exclusively on `PACKAGE_MANAGER`).
 * - Never treats `enabledInManifest == false && PM == DEFAULT` without a Blocker claim as
 *   `RESTORABLE`.
 * - Never exposes cached candidates from a locked, stopped, quiet, or unreachable profile.
 */
object ShareTargetProjector {

    fun project(snapshot: ShareUserDataSnapshot): ShareInventory {
        val profileAccess = resolveProfileAccess(
            user = snapshot.user,
            ownUser = snapshot.ownUser,
            users = snapshot.deviceUsers,
            channelState = snapshot.channelState,
            lastRefreshUnreachable = snapshot.lastRefreshUnreachable,
        )
        val writeAccess = resolveWriteAccess(profileAccess, snapshot.channelState)

        // Never surface stale/cached targets while the profile is locked, stopped, or unreachable.
        if (profileAccess != ProfileAccess.AVAILABLE) {
            return ShareInventory(
                user = snapshot.user,
                profile = profileAccess,
                writeAccess = writeAccess,
                targets = emptyList(),
            )
        }

        val candidateIds = LinkedHashSet<ComponentId>()
        for (manifest in snapshot.packageManifests.values) {
            for (activity in manifest.activities) {
                if ((activity.actionMask and ActivityActionMask.SEND_ANY) != 0L) {
                    candidateIds += activity.id
                }
            }
        }
        snapshot.probeSnapshot?.matchesByComponent?.keys?.let(candidateIds::addAll)

        val targets = candidateIds
            .sortedWith(compareBy({ it.packageName }, { it.className }))
            .map { id ->
                projectCandidate(id, snapshot, profileAccess, writeAccess)
            }

        return ShareInventory(
            user = snapshot.user,
            profile = profileAccess,
            writeAccess = writeAccess,
            targets = targets,
        )
    }

    /** Pure decision function over orthogonal [ShareTargetFacts]. */
    fun decide(facts: ShareTargetFacts): ShareDecision {
        // 1. Profile availability gate.
        if (facts.profile != ProfileAccess.AVAILABLE) {
            return ShareDecision(
                scope = InventoryScope.EXCLUDED,
                actions = emptySet(),
                restrictions = setOf(ShareRestriction.PROFILE_UNAVAILABLE),
            )
        }

        // 2. Confirmed uninstalled or removed component gate.
        if (facts.app.installed == Fact.NO) {
            return ShareDecision(
                scope = InventoryScope.EXCLUDED,
                actions = emptySet(),
                restrictions = setOf(ShareRestriction.APP_UNAVAILABLE),
            )
        }
        val resolutionStatus = facts.resolutionStatus
        if (
            facts.coverage == DeclarationCoverage.COMPLETE &&
            facts.declaration == null &&
            resolutionStatus != ResolutionStatus.MATCHED
        ) {
            return ShareDecision(
                scope = InventoryScope.EXCLUDED,
                actions = emptySet(),
                restrictions = setOf(ShareRestriction.UNVERIFIED_DECLARATION),
            )
        }

        // 3. PM-layer state decision (deliberately independent of facts.control.ifw).
        return when (facts.pmAvailability) {
            PmAvailability.DISABLED_OVERRIDE -> decideDisabledOverride(facts)
            PmAvailability.DISABLED_BY_MANIFEST -> decideDisabledByManifest(facts)
            PmAvailability.UNKNOWN -> decideUnknownPm(facts, resolutionStatus)
            PmAvailability.ENABLED -> decideEnabledPm(facts, resolutionStatus)
        }
    }

    private fun decideDisabledOverride(facts: ShareTargetFacts): ShareDecision {
        val restrictions = LinkedHashSet<ShareRestriction>()
        val actions = LinkedHashSet<ShareAction>()

        when (val ownership = facts.ownership) {
            is PmOwnership.Confirmed -> {
                if (facts.app.isExplicitlyUnavailable) {
                    restrictions += ShareRestriction.APP_UNAVAILABLE
                }
                if (facts.assessment.writeAccess != WriteAccess.ALLOWED) {
                    restrictions += ShareRestriction.NO_WRITE_ACCESS
                }
                if (
                    facts.coverage != DeclarationCoverage.COMPLETE ||
                    facts.declaration == null ||
                    facts.assessment.impact == ShareImpact.UNVERIFIED
                ) {
                    restrictions += ShareRestriction.UNVERIFIED_DECLARATION
                }
                if (ownership.previous != PmSetting.DEFAULT && ownership.previous != PmSetting.ENABLED) {
                    restrictions += ShareRestriction.LEGACY_CLAIM_NO_PREVIOUS
                }
                // Share Cleaner only restores components that still declare a share filter;
                // manifest-disabled targets explicitly re-enabled previously also cannot be protected.
                val declaration = facts.declaration
                if (
                    declaration != null &&
                    (
                        !ShareImpactAnalyzer.declaresShareFilter(declaration) ||
                            (
                                ownership.previous == PmSetting.ENABLED &&
                                    !declaration.enabledInManifest &&
                                    facts.assessment.impact == ShareImpact.PROTECTED
                                )
                        )
                ) {
                    restrictions += ShareRestriction.RESTORE_REQUIRES_REVERIFICATION
                }
                if (restrictions.isEmpty()) {
                    actions += ShareAction.RESTORE_EXACT
                }
                return ShareDecision(
                    scope = InventoryScope.RESTORABLE,
                    actions = actions,
                    restrictions = restrictions,
                )
            }

            PmOwnership.Legacy -> {
                restrictions += ShareRestriction.LEGACY_CLAIM_NO_PREVIOUS
                if (facts.app.isExplicitlyUnavailable) restrictions += ShareRestriction.APP_UNAVAILABLE
                return ShareDecision(InventoryScope.RESTORABLE, emptySet(), restrictions)
            }

            PmOwnership.Unconfirmed,
            PmOwnership.Unknown,
            -> {
                restrictions += ShareRestriction.UNCONFIRMED_CLAIM
                if (facts.app.isExplicitlyUnavailable) restrictions += ShareRestriction.APP_UNAVAILABLE
                return ShareDecision(InventoryScope.RESTORABLE, emptySet(), restrictions)
            }

            PmOwnership.Stale -> return ShareDecision(
                scope = InventoryScope.DIAGNOSTIC,
                actions = emptySet(),
                restrictions = setOf(ShareRestriction.STALE_CLAIM),
            )

            PmOwnership.None -> return ShareDecision(
                scope = InventoryScope.DIAGNOSTIC,
                actions = emptySet(),
                restrictions = setOf(ShareRestriction.NO_BLOCKER_CLAIM),
            )
        }
    }

    private fun decideDisabledByManifest(facts: ShareTargetFacts): ShareDecision {
        val restriction = if (facts.ownership is PmOwnership.Stale) {
            ShareRestriction.STALE_CLAIM
        } else {
            ShareRestriction.NO_BLOCKER_CLAIM
        }
        return ShareDecision(
            scope = InventoryScope.DIAGNOSTIC,
            actions = emptySet(),
            restrictions = setOf(restriction),
        )
    }

    private fun decideUnknownPm(
        facts: ShareTargetFacts,
        resolutionStatus: ResolutionStatus,
    ): ShareDecision {
        if (facts.app.isExplicitlyUnavailable) {
            return ShareDecision(
                scope = InventoryScope.EXCLUDED,
                actions = emptySet(),
                restrictions = setOf(ShareRestriction.APP_UNAVAILABLE),
            )
        }
        val scope = if (resolutionStatus == ResolutionStatus.MATCHED) {
            InventoryScope.CURRENT
        } else {
            InventoryScope.DIAGNOSTIC
        }
        return ShareDecision(
            scope = scope,
            actions = emptySet(),
            restrictions = setOf(ShareRestriction.PM_STATE_UNKNOWN),
        )
    }

    private fun decideEnabledPm(
        facts: ShareTargetFacts,
        resolutionStatus: ResolutionStatus,
    ): ShareDecision {
        if (facts.app.isExplicitlyUnavailable) {
            return ShareDecision(
                scope = InventoryScope.EXCLUDED,
                actions = emptySet(),
                restrictions = setOf(ShareRestriction.APP_UNAVAILABLE),
            )
        }
        if (resolutionStatus != ResolutionStatus.MATCHED) {
            return ShareDecision(
                scope = InventoryScope.DIAGNOSTIC,
                actions = emptySet(),
                restrictions = setOf(ShareRestriction.NOT_MATCHED_IN_PROBES),
            )
        }

        val restrictions = LinkedHashSet<ShareRestriction>()
        val actions = LinkedHashSet<ShareAction>()
        if (facts.assessment.writeAccess != WriteAccess.ALLOWED) {
            restrictions += ShareRestriction.NO_WRITE_ACCESS
        }
        when (facts.assessment.impact) {
            ShareImpact.PROTECTED -> restrictions += ShareRestriction.PROTECTED_TARGET

            ShareImpact.UNVERIFIED -> restrictions += ShareRestriction.UNVERIFIED_DECLARATION

            ShareImpact.DEDICATED -> if (restrictions.isEmpty()) {
                actions += ShareAction.HIDE
            }

            ShareImpact.SHARED -> if (restrictions.isEmpty()) {
                actions += ShareAction.HIDE_WITH_SHARED_IMPACT
            }
        }
        return ShareDecision(
            scope = InventoryScope.CURRENT,
            actions = actions,
            restrictions = restrictions,
        )
    }

    private fun projectCandidate(
        id: ComponentId,
        snapshot: ShareUserDataSnapshot,
        profileAccess: ProfileAccess,
        writeAccess: WriteAccess,
    ): ShareTarget {
        val pkg = id.packageName
        val app = snapshot.installedApps[pkg]
        val manifest = snapshot.packageManifests[pkg]
        val scan = manifest?.scan
        val packageActivities = manifest?.activities.orEmpty()
        val declaration = packageActivities.find { it.id == id }

        val coverage = when {
            scan == null -> DeclarationCoverage.UNAVAILABLE

            declaration == null -> scan.coverage

            scan.coverage == DeclarationCoverage.UNAVAILABLE -> DeclarationCoverage.UNAVAILABLE

            scan.coverage == DeclarationCoverage.PARTIAL || declaration.coverage == DeclarationCoverage.PARTIAL ->
                DeclarationCoverage.PARTIAL

            else -> DeclarationCoverage.COMPLETE
        }

        val appAvailability = AppAvailability(
            installed = if (app != null) Fact.YES else Fact.NO,
            enabled = when {
                app == null -> Fact.UNKNOWN
                app.enabled -> Fact.YES
                else -> Fact.NO
            },
            suspended = when {
                app == null -> Fact.UNKNOWN
                app.isSuspended -> Fact.YES
                else -> Fact.NO
            },
            hidden = Fact.UNKNOWN,
        )

        val control = snapshot.componentStatuses[id]?.state
            ?: ControlState(PmSetting.UNKNOWN, IfwBlock.UNKNOWN)

        val ownership = resolveOwnership(
            id = id,
            snapshot = snapshot,
        )

        val probeHit = snapshot.probeSnapshot?.matchesByComponent?.get(id)
        val resolution = snapshot.probeSnapshot?.let { probe ->
            val probeRev = probe.packageRevisions[pkg]
            val isStale = app != null && (
                probeRev == null ||
                    probeRev.versionCode != app.versionCode ||
                    probeRev.lastUpdateTime != app.lastUpdateTime
                )
            ResolutionEvidence(
                matched = probeHit?.matchedProbes.orEmpty(),
                attempted = probe.attempted,
                failed = probe.failed,
                queriedAt = probe.queriedAt,
                context = probe.context,
                isStale = isStale,
            )
        }

        val assessment = ShareImpactAnalyzer.analyze(
            id = id,
            declaration = declaration,
            coverage = coverage,
            packageActivities = packageActivities,
            isSystemApp = app?.isSystem == true,
            selfPackageName = snapshot.selfPackageName,
            writeAccess = writeAccess,
        )

        val facts = ShareTargetFacts(
            key = ComponentKey(id, snapshot.user),
            declaration = declaration,
            coverage = coverage,
            profile = profileAccess,
            app = appAvailability,
            control = control,
            ownership = ownership,
            resolution = resolution,
            assessment = assessment,
        )
        val decision = decide(facts)

        return ShareTarget(
            facts = facts,
            decision = decision,
            label = probeHit?.match?.nonLocalizedLabel,
            appLabel = app?.label,
            versionCode = app?.versionCode ?: scan?.versionCode,
            lastUpdateTime = app?.lastUpdateTime ?: scan?.lastUpdateTime,
            apkSetStamp = scan?.apkSetStamp,
        )
    }

    private fun resolveOwnership(
        id: ComponentId,
        snapshot: ShareUserDataSnapshot,
    ): PmOwnership {
        val record = snapshot.pmBlockRecords[id] ?: return PmOwnership.None
        if (!record.isConfirmedOrLegacy) return PmOwnership.Unconfirmed
        val previous = record.previousSetting ?: return PmOwnership.Legacy
        val token = record.confirmedToken ?: return PmOwnership.Unconfirmed
        val recordedStamp = record.installationStamp ?: return PmOwnership.Unknown
        val liveStamp = snapshot.installationStamps[id.packageName] ?: return PmOwnership.Unknown
        return if (recordedStamp == liveStamp) {
            PmOwnership.Confirmed(previous = previous, token = token)
        } else {
            PmOwnership.Stale
        }
    }

    internal fun resolveWriteAccess(
        profileAccess: ProfileAccess,
        channelState: ChannelState,
    ): WriteAccess {
        if (profileAccess != ProfileAccess.AVAILABLE) return WriteAccess.PROFILE_UNAVAILABLE
        return when (channelState) {
            is ChannelState.Ready -> when (channelState.identity) {
                PrivilegedIdentity.ROOT,
                PrivilegedIdentity.SYSTEM,
                -> WriteAccess.ALLOWED

                PrivilegedIdentity.SHELL -> WriteAccess.SHELL_ONLY_LIMITED
            }

            is ChannelState.Unavailable -> if (channelState.reason == UnavailableReason.NOT_CHECKED) {
                WriteAccess.UNKNOWN
            } else {
                WriteAccess.NO_PRIVILEGE
            }
        }
    }
}
