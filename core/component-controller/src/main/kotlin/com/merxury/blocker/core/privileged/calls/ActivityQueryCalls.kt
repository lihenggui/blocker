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

package com.merxury.blocker.core.privileged.calls

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.IPackageManager
import android.content.pm.ParceledListSlice
import android.content.pm.ResolveInfo
import android.os.Build
import android.os.Parcelable
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.system.ResolvedActivityMatch
import com.merxury.blocker.core.privileged.PrivilegedCall
import com.merxury.blocker.core.privileged.SystemServices
import com.merxury.blocker.core.privileged.UserIdParceler
import com.merxury.blocker.core.system.toResolvedActivityMatches
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.TypeParceler
import java.lang.reflect.InvocationTargetException

/** Parcelable transport DTO for [ResolvedActivityMatch], keeping IPC payloads minimal. */
@Parcelize
internal data class ParcelableActivityMatch(
    val packageName: String,
    val className: String,
    val userId: Int,
    val aliasTargetClassName: String?,
    val exported: Boolean,
    val permission: String?,
    val labelRes: Int,
    val iconRes: Int,
    val nonLocalizedLabel: String?,
    val resolvePackageName: String?,
) : Parcelable {
    fun toModel(): ResolvedActivityMatch? {
        val id = ComponentId.resolve(packageName, className) ?: return null
        val target = if (aliasTargetClassName != null) {
            ComponentId.resolve(packageName, aliasTargetClassName) ?: return null
        } else {
            null
        }
        return ResolvedActivityMatch(
            id = id,
            user = UserId(userId),
            aliasTarget = target,
            exported = exported,
            permission = permission,
            labelRes = labelRes,
            iconRes = iconRes,
            nonLocalizedLabel = nonLocalizedLabel,
            resolvePackageName = resolvePackageName,
        )
    }

    companion object {
        fun fromModel(match: ResolvedActivityMatch): ParcelableActivityMatch = ParcelableActivityMatch(
            packageName = match.id.packageName,
            className = match.id.className,
            userId = match.user.value,
            aliasTargetClassName = match.aliasTarget?.className,
            exported = match.exported,
            permission = match.permission,
            labelRes = match.labelRes,
            iconRes = match.iconRes,
            nonLocalizedLabel = match.nonLocalizedLabel,
            resolvePackageName = match.resolvePackageName,
        )
    }
}

/**
 * Queries PackageManager for activities matching ([action], [mimeType], [categories]) in [user]
 * and trims the result immediately to lightweight [ParcelableActivityMatch] DTOs.
 */
@Parcelize
@TypeParceler<UserId, UserIdParceler>
internal data class QueryIntentActivities(
    val action: String,
    val mimeType: String?,
    val categories: List<String>,
    val flags: Int,
    val user: UserId,
) : PrivilegedCall<List<ParcelableActivityMatch>> {

    override val needsPrivilegedProcess: Boolean get() = false

    override val retryable: Boolean get() = true

    override fun run(system: SystemServices): List<ParcelableActivityMatch> {
        requireUser(system, user)
        val intent = Intent(action)
        categories.forEach(intent::addCategory)
        if (mimeType != null) intent.type = mimeType
        val raw = query(system.packageManager, intent, mimeType, flags, user.value)
        return raw.toResolvedActivityMatches(user).map(ParcelableActivityMatch::fromModel)
    }

    @SuppressLint("NewApi")
    internal fun query(
        pm: IPackageManager,
        intent: Intent,
        resolvedType: String?,
        flags: Int,
        userId: Int,
        sdk: Int = Build.VERSION.SDK_INT,
    ): List<ResolveInfo> {
        if (sdk < Build.VERSION_CODES.TIRAMISU) {
            return pm.queryIntentActivities(intent, resolvedType, flags, userId)?.list.orEmpty()
        }
        return try {
            pm.queryIntentActivities(intent, resolvedType, flags.toLong(), userId)?.list.orEmpty()
        } catch (_: NoSuchMethodError) {
            // Android 17 changed ParceledListSlice return types to subclasses, altering JVM descriptors.
            val method = IPackageManager::class.java.getMethod(
                "queryIntentActivities",
                Intent::class.java,
                String::class.java,
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            val result = try {
                method.invoke(pm, intent, resolvedType, flags.toLong(), userId)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
            @Suppress("UNCHECKED_CAST")
            (result as? ParceledListSlice<ResolveInfo>)?.list.orEmpty()
        }
    }
}
