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

import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.share.PmOwnership
import com.merxury.blocker.core.model.share.ShareAction
import com.merxury.blocker.core.model.share.ShareChangePlan
import com.merxury.blocker.core.model.share.ShareHideItem
import com.merxury.blocker.core.model.share.ShareImpact
import com.merxury.blocker.core.model.share.SharePlanRejection
import com.merxury.blocker.core.model.share.SharePlanRejectionReason
import com.merxury.blocker.core.model.share.ShareRestoreItem
import com.merxury.blocker.core.model.share.ShareTarget

/**
 * Pure domain planner that validates requested share hide/restore targets against their projected
 * decisions, package revision metadata, expected live PM setting, and Blocker claim identity.
 */
object ShareChangePlanner {

    /**
     * Builds a PM-only hide plan for [targets] in [user].
     *
     * Batch calls (`isBatch == true` or `targets.size > 1`) strictly forbid
     * [ShareAction.HIDE_WITH_SHARED_IMPACT]; single-target calls may opt into shared-impact hides
     * only by explicitly passing `allowSharedImpact = true`.
     */
    fun planHide(
        user: UserId,
        targets: List<ShareTarget>,
        allowSharedImpact: Boolean = false,
        isBatch: Boolean = targets.size > 1,
    ): ShareChangePlan {
        val hides = mutableListOf<ShareHideItem>()
        val rejected = mutableListOf<SharePlanRejection>()
        val seen = LinkedHashSet<ComponentKey>()
        val effectiveBatch = isBatch || targets.size > 1

        for (target in targets) {
            val key = target.facts.key
            if (key.userId != user) {
                rejected += SharePlanRejection(key, SharePlanRejectionReason.WRONG_USER)
                continue
            }
            if (!seen.add(key)) {
                rejected += SharePlanRejection(key, SharePlanRejectionReason.DUPLICATE_TARGET)
                continue
            }
            val actions = target.decision.actions
            val allowed = when {
                ShareAction.HIDE in actions -> true

                ShareAction.HIDE_WITH_SHARED_IMPACT in actions -> {
                    if (effectiveBatch) {
                        rejected += SharePlanRejection(
                            key,
                            SharePlanRejectionReason.SHARED_IMPACT_FORBIDDEN_IN_BATCH,
                        )
                        continue
                    }
                    allowSharedImpact
                }

                else -> false
            }
            if (!allowed) {
                rejected += SharePlanRejection(key, SharePlanRejectionReason.ACTION_NOT_ALLOWED)
                continue
            }

            val expectedPm = target.facts.control.pm
            if (expectedPm != PmSetting.DEFAULT && expectedPm != PmSetting.ENABLED) {
                rejected += SharePlanRejection(key, SharePlanRejectionReason.INVALID_EXPECTED_PM)
                continue
            }

            val declaration = target.facts.declaration
            val versionCode = target.versionCode
            val lastUpdateTime = target.lastUpdateTime
            val apkSetStamp = target.apkSetStamp
            if (declaration == null || versionCode == null || lastUpdateTime == null || apkSetStamp == null) {
                rejected += SharePlanRejection(key, SharePlanRejectionReason.MISSING_REVISION_EVIDENCE)
                continue
            }

            hides += ShareHideItem(
                key = key,
                expectedPm = expectedPm,
                versionCode = versionCode,
                lastUpdateTime = lastUpdateTime,
                apkSetStamp = apkSetStamp,
                exported = declaration.exported,
                enabledInManifest = declaration.enabledInManifest,
                isSharedImpact = target.facts.assessment.impact == ShareImpact.SHARED,
            )
        }

        return ShareChangePlan(user = user, hides = hides, rejected = rejected)
    }

    /**
     * Builds a PM-only exact restore plan for [targets] in [user], restoring each component back
     * to its confirmed prior PM setting (`DEFAULT` or `ENABLED`).
     */
    fun planRestore(
        user: UserId,
        targets: List<ShareTarget>,
    ): ShareChangePlan {
        val restores = mutableListOf<ShareRestoreItem>()
        val rejected = mutableListOf<SharePlanRejection>()
        val seen = LinkedHashSet<ComponentKey>()

        for (target in targets) {
            val key = target.facts.key
            if (key.userId != user) {
                rejected += SharePlanRejection(key, SharePlanRejectionReason.WRONG_USER)
                continue
            }
            if (!seen.add(key)) {
                rejected += SharePlanRejection(key, SharePlanRejectionReason.DUPLICATE_TARGET)
                continue
            }
            if (ShareAction.RESTORE_EXACT !in target.decision.actions) {
                rejected += SharePlanRejection(key, SharePlanRejectionReason.ACTION_NOT_ALLOWED)
                continue
            }
            if (target.facts.control.pm != PmSetting.DISABLED) {
                rejected += SharePlanRejection(key, SharePlanRejectionReason.INVALID_EXPECTED_PM)
                continue
            }
            val ownership = target.facts.ownership as? PmOwnership.Confirmed
            if (
                ownership == null ||
                (ownership.previous != PmSetting.DEFAULT && ownership.previous != PmSetting.ENABLED)
            ) {
                rejected += SharePlanRejection(key, SharePlanRejectionReason.MISSING_CONFIRMED_CLAIM)
                continue
            }

            val declaration = target.facts.declaration
            val versionCode = target.versionCode
            val lastUpdateTime = target.lastUpdateTime
            val apkSetStamp = target.apkSetStamp
            if (declaration == null || versionCode == null || lastUpdateTime == null || apkSetStamp == null) {
                rejected += SharePlanRejection(key, SharePlanRejectionReason.MISSING_REVISION_EVIDENCE)
                continue
            }

            restores += ShareRestoreItem(
                key = key,
                restoreTo = ownership.previous,
                expectedClaimToken = ownership.token,
                versionCode = versionCode,
                lastUpdateTime = lastUpdateTime,
                apkSetStamp = apkSetStamp,
                exported = declaration.exported,
                enabledInManifest = declaration.enabledInManifest,
            )
        }

        return ShareChangePlan(user = user, restores = restores, rejected = rejected)
    }
}
