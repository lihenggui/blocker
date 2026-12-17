/*
 * Copyright 2025 Blocker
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

package com.merxury.blocker.core.utils

import android.content.res.Resources
import com.merxury.blocker.core.model.manifest.AndroidManifest
import com.merxury.blocker.core.model.manifest.IntentFilterData
import com.merxury.blocker.core.model.manifest.ManifestActivity
import com.merxury.blocker.core.model.manifest.ManifestActivityAlias
import com.merxury.blocker.core.model.manifest.ManifestApplication
import com.merxury.blocker.core.model.manifest.ManifestIntentFilter
import com.merxury.blocker.core.model.manifest.ManifestMetaData
import com.merxury.blocker.core.model.manifest.ManifestPermission
import com.merxury.blocker.core.model.manifest.ManifestProvider
import com.merxury.blocker.core.model.manifest.ManifestReceiver
import com.merxury.blocker.core.model.manifest.ManifestService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import timber.log.Timber
import java.io.File
import java.io.IOException

/**
 * Parser for AndroidManifest.xml files that creates a complete object-oriented representation.
 *
 * This parser performs a single-pass traversal of the manifest XML to build a complete
 * [AndroidManifest] object containing all components with their intent filters, permissions,
 * and metadata.
 */
object ManifestParser {

    private val KNOWN_FILTER_ATTRIBUTES = setOf(
        "label",
        "icon",
        "logo",
        "roundIcon",
        "banner",
        "priority",
        "order",
        "autoVerify",
    )

    private val KNOWN_NAME_ONLY_ATTRIBUTES = setOf("name")

    private val KNOWN_DATA_ATTRIBUTES = setOf(
        "scheme",
        "host",
        "port",
        "path",
        "pathPrefix",
        "pathPattern",
        "pathSuffix",
        "pathAdvancedPattern",
        "mimeType",
        "mimeGroup",
    )

    private data class ComponentChildren(
        val intentFilters: List<ManifestIntentFilter>,
        val metaData: List<ManifestMetaData>,
        val hasUnresolvedMetaData: Boolean,
    )

