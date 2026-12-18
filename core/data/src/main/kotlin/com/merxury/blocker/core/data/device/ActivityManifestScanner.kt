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

package com.merxury.blocker.core.data.device

import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.manifest.ActivityActionMask
import com.merxury.blocker.core.model.manifest.ActivityCategoryMask
import com.merxury.blocker.core.model.manifest.ActivityFilterSummary
import com.merxury.blocker.core.model.manifest.ActivityIntentSummary
import com.merxury.blocker.core.model.manifest.ActivityManifestScan
import com.merxury.blocker.core.model.manifest.AndroidManifest
import com.merxury.blocker.core.model.manifest.DeclarationCoverage
import com.merxury.blocker.core.model.manifest.ManifestActivity
import com.merxury.blocker.core.model.manifest.ManifestActivityAlias
import com.merxury.blocker.core.model.manifest.ManifestIntentFilter
import com.merxury.blocker.core.model.manifest.ManifestMetaData
import com.merxury.blocker.core.model.manifest.PackageActivityManifest
import com.merxury.blocker.core.model.system.InstalledApkSet
import com.merxury.blocker.core.model.system.InstalledApkSplit
import com.merxury.blocker.core.model.system.PlatformActivityDeclaration
import com.merxury.blocker.core.utils.ManifestParser
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException

/** Result of scanning one package's base and split APK manifests. */
internal data class ActivityManifestScanOutcome(
    val manifest: PackageActivityManifest,
    val anyMissingFile: Boolean = false,
)

/**
 * Scans an app's base APK and required split APKs, reconciles parsed `<activity>` and
 * `<activity-alias>` declarations bi-directionally against PackageManager's `GET_ACTIVITIES`, and
 * produces compact [ActivityIntentSummary] records with explicit [DeclarationCoverage].
 */
