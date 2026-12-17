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

import android.annotation.SuppressLint
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.content.res.XmlResourceParser
import android.util.DisplayMetrics
import com.merxury.blocker.core.model.component.ComponentId
import org.xmlpull.v1.XmlPullParser
import timber.log.Timber
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

internal const val MANIFEST_NAMESPACE_ANDROID = "http://schemas.android.com/apk/res/android"

internal data class ResolvedManifestString(
    val value: String?,
    val unresolvedResource: Boolean = false,
)

internal data class ResolvedManifestBoolean(
    val value: Boolean?,
    val unresolvedResource: Boolean = false,
)

internal class ManifestParserContext(
    val parser: XmlResourceParser,
    val resources: Resources,
    val assetManager: AssetManager,
) : Closeable {
    override fun close() = assetManager.use { parser.close() }
}

internal fun hasUnknownManifestAttributes(parser: XmlPullParser, knownNames: Set<String>): Boolean {
    for (index in 0 until parser.attributeCount) {
        val attrName = parser.getAttributeName(index)
        val attrNs = parser.getAttributeNamespace(index)
        if (attrNs != MANIFEST_NAMESPACE_ANDROID || attrName !in knownNames) {
            return true
        }
    }
    return false
}

internal fun skipXmlSubtree(parser: XmlPullParser) {
    val startDepth = parser.depth
    while (parser.next() != XmlPullParser.END_DOCUMENT) {
        if (parser.eventType == XmlPullParser.END_TAG && parser.depth == startDepth) {
            return
        }
    }
}

internal fun resolveAndroidStringAttr(
    parser: XmlPullParser,
    name: String,
    resources: Resources?,
): ResolvedManifestString {
    val raw = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, name) ?: return ResolvedManifestString(null)
    if (parser is XmlResourceParser) {
        val resId = parser.getAttributeResourceValue(MANIFEST_NAMESPACE_ANDROID, name, 0)
        if (resId != 0) {
            val resolved = resources?.let { res ->
                try {
                    res.getString(resId)
                } catch (_: Resources.NotFoundException) {
                    null
                }
            }
            return if (resolved != null) {
                ResolvedManifestString(resolved, unresolvedResource = false)
            } else {
                ResolvedManifestString(null, unresolvedResource = true)
            }
        }
        return ResolvedManifestString(raw, unresolvedResource = false)
    }
    if (raw.startsWith("@") || raw.startsWith("?")) {
        return ResolvedManifestString(null, unresolvedResource = true)
    }
    return ResolvedManifestString(raw, unresolvedResource = false)
}

internal fun resolveAndroidBooleanAttr(
    parser: XmlPullParser,
    name: String,
    resources: Resources?,
): ResolvedManifestBoolean {
    val raw = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, name) ?: return ResolvedManifestBoolean(null)
    if (parser is XmlResourceParser) {
        val resId = parser.getAttributeResourceValue(MANIFEST_NAMESPACE_ANDROID, name, 0)
        if (resId != 0) {
            val resolved = resources?.let { res ->
                try {
                    res.getBoolean(resId)
                } catch (_: Resources.NotFoundException) {
                    null
                }
            }
            return if (resolved != null) {
                ResolvedManifestBoolean(resolved, unresolvedResource = false)
            } else {
                ResolvedManifestBoolean(null, unresolvedResource = true)
            }
        }
        val parsedTrue = parser.getAttributeBooleanValue(MANIFEST_NAMESPACE_ANDROID, name, true)
        val parsedFalse = parser.getAttributeBooleanValue(MANIFEST_NAMESPACE_ANDROID, name, false)
        if (parsedTrue == parsedFalse) {
            return ResolvedManifestBoolean(parsedTrue, unresolvedResource = false)
        }
    }
    if (raw.startsWith("@") || raw.startsWith("?")) {
        return ResolvedManifestBoolean(null, unresolvedResource = true)
    }
    val parsed = when (raw.lowercase()) {
        "true", "-1", "1" -> true
        "false", "0" -> false
        else -> null
    }
    return ResolvedManifestBoolean(parsed, unresolvedResource = parsed == null)
}