    /**
     * Parses an APK file and returns its complete manifest representation, resolving resource
     * labels for display.
     */
    suspend fun parseManifest(
        apkFile: File,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Result<AndroidManifest> = parseApk(
        apkFile = apkFile,
        extraAssetPaths = emptyList(),
        resolveLabels = true,
        dispatcher = dispatcher,
    )

    /**
     * Parses an APK file for structural component, alias, intent-filter, and metadata declarations
     * without resolving display labels from resources.
     *
     * Pass [extraAssetPaths] (such as the base APK when parsing a split APK) so resource-backed
     * manifest attributes in split manifests resolve against the base resource table.
     */
    suspend fun parseManifestDeclarations(
        apkFile: File,
        extraAssetPaths: List<File> = emptyList(),
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Result<AndroidManifest> = parseApk(
        apkFile = apkFile,
        extraAssetPaths = extraAssetPaths,
        resolveLabels = false,
        dispatcher = dispatcher,
    )

    private suspend fun parseApk(
        apkFile: File,
        extraAssetPaths: List<File>,
        resolveLabels: Boolean,
        dispatcher: CoroutineDispatcher,
    ): Result<AndroidManifest> = withContext(dispatcher) {
        try {
            openManifestParserContext(apkFile, extraAssetPaths).use { context ->
                Result.success(
                    parseManifestXml(
                        parser = context.parser,
                        resources = context.resources,
                        resolveLabels = resolveLabels,
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: XmlPullParserException) {
            Timber.e(e, "XML parsing error in manifest")
            Result.failure(e)
        } catch (e: IOException) {
            Timber.e(e, "I/O error reading manifest")
            Result.failure(e)
        } catch (e: Exception) {
            Timber.e(e, "Unexpected error parsing manifest")
            Result.failure(e)
        }
    }

    internal fun parseManifestXml(
        parser: XmlPullParser,
        resources: Resources? = null,
        resolveLabels: Boolean = true,
    ): AndroidManifest {
        var packageName = ""
        var versionCode: Int? = null
        var versionCodeMajor: Int? = null
        var versionName: String? = null
        var minSdkVersion: Int? = null
        var targetSdkVersion: Int? = null
        val usesPermissions = mutableListOf<ManifestPermission>()
        val permissions = mutableListOf<ManifestPermission>()
        var application: ManifestApplication? = null

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType != XmlPullParser.START_TAG) continue
            if (parser.name != "manifest") {
                skipXmlSubtree(parser)
                continue
            }

            packageName = parser.getAttributeValue(null, "package") ?: ""
            versionCode = getAndroidIntAttr(parser, "versionCode", resources)
            versionCodeMajor = getAndroidIntAttr(parser, "versionCodeMajor", resources)
            versionName = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "versionName")

            val manifestDepth = parser.depth
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.END_TAG && parser.depth == manifestDepth) {
                    break
                }
                if (parser.eventType != XmlPullParser.START_TAG) continue

                when (parser.name) {
                    "uses-sdk" -> {
                        minSdkVersion = getAndroidIntAttr(parser, "minSdkVersion", resources)
                        targetSdkVersion = getAndroidIntAttr(parser, "targetSdkVersion", resources)
                        skipXmlSubtree(parser)
                    }

                    "uses-permission" -> {
                        val name = resolveAndroidStringAttr(parser, "name", resources).value
                        if (name != null) {
                            usesPermissions.add(ManifestPermission(name = name))
                        }
                        skipXmlSubtree(parser)
                    }

                    "permission" -> {
                        val name = resolveAndroidStringAttr(parser, "name", resources).value
                        val protectionLevel = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "protectionLevel")
                        val description = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "description")
                        if (name != null) {
                            permissions.add(
                                ManifestPermission(
                                    name = name,
                                    protectionLevel = protectionLevel,
                                    description = description,
                                ),
                            )
                        }
                        skipXmlSubtree(parser)
                    }

                    "application" -> {
                        if (application == null) {
                            application = parseApplication(
                                parser = parser,
                                resources = resources,
                                packageName = packageName,
                                minSdkVersion = minSdkVersion,
                                targetSdkVersion = targetSdkVersion,
                                resolveLabels = resolveLabels,
                            )
                        } else {
                            skipXmlSubtree(parser)
                        }
                    }

                    else -> skipXmlSubtree(parser)
                }
            }
            break
        }

        return AndroidManifest(
            packageName = packageName,
            versionCode = versionCode,
            versionCodeMajor = versionCodeMajor,
            versionName = versionName,
            minSdkVersion = minSdkVersion,
            targetSdkVersion = targetSdkVersion,
            usesPermissions = usesPermissions,
            permissions = permissions,
            application = application ?: ManifestApplication(),
        )
    }

    private fun parseApplication(
        parser: XmlPullParser,
        resources: Resources?,
        packageName: String,
        minSdkVersion: Int?,
        targetSdkVersion: Int?,
        resolveLabels: Boolean,
    ): ManifestApplication {
        val appLabel = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "label")
        val appIcon = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "icon")
        val appTheme = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "theme")
        val debuggable = resolveAndroidBooleanAttr(parser, "debuggable", resources).value ?: false
        val allowBackup = resolveAndroidBooleanAttr(parser, "allowBackup", resources).value ?: true

        val activities = mutableListOf<ManifestActivity>()
        val activityAliases = mutableListOf<ManifestActivityAlias>()
        val services = mutableListOf<ManifestService>()
        val receivers = mutableListOf<ManifestReceiver>()
        val providers = mutableListOf<ManifestProvider>()
        val metaData = mutableListOf<ManifestMetaData>()

        val applicationDepth = parser.depth

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == applicationDepth) {
                break
            }
            if (parser.eventType != XmlPullParser.START_TAG) continue

            when (parser.name) {
                "activity" -> activities.add(
                    parseActivity(parser, resources, packageName, resolveLabels),
                )

                "activity-alias" -> activityAliases.add(
                    parseActivityAlias(parser, resources, packageName, resolveLabels),
                )

                "service" -> services.add(
                    parseService(parser, resources, packageName, resolveLabels),
                )

                "receiver" -> receivers.add(
                    parseReceiver(parser, resources, packageName, resolveLabels),
                )

                "provider" -> providers.add(
                    parseProvider(
                        parser = parser,
                        resources = resources,
                        packageName = packageName,
                        minSdkVersion = minSdkVersion,
                        targetSdkVersion = targetSdkVersion,
                        resolveLabels = resolveLabels,
                    ),
                )

                "meta-data" -> {
                    metaData.add(parseMetaData(parser, resources).first)
                    skipXmlSubtree(parser)
                }

                else -> skipXmlSubtree(parser)
            }
        }

        return ManifestApplication(
            label = maybeResolveManifestLabel(appLabel, resources, null, resolveLabels),
            icon = appIcon,
            theme = appTheme,
            debuggable = debuggable,
            allowBackup = allowBackup,
            activities = activities,
            activityAliases = activityAliases,
            services = services,
            receivers = receivers,
            providers = providers,
            metaData = metaData,
        )
    }

    private fun parseActivity(
        parser: XmlPullParser,
        resources: Resources?,
        packageName: String,
        resolveLabels: Boolean,
    ): ManifestActivity {
        val nameAttr = resolveAndroidStringAttr(parser, "name", resources)
        val name = if (nameAttr.unresolvedResource) "" else nameAttr.value.orEmpty()
        val label = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "label")
        val icon = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "icon")
        val enabled = resolveAndroidBooleanAttr(parser, "enabled", resources).value ?: true
        val exportedExplicit = resolveAndroidBooleanAttr(parser, "exported", resources).value
        val permission = resolveAndroidStringAttr(parser, "permission", resources).value
        val process = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "process")
        val launchMode = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "launchMode")
        val screenOrientation = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "screenOrientation")
        val theme = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "theme")
        val taskAffinity = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "taskAffinity")

        val children = parseComponentChildren(parser, resources, resolveLabels)
        val simpleName = resolveManifestComponentSimpleName(name, packageName)
        val hasActionFilter = children.intentFilters.any { it.actions.isNotEmpty() }

        return ManifestActivity(
            name = name,
            label = maybeResolveManifestLabel(label, resources, simpleName, resolveLabels),
            icon = icon,
            enabled = enabled,
            exported = exportedExplicit ?: hasActionFilter,
            exportedExplicit = exportedExplicit,
            permission = permission,
            process = process,
            metaData = children.metaData,
            intentFilters = children.intentFilters,
            launchMode = launchMode,
            screenOrientation = screenOrientation,
            theme = theme,
            taskAffinity = taskAffinity,
            hasUnresolvedMetaData = children.hasUnresolvedMetaData,
        )
    }

    private fun parseActivityAlias(
        parser: XmlPullParser,
        resources: Resources?,
        packageName: String,
        resolveLabels: Boolean,
    ): ManifestActivityAlias {
        val nameAttr = resolveAndroidStringAttr(parser, "name", resources)
        val targetAttr = resolveAndroidStringAttr(parser, "targetActivity", resources)
        val name = if (nameAttr.unresolvedResource) "" else nameAttr.value.orEmpty()
        val targetActivity = if (targetAttr.unresolvedResource) "" else targetAttr.value.orEmpty()
        val label = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "label")
        val icon = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "icon")
        val enabled = resolveAndroidBooleanAttr(parser, "enabled", resources).value ?: true
        val exportedExplicit = resolveAndroidBooleanAttr(parser, "exported", resources).value
        val permission = resolveAndroidStringAttr(parser, "permission", resources).value

        val children = parseComponentChildren(parser, resources, resolveLabels)
        val simpleName = resolveManifestComponentSimpleName(name, packageName)
        val hasActionFilter = children.intentFilters.any { it.actions.isNotEmpty() }

        return ManifestActivityAlias(
            name = name,
            targetActivity = targetActivity,
            label = maybeResolveManifestLabel(label, resources, simpleName, resolveLabels),
            icon = icon,
            enabled = enabled,
            exported = exportedExplicit ?: hasActionFilter,
            exportedExplicit = exportedExplicit,
            permission = permission,
            metaData = children.metaData,
            intentFilters = children.intentFilters,
            hasUnresolvedMetaData = children.hasUnresolvedMetaData,
        )
    }

    private fun parseService(
        parser: XmlPullParser,
        resources: Resources?,
        packageName: String,
        resolveLabels: Boolean,
    ): ManifestService {
        val nameAttr = resolveAndroidStringAttr(parser, "name", resources)
        val name = if (nameAttr.unresolvedResource) "" else nameAttr.value.orEmpty()
        val label = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "label")
        val icon = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "icon")
        val enabled = resolveAndroidBooleanAttr(parser, "enabled", resources).value ?: true
        val exportedExplicit = resolveAndroidBooleanAttr(parser, "exported", resources).value
        val permission = resolveAndroidStringAttr(parser, "permission", resources).value
        val process = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "process")
        val foregroundServiceType = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "foregroundServiceType")

        val children = parseComponentChildren(parser, resources, resolveLabels)
        val simpleName = resolveManifestComponentSimpleName(name, packageName)
        val hasActionFilter = children.intentFilters.any { it.actions.isNotEmpty() }

        return ManifestService(
            name = name,
            label = maybeResolveManifestLabel(label, resources, simpleName, resolveLabels),
            icon = icon,
            enabled = enabled,
            exported = exportedExplicit ?: hasActionFilter,
            exportedExplicit = exportedExplicit,
            permission = permission,
            process = process,
            metaData = children.metaData,
            intentFilters = children.intentFilters,
            foregroundServiceType = foregroundServiceType,
        )
    }

    private fun parseReceiver(
        parser: XmlPullParser,
        resources: Resources?,
        packageName: String,
        resolveLabels: Boolean,
    ): ManifestReceiver {
        val nameAttr = resolveAndroidStringAttr(parser, "name", resources)
        val name = if (nameAttr.unresolvedResource) "" else nameAttr.value.orEmpty()
        val label = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "label")
        val icon = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "icon")
        val enabled = resolveAndroidBooleanAttr(parser, "enabled", resources).value ?: true
        val exportedExplicit = resolveAndroidBooleanAttr(parser, "exported", resources).value
        val permission = resolveAndroidStringAttr(parser, "permission", resources).value
        val process = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "process")

        val children = parseComponentChildren(parser, resources, resolveLabels)
        val simpleName = resolveManifestComponentSimpleName(name, packageName)
        val hasActionFilter = children.intentFilters.any { it.actions.isNotEmpty() }

        return ManifestReceiver(
            name = name,
            label = maybeResolveManifestLabel(label, resources, simpleName, resolveLabels),
            icon = icon,
            enabled = enabled,
            exported = exportedExplicit ?: hasActionFilter,
            exportedExplicit = exportedExplicit,
            permission = permission,
            process = process,
            metaData = children.metaData,
            intentFilters = children.intentFilters,
        )
    }

    private fun parseProvider(
        parser: XmlPullParser,
        resources: Resources?,
        packageName: String,
        minSdkVersion: Int?,
        targetSdkVersion: Int?,
        resolveLabels: Boolean,
    ): ManifestProvider {
        val nameAttr = resolveAndroidStringAttr(parser, "name", resources)
        val name = if (nameAttr.unresolvedResource) "" else nameAttr.value.orEmpty()
        val label = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "label")
        val icon = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "icon")
        val enabled = resolveAndroidBooleanAttr(parser, "enabled", resources).value ?: true
        val exportedExplicit = resolveAndroidBooleanAttr(parser, "exported", resources).value
        val permission = resolveAndroidStringAttr(parser, "permission", resources).value
        val process = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "process")
        val authorities = resolveAndroidStringAttr(parser, "authorities", resources).value
        val grantUriPermissions = resolveAndroidBooleanAttr(parser, "grantUriPermissions", resources).value ?: false
        val readPermission = resolveAndroidStringAttr(parser, "readPermission", resources).value
        val writePermission = resolveAndroidStringAttr(parser, "writePermission", resources).value

        val metaData = mutableListOf<ManifestMetaData>()
        val componentDepth = parser.depth

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == componentDepth) {
                break
            }
            if (parser.eventType != XmlPullParser.START_TAG) continue

            if (parser.name == "meta-data") {
                metaData.add(parseMetaData(parser, resources).first)
            }
            skipXmlSubtree(parser)
        }

        val simpleName = resolveManifestComponentSimpleName(name, packageName)
        val effectiveTargetSdk = targetSdkVersion ?: minSdkVersion ?: 1
        val defaultExported = effectiveTargetSdk < 17

        return ManifestProvider(
            name = name,
            label = maybeResolveManifestLabel(label, resources, simpleName, resolveLabels),
            icon = icon,
            enabled = enabled,
            exported = exportedExplicit ?: defaultExported,
            exportedExplicit = exportedExplicit,
            permission = permission,
            process = process,
            metaData = metaData,
            authorities = authorities,
            grantUriPermissions = grantUriPermissions,
            readPermission = readPermission,
            writePermission = writePermission,
        )
    }

    private fun parseComponentChildren(
        parser: XmlPullParser,
        resources: Resources?,
        resolveLabels: Boolean,
    ): ComponentChildren {
        val intentFilters = mutableListOf<ManifestIntentFilter>()
        val metaData = mutableListOf<ManifestMetaData>()
        var hasUnresolvedMetaData = false
        val componentDepth = parser.depth

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == componentDepth) {
                break
            }
            if (parser.eventType != XmlPullParser.START_TAG) continue

            when (parser.name) {
                "intent-filter" -> intentFilters.add(
                    parseIntentFilter(parser, resources, resolveLabels),
                )

                "meta-data" -> {
                    val (entry, unresolved) = parseMetaData(parser, resources)
                    if (unresolved) hasUnresolvedMetaData = true
                    metaData.add(entry)
                    skipXmlSubtree(parser)
                }

                else -> skipXmlSubtree(parser)
            }
        }

        return ComponentChildren(
            intentFilters = intentFilters,
            metaData = metaData,
            hasUnresolvedMetaData = hasUnresolvedMetaData,
        )
    }

    private fun parseIntentFilter(
        parser: XmlPullParser,
        resources: Resources?,
        resolveLabels: Boolean,
    ): ManifestIntentFilter {
        var hasUnsupported = hasUnknownManifestAttributes(parser, KNOWN_FILTER_ATTRIBUTES)
        val priority = getAndroidIntAttr(parser, "priority", resources)
        val autoVerifyAttr = resolveAndroidBooleanAttr(parser, "autoVerify", resources)
        if (autoVerifyAttr.unresolvedResource) {
            hasUnsupported = true
        }
        val autoVerify = autoVerifyAttr.value ?: false
        val rawLabel = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "label")
        val icon = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "icon")

        val actions = mutableListOf<String>()
        val categories = mutableListOf<String>()
        val dataList = mutableListOf<IntentFilterData>()
        val filterDepth = parser.depth

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == filterDepth) {
                break
            }
            if (parser.eventType != XmlPullParser.START_TAG) continue

            when (parser.name) {
                "action" -> {
                    if (hasUnknownManifestAttributes(parser, KNOWN_NAME_ONLY_ATTRIBUTES)) {
                        hasUnsupported = true
                    }
                    val actionAttr = resolveAndroidStringAttr(parser, "name", resources)
                    val actionName = actionAttr.value?.takeIf { it.isNotBlank() }
                    if (actionAttr.unresolvedResource || actionName == null) {
                        hasUnsupported = true
                    } else {
                        actions.add(actionName)
                    }
                    skipXmlSubtree(parser)
                }

                "category" -> {
                    if (hasUnknownManifestAttributes(parser, KNOWN_NAME_ONLY_ATTRIBUTES)) {
                        hasUnsupported = true
                    }
                    val categoryAttr = resolveAndroidStringAttr(parser, "name", resources)
                    val categoryName = categoryAttr.value?.takeIf { it.isNotBlank() }
                    if (categoryAttr.unresolvedResource || categoryName == null) {
                        hasUnsupported = true
                    } else {
                        categories.add(categoryName)
                    }
                    skipXmlSubtree(parser)
                }

                "data" -> {
                    val data = parseIntentFilterData(parser, resources)
                    if (data.hasUnsupportedAttributes) {
                        hasUnsupported = true
                    }
                    dataList.add(data)
                    skipXmlSubtree(parser)
                }

                else -> {
                    // Unknown filter element such as Android 15 <uri-relative-filter-group>.
                    hasUnsupported = true
                    skipXmlSubtree(parser)
                }
            }
        }

        return ManifestIntentFilter(
            actions = actions,
            categories = categories,
            data = dataList,
            priority = priority,
            autoVerify = autoVerify,
            label = maybeResolveManifestLabel(rawLabel, resources, null, resolveLabels),
            icon = icon,
            hasUnsupportedAttributes = hasUnsupported,
        )
    }

    private fun parseIntentFilterData(
        parser: XmlPullParser,
        resources: Resources?,
    ): IntentFilterData {
        var hasUnsupported = hasUnknownManifestAttributes(parser, KNOWN_DATA_ATTRIBUTES)
        fun read(attr: String): String? {
            val resolved = resolveAndroidStringAttr(parser, attr, resources)
            if (resolved.unresolvedResource) hasUnsupported = true
            return resolved.value
        }
        return IntentFilterData(
            scheme = read("scheme"),
            host = read("host"),
            port = read("port"),
            path = read("path"),
            pathPrefix = read("pathPrefix"),
            pathPattern = read("pathPattern"),
            pathSuffix = read("pathSuffix"),
            pathAdvancedPattern = read("pathAdvancedPattern"),
            mimeType = read("mimeType"),
            mimeGroup = read("mimeGroup"),
            hasUnsupportedAttributes = hasUnsupported,
        )
    }

    private fun parseMetaData(
        parser: XmlPullParser,
        resources: Resources?,
    ): Pair<ManifestMetaData, Boolean> {
        val nameAttr = resolveAndroidStringAttr(parser, "name", resources)
        val value = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "value")
        val resource = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, "resource")
        val unresolved = nameAttr.unresolvedResource
        return ManifestMetaData(
            name = nameAttr.value ?: "",
            value = value,
            resource = resource,
        ) to unresolved
    }

    internal fun resolveLabel(
        rawLabel: String?,
        resources: Resources,
        fallbackName: String?,
    ): String? = resolveManifestLabel(rawLabel, resources, fallbackName)
}