internal class ActivityManifestScanner(
    private val parseApk: suspend (apkFile: File, extraAssetPaths: List<File>) -> Result<AndroidManifest> =
        { file, extras -> ManifestParser.parseManifestDeclarations(file, extras) },
) {
    suspend fun scan(
        apkSet: InstalledApkSet,
        pmActivities: List<PlatformActivityDeclaration>?,
        parserVersion: Int,
    ): ActivityManifestScanOutcome {
        val stamp = apkSet.apkSetStamp()
        val baseRead = parseWithFallback(
            apkSet = apkSet,
            publicPath = apkSet.baseApkPath,
            fallbackPath = apkSet.baseFallbackPath,
            isBase = true,
            extraAssetPaths = emptyList(),
        )
        val baseManifest = baseRead.manifest
        val baseFile = baseRead.resolvedFile
        if (baseManifest == null || baseFile == null) {
            return ActivityManifestScanOutcome(
                manifest = PackageActivityManifest(
                    scan = ActivityManifestScan(
                        packageName = apkSet.packageName,
                        versionCode = apkSet.versionCode,
                        lastUpdateTime = apkSet.lastUpdateTime,
                        apkSetStamp = stamp,
                        parserVersion = parserVersion,
                        coverage = DeclarationCoverage.UNAVAILABLE,
                    ),
                    activities = emptyList(),
                ),
                anyMissingFile = baseRead.missingFile,
            )
        }

        val state = AccumulationState(apkSet.packageName)
        state.addManifest(baseManifest)

        val extraAssets = listOf(baseFile)
        val pmById = pmActivities?.associateBy { it.id }
        val parsedSplits = LinkedHashSet<InstalledApkSplit>()
        var splitParseFailed = false
        var splitMissingFile = false

        val wantedSplitNames = pmActivities?.mapNotNull { it.splitName }?.toSet().orEmpty()
        val installedSplitNames = apkSet.splits.mapNotNull { it.name }.toSet()
        val unresolvedSplitNames = wantedSplitNames - installedSplitNames

        // Round 1: parse only the splits PackageManager reports activities in, or all splits when
        // PM declarations are unavailable.
        val round1Splits = if (pmById != null) {
            apkSet.splits.filter { it.name != null && it.name in wantedSplitNames }
        } else {
            apkSet.splits
        }
        for (split in round1Splits) {
            parsedSplits += split
            val read = parseSplitInto(apkSet, split, extraAssets, state)
            if (read.manifest == null) {
                splitParseFailed = true
                if (read.missingFile) splitMissingFile = true
            }
        }

        // Round 2: expand to all remaining splits if PM reports any activity not yet found,
        // names a split that did not match installed split names, or has unnamed splits while
        // split-hosted activities are reported.
        val needsRound2 = pmById != null && (
            (pmById.keys - state.allParsedIds()).isNotEmpty() ||
                unresolvedSplitNames.isNotEmpty() ||
                (wantedSplitNames.isNotEmpty() && apkSet.splits.any { it.name == null })
            )
        if (needsRound2) {
            for (split in apkSet.splits) {
                if (split in parsedSplits) continue
                parsedSplits += split
                val read = parseSplitInto(apkSet, split, extraAssets, state)
                if (read.manifest == null) {
                    splitParseFailed = true
                    if (read.missingFile) splitMissingFile = true
                }
            }
        }

        val hasUnresolvedPmSplit = unresolvedSplitNames.isNotEmpty() && apkSet.splits.none { it.name == null }
        val missingFromParsed = if (pmById != null) pmById.keys - state.allParsedIds() else emptySet()
        val extraInParsed = if (pmById != null) state.allParsedIds() - pmById.keys else emptySet()
        val pmShapeMismatch = pmById != null && hasPmShapeMismatch(state, pmById)
        val hasDanglingAlias = hasDanglingAliasEdge(state)

        val packageCoverage = if (
            pmById != null &&
            !splitParseFailed &&
            !hasUnresolvedPmSplit &&
            missingFromParsed.isEmpty() &&
            extraInParsed.isEmpty() &&
            !state.hasMalformedDeclaration &&
            !pmShapeMismatch &&
            !hasDanglingAlias
        ) {
            DeclarationCoverage.COMPLETE
        } else {
            DeclarationCoverage.PARTIAL
        }

        val summaries = buildSummaries(state, pmById, packageCoverage)
        val scan = ActivityManifestScan(
            packageName = apkSet.packageName,
            versionCode = apkSet.versionCode,
            lastUpdateTime = apkSet.lastUpdateTime,
            apkSetStamp = stamp,
            parserVersion = parserVersion,
            coverage = packageCoverage,
        )
        return ActivityManifestScanOutcome(
            manifest = PackageActivityManifest(scan = scan, activities = summaries),
            anyMissingFile = splitMissingFile,
        )
    }

    private fun hasPmShapeMismatch(
        state: AccumulationState,
        pmById: Map<ComponentId, PlatformActivityDeclaration>,
    ): Boolean {
        for ((id, alias) in state.aliasesById) {
            val pm = pmById[id] ?: return true
            if (!pm.isAlias || pm.targetActivity != alias.targetActivity) return true
        }
        for (id in state.activitiesById.keys) {
            val pm = pmById[id] ?: return true
            if (pm.isAlias) return true
        }
        for (pm in pmById.values) {
            val target = pm.targetActivity ?: continue
            if (target !in state.activitiesById) return true
        }
        return false
    }

    private fun hasDanglingAliasEdge(state: AccumulationState): Boolean = state.aliasesById.values.any { it.targetActivity !in state.activitiesById }

    private suspend fun parseSplitInto(
        apkSet: InstalledApkSet,
        split: InstalledApkSplit,
        extraAssetPaths: List<File>,
        state: AccumulationState,
    ): ApkReadResult {
        val read = parseWithFallback(
            apkSet = apkSet,
            publicPath = split.publicPath,
            fallbackPath = split.fallbackPath,
            isBase = false,
            extraAssetPaths = extraAssetPaths,
        )
        read.manifest?.let(state::addManifest)
        return read
    }

    private suspend fun parseWithFallback(
        apkSet: InstalledApkSet,
        publicPath: String,
        fallbackPath: String?,
        isBase: Boolean,
        extraAssetPaths: List<File>,
    ): ApkReadResult {
        val first = parseSingleApk(apkSet, publicPath, isBase, extraAssetPaths)
        if (first.manifest != null) return first
        if (fallbackPath != null && fallbackPath != publicPath) {
            val second = parseSingleApk(apkSet, fallbackPath, isBase, extraAssetPaths)
            if (second.manifest != null) return second
            return ApkReadResult(
                manifest = null,
                resolvedFile = null,
                missingFile = first.missingFile || second.missingFile,
            )
        }
        return first
    }

    private suspend fun parseSingleApk(
        apkSet: InstalledApkSet,
        path: String,
        isBase: Boolean,
        extraAssetPaths: List<File>,
    ): ApkReadResult {
        val file = File(path)
        val result = parseApk(file, extraAssetPaths)
        val manifest = result.getOrNull()
        if (manifest != null) {
            if (manifest.packageName != apkSet.packageName) {
                Timber.w(
                    "Manifest package mismatch for %s at %s: got %s",
                    apkSet.packageName,
                    path,
                    manifest.packageName,
                )
                return ApkReadResult(manifest = null, resolvedFile = null, missingFile = false)
            }
            val parsedVersion = manifest.longVersionCode
            val versionMismatch = if (isBase) {
                parsedVersion == null || parsedVersion != apkSet.versionCode
            } else {
                parsedVersion != null && parsedVersion != apkSet.versionCode
            }
            if (versionMismatch) {
                Timber.w(
                    "Manifest version skew for %s at %s: expected %d, got %s",
                    apkSet.packageName,
                    path,
                    apkSet.versionCode,
                    parsedVersion,
                )
                return ApkReadResult(manifest = null, resolvedFile = null, missingFile = false)
            }
            return ApkReadResult(manifest = manifest, resolvedFile = file, missingFile = false)
        }
        val error = result.exceptionOrNull()
        val missing = error is FileNotFoundException
        return ApkReadResult(manifest = null, resolvedFile = null, missingFile = missing)
    }

    private fun buildSummaries(
        state: AccumulationState,
        pmById: Map<ComponentId, PlatformActivityDeclaration>?,
        packageCoverage: DeclarationCoverage,
    ): List<ActivityIntentSummary> {
        val aliasTargets = buildSet {
            state.aliasesById.values.forEach { add(it.targetActivity) }
            pmById?.values?.forEach { it.targetActivity?.let(::add) }
        }
        val summaries = mutableListOf<ActivityIntentSummary>()

        // Concrete activities
        for ((id, activity) in state.activitiesById) {
            if (id in state.aliasesById && pmById?.get(id)?.isAlias == true) continue
            val hasShortcut = activity.metaData.any { it.name == META_SHORTCUTS }
            val hasChooser = activity.metaData.any { it.name == META_CHOOSER_TARGET_SERVICE }
            val shouldIndex = activity.intentFilters.isNotEmpty() ||
                id in aliasTargets ||
                hasShortcut ||
                hasChooser
            if (!shouldIndex) continue

            val pm = pmById?.get(id)
            summaries += toSummary(
                id = id,
                targetActivity = null,
                exported = pm?.exported ?: activity.exported,
                enabledInManifest = pm?.enabledInManifest ?: activity.enabled,
                permission = if (pm != null) pm.permission else activity.permission,
                rawFilters = activity.intentFilters,
                hasShortcutMetadata = hasShortcut,
                hasChooserTargetService = hasChooser,
                packageCoverage = packageCoverage,
            )
        }

        // Activity aliases (always indexed so the full directional alias graph is preserved)
        for ((id, alias) in state.aliasesById) {
            if (id in state.activitiesById && pmById?.get(id)?.isAlias != true) continue
            val hasShortcut = alias.metaData.any { it.name == META_SHORTCUTS }
            val hasChooser = alias.metaData.any { it.name == META_CHOOSER_TARGET_SERVICE }
            val pm = pmById?.get(id)
            val resolvedTarget = pm?.targetActivity ?: alias.targetActivity

            summaries += toSummary(
                id = id,
                targetActivity = resolvedTarget,
                exported = pm?.exported ?: alias.exported,
                enabledInManifest = pm?.enabledInManifest ?: alias.enabled,
                permission = if (pm != null) pm.permission else alias.permission,
                rawFilters = alias.intentFilters,
                hasShortcutMetadata = hasShortcut,
                hasChooserTargetService = hasChooser,
                packageCoverage = packageCoverage,
            )
        }

        return summaries.sortedBy { it.id.className }
    }

    private fun toSummary(
        id: ComponentId,
        targetActivity: ComponentId?,
        exported: Boolean,
        enabledInManifest: Boolean,
        permission: String?,
        rawFilters: List<ManifestIntentFilter>,
        hasShortcutMetadata: Boolean,
        hasChooserTargetService: Boolean,
        packageCoverage: DeclarationCoverage,
    ): ActivityIntentSummary {
        val filters = rawFilters.map(::toFilterSummary)
        val allActions = filters.flatMap { it.actions }
        val allCategories = filters.flatMap { it.categories }
        val entryCoverage = when {
            packageCoverage != DeclarationCoverage.COMPLETE -> packageCoverage
            filters.any { it.hasUnsupportedAttributes } -> DeclarationCoverage.PARTIAL
            else -> DeclarationCoverage.COMPLETE
        }
        return ActivityIntentSummary(
            id = id,
            targetActivity = targetActivity,
            exported = exported,
            enabledInManifest = enabledInManifest,
            permission = permission?.takeIf { it.isNotBlank() },
            actionMask = ActivityActionMask.fromActions(allActions),
            categoryMask = ActivityCategoryMask.fromCategories(allCategories),
            filters = filters,
            hasShortcutMetadata = hasShortcutMetadata,
            hasChooserTargetService = hasChooserTargetService,
            coverage = entryCoverage,
        )
    }

    private fun toFilterSummary(filter: ManifestIntentFilter): ActivityFilterSummary {
        val hasUnsupported = filter.hasUnsupportedAttributes || filter.data.any { it.hasUnsupportedAttributes }
        val hasUriConstraints = filter.data.any { data ->
            !data.host.isNullOrBlank() ||
                !data.port.isNullOrBlank() ||
                !data.path.isNullOrBlank() ||
                !data.pathPrefix.isNullOrBlank() ||
                !data.pathPattern.isNullOrBlank() ||
                !data.pathSuffix.isNullOrBlank() ||
                !data.pathAdvancedPattern.isNullOrBlank() ||
                data.hasUnsupportedAttributes
        }
        return ActivityFilterSummary(
            actions = filter.actions.filterTo(LinkedHashSet()) { it.isNotBlank() },
            categories = filter.categories.filterTo(LinkedHashSet()) { it.isNotBlank() },
            mimeTypes = filter.data.mapNotNullTo(LinkedHashSet()) { it.mimeType?.takeIf(String::isNotBlank) },
            schemes = filter.data.mapNotNullTo(LinkedHashSet()) { it.scheme?.takeIf(String::isNotBlank) },
            hasMimeGroup = filter.data.any { !it.mimeGroup.isNullOrBlank() },
            hasUriConstraints = hasUriConstraints,
            autoVerify = filter.autoVerify,
            hasUnsupportedAttributes = hasUnsupported,
        )
    }

    private class AccumulationState(private val packageName: String) {
        val activitiesById = LinkedHashMap<ComponentId, ParsedActivity>()
        val aliasesById = LinkedHashMap<ComponentId, ParsedAlias>()
        var hasMalformedDeclaration = false

        fun addManifest(manifest: AndroidManifest) {
            for (activity in manifest.application.activities) {
                addActivity(activity)
            }
            for (alias in manifest.application.activityAliases) {
                addAlias(alias)
            }
        }

        fun allParsedIds(): Set<ComponentId> = activitiesById.keys + aliasesById.keys

        private fun addActivity(raw: ManifestActivity) {
            if (raw.hasUnresolvedMetaData) {
                hasMalformedDeclaration = true
            }
            val id = ComponentId.resolve(packageName, raw.name)
            if (id == null) {
                hasMalformedDeclaration = true
                return
            }
            if (id in aliasesById) {
                hasMalformedDeclaration = true
            }
            val existing = activitiesById[id]
            if (existing == null) {
                activitiesById[id] = ParsedActivity(
                    exported = raw.exported,
                    enabled = raw.enabled,
                    permission = raw.permission,
                    intentFilters = raw.intentFilters.toMutableList(),
                    metaData = raw.metaData.toMutableList(),
                )
            } else {
                // Duplicate concrete activity declaration is malformed; keep merged data for diagnostics.
                hasMalformedDeclaration = true
                existing.exported = existing.exported || raw.exported
                existing.enabled = existing.enabled && raw.enabled
                existing.permission = existing.permission ?: raw.permission
                existing.intentFilters += raw.intentFilters
                existing.metaData += raw.metaData
            }
        }

        private fun addAlias(raw: ManifestActivityAlias) {
            if (raw.hasUnresolvedMetaData) {
                hasMalformedDeclaration = true
            }
            val id = ComponentId.resolve(packageName, raw.name)
            val target = ComponentId.resolve(packageName, raw.targetActivity)
            if (id == null || target == null) {
                hasMalformedDeclaration = true
                return
            }
            if (id in activitiesById) {
                hasMalformedDeclaration = true
            }
            val existing = aliasesById[id]
            if (existing == null) {
                aliasesById[id] = ParsedAlias(
                    targetActivity = target,
                    exported = raw.exported,
                    enabled = raw.enabled,
                    permission = raw.permission,
                    intentFilters = raw.intentFilters.toMutableList(),
                    metaData = raw.metaData.toMutableList(),
                )
            } else {
                // Duplicate activity-alias declaration is malformed; keep merged data for diagnostics.
                hasMalformedDeclaration = true
                existing.exported = existing.exported || raw.exported
                existing.enabled = existing.enabled && raw.enabled
                existing.permission = existing.permission ?: raw.permission
                existing.intentFilters += raw.intentFilters
                existing.metaData += raw.metaData
            }
        }
    }

    private class ParsedActivity(
        var exported: Boolean,
        var enabled: Boolean,
        var permission: String?,
        val intentFilters: MutableList<ManifestIntentFilter>,
        val metaData: MutableList<ManifestMetaData>,
    )

    private class ParsedAlias(
        val targetActivity: ComponentId,
        var exported: Boolean,
        var enabled: Boolean,
        var permission: String?,
        val intentFilters: MutableList<ManifestIntentFilter>,
        val metaData: MutableList<ManifestMetaData>,
    )

    private data class ApkReadResult(
        val manifest: AndroidManifest?,
        val resolvedFile: File?,
        val missingFile: Boolean,
    )

    companion object {
        const val META_SHORTCUTS = "android.app.shortcuts"
        const val META_CHOOSER_TARGET_SERVICE = "android.service.chooser.chooser_target_service"
    }
}