internal fun getAndroidIntAttr(
    parser: XmlPullParser,
    name: String,
    resources: Resources?,
): Int? {
    val raw = parser.getAttributeValue(MANIFEST_NAMESPACE_ANDROID, name) ?: return null
    if (parser is XmlResourceParser) {
        val resId = parser.getAttributeResourceValue(MANIFEST_NAMESPACE_ANDROID, name, 0)
        if (resId != 0) {
            return resources?.let { res ->
                try {
                    res.getInteger(resId)
                } catch (_: Resources.NotFoundException) {
                    null
                }
            }
        }
        val a = parser.getAttributeIntValue(MANIFEST_NAMESPACE_ANDROID, name, Int.MIN_VALUE)
        val b = parser.getAttributeIntValue(MANIFEST_NAMESPACE_ANDROID, name, Int.MAX_VALUE)
        if (a == b) return a
    }
    return raw.toIntOrNull()
}

internal fun maybeResolveManifestLabel(
    rawLabel: String?,
    resources: Resources?,
    fallbackName: String?,
    resolveLabels: Boolean,
): String? {
    if (!resolveLabels) return null
    if (resources == null) return rawLabel?.takeUnless { it.startsWith("@") } ?: fallbackName
    return resolveManifestLabel(rawLabel, resources, fallbackName)
}

@SuppressLint("DiscouragedApi")
internal fun resolveManifestLabel(
    rawLabel: String?,
    resources: Resources,
    fallbackName: String?,
): String? {
    if (rawLabel == null) return fallbackName
    if (!rawLabel.startsWith("@")) return rawLabel

    val resourceId = try {
        when {
            rawLabel.startsWith("@0x", ignoreCase = true) -> rawLabel.substring(3).toLong(16).toInt()

            rawLabel.contains("/") -> {
                val (type, name) = rawLabel.substring(1).split("/", limit = 2)
                resources.getIdentifier(name, type, null)
            }

            else -> {
                val idString = rawLabel.substring(1)
                if (idString.all { it.isDigit() }) {
                    idString.toInt()
                } else {
                    return fallbackName
                }
            }
        }
    } catch (e: NumberFormatException) {
        Timber.w(e, "Failed to parse resource reference: $rawLabel")
        return fallbackName
    }

    if (resourceId == 0) return fallbackName

    return try {
        resources.getString(resourceId)
    } catch (e: Resources.NotFoundException) {
        Timber.w(e, "Failed to resolve resource: $rawLabel (id: $resourceId)")
        fallbackName
    }
}

internal fun resolveManifestComponentSimpleName(fullName: String, packageName: String): String {
    val resolved = ComponentId.resolve(packageName, fullName)?.className ?: fullName
    return resolved.substringAfterLast(".")
}

@Throws(IOException::class)
@Suppress("DEPRECATION")
internal fun openManifestParserContext(
    apkFile: File,
    extraAssetPaths: List<File>,
): ManifestParserContext {
    if (!apkFile.isFile) {
        throw FileNotFoundException("APK file does not exist: ${apkFile.absolutePath}")
    }
    val assetManager = AssetManager::class.java.getDeclaredConstructor().newInstance()
    try {
        val addAssetPath = AssetManager::class.java.getMethod("addAssetPath", String::class.java)
        for (extra in extraAssetPaths) {
            if (extra != apkFile && extra.isFile) {
                addAssetPath.invoke(assetManager, extra.absolutePath)
            }
        }
        val cookie = addAssetPath.invoke(assetManager, apkFile.absolutePath) as Int
        if (cookie <= 0) {
            throw IOException("Failed to add assets for ${apkFile.absolutePath}")
        }
        val displayMetrics = DisplayMetrics().apply { setToDefaults() }
        val resources = Resources(assetManager, displayMetrics, Configuration())
        val parser = assetManager.openXmlResourceParser(cookie, "AndroidManifest.xml")
        return ManifestParserContext(parser, resources, assetManager)
    } catch (failure: Throwable) {
        // Preserve the acquisition error if closing the AssetManager also fails.
        assetManager.use { throw failure }
    }
}
