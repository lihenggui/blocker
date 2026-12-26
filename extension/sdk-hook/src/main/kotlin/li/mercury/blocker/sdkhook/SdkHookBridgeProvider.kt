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

package li.mercury.blocker.sdkhook

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import com.merxury.blocker.core.sdkhook.contract.SdkHookContract
import com.merxury.blocker.core.sdkhook.contract.decodePackageHookPolicy
import com.merxury.blocker.core.sdkhook.contract.encodePackageHookPolicy
import com.merxury.blocker.core.sdkhook.contract.isValidPackageName
import kotlinx.coroutines.runBlocking

/**
 * Narrow, authenticated IPC bridge invoked by Blocker via [android.content.ContentResolver.call].
 *
 * Supports only [SdkHookContract.METHOD_GET_STATUS], [SdkHookContract.METHOD_SYNC_POLICY] and
 * [SdkHookContract.METHOD_REQUEST_SCOPE]. Every call authenticates the caller first before
 * accessing framework state or RemotePreferences.
 */
class SdkHookBridgeProvider internal constructor(
    private val framework: FrameworkConnection,
    private val authenticator: CallerAuthenticator,
    private val waitTimeoutMs: Long = DEFAULT_FRAMEWORK_WAIT_MS,
    private val callingUidProvider: () -> Int = Binder::getCallingUid,
    private val callingPackageProvider: (() -> String?)? = null,
    private val isMainThread: () -> Boolean = { Looper.getMainLooper() == Looper.myLooper() },
) : ContentProvider() {
    @Suppress("unused")
    constructor() : this(
        framework = FrameworkConnection.instance,
        authenticator = CallerAuthenticator(),
    )

    private val scopeRequests = ScopeRequests()

    override fun onCreate(): Boolean {
        framework.ensureStarted()
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context ?: return statusBundle(SdkHookContract.STATUS_INVALID_REQUEST)
        val uid = callingUidProvider()
        val callerPkg = callingPackageProvider?.invoke() ?: callingPackage
        if (!authenticator.isTrustedCaller(ctx, uid, callerPkg)) {
            return statusBundle(SdkHookContract.STATUS_UNTRUSTED_CALLER)
        }
        val reqVersion = extras?.getInt(SdkHookContract.KEY_PROTOCOL_VERSION, -1) ?: -1
        if (reqVersion != SdkHookContract.PROTOCOL_VERSION) {
            return statusBundle(SdkHookContract.STATUS_INCOMPATIBLE_PROTOCOL)
        }
        val targetPackage = extras?.getString(SdkHookContract.KEY_TARGET_PACKAGE)?.takeIf(::isValidPackageName)
            ?: return statusBundle(SdkHookContract.STATUS_INVALID_REQUEST)

        return when (method) {
            SdkHookContract.METHOD_GET_STATUS -> handleGetStatus(targetPackage)
            SdkHookContract.METHOD_SYNC_POLICY -> handleSyncPolicy(targetPackage, extras)
            SdkHookContract.METHOD_REQUEST_SCOPE -> handleRequestScope(targetPackage)
            else -> statusBundle(SdkHookContract.STATUS_INVALID_REQUEST)
        }
    }

    private fun handleGetStatus(targetPackage: String): Bundle {
        val (service, info) = resolveActiveService()
            ?: return statusBundle(SdkHookContract.STATUS_FRAMEWORK_UNAVAILABLE)
        val scope = service.readScope()
            ?: return statusBundle(SdkHookContract.STATUS_FRAMEWORK_UNAVAILABLE)
        val inScope = targetPackage in scope
        val hasRemote = info.supportsRemotePrefs
        if (!hasRemote) {
            return frameworkBundle(SdkHookContract.STATUS_REMOTE_PREFS_UNAVAILABLE, targetPackage, info, inScope)
        }

        val readResult = service.readRemoteString(
            SdkHookContract.sdkHookPrefsGroup(targetPackage),
            SdkHookContract.PREFS_KEY_POLICY,
        )
        return when (readResult) {
            RemotePrefReadResult.Absent -> frameworkBundle(
                statusCode = if (inScope) SdkHookContract.STATUS_READY else SdkHookContract.STATUS_OUT_OF_SCOPE,
                targetPackage = targetPackage,
                info = info,
                inScope = inScope,
            ).apply {
                putStringArrayList(SdkHookContract.KEY_BLOCKED_SDK_IDS, arrayListOf())
            }

            is RemotePrefReadResult.Found -> {
                val published = decodePackageHookPolicy(readResult.value)
                    ?.takeIf { it.targetPackage == targetPackage }
                    ?: return frameworkBundle(SdkHookContract.STATUS_STORAGE_FAILED, targetPackage, info, inScope)
                frameworkBundle(
                    statusCode = if (inScope) SdkHookContract.STATUS_READY else SdkHookContract.STATUS_OUT_OF_SCOPE,
                    targetPackage = targetPackage,
                    info = info,
                    inScope = inScope,
                ).apply {
                    if (published.blockedSdks.isNotEmpty()) {
                        putString(SdkHookContract.KEY_POLICY_REVISION, published.policyRevision)
                        putString(SdkHookContract.KEY_POLICY_JSON, readResult.value)
                    }
                    putStringArrayList(
                        SdkHookContract.KEY_BLOCKED_SDK_IDS,
                        ArrayList(published.blockedSdks.map { it.sdkId }),
                    )
                }
            }

            RemotePrefReadResult.Uncertain,
            RemotePrefReadResult.Failed,
            -> frameworkBundle(SdkHookContract.STATUS_STORAGE_FAILED, targetPackage, info, inScope)
        }
    }

    /** Returns at once. The caller polls the status for the answer. */
    private fun handleRequestScope(targetPackage: String): Bundle {
        val (service, info) = resolveActiveService()
            ?: return statusBundle(SdkHookContract.STATUS_FRAMEWORK_UNAVAILABLE)
        val scope = service.readScope()
            ?: return statusBundle(SdkHookContract.STATUS_FRAMEWORK_UNAVAILABLE)
        val inScope = targetPackage in scope
        if (!info.supportsRemotePrefs) {
            return frameworkBundle(SdkHookContract.STATUS_REMOTE_PREFS_UNAVAILABLE, targetPackage, info, inScope)
        }
        if (inScope) return frameworkBundle(SdkHookContract.STATUS_READY, targetPackage, info, inScope = true)
        scopeRequests.submit(targetPackage, service)
        return frameworkBundle(SdkHookContract.STATUS_OUT_OF_SCOPE, targetPackage, info, inScope = false)
    }

    private fun handleSyncPolicy(targetPackage: String, extras: Bundle): Bundle {
        val rawPolicy = extras.getString(SdkHookContract.KEY_POLICY_JSON)
            ?: return statusBundle(SdkHookContract.STATUS_INVALID_REQUEST)
        val policy = decodePackageHookPolicy(rawPolicy)
            ?.takeIf { it.targetPackage == targetPackage }
            ?: return statusBundle(SdkHookContract.STATUS_INVALID_REQUEST)

        val serialized = if (policy.blockedSdks.isEmpty()) {
            null
        } else {
            try {
                encodePackageHookPolicy(policy)
            } catch (_: IllegalArgumentException) {
                return statusBundle(SdkHookContract.STATUS_INVALID_REQUEST)
            }
        }

        val (service, info) = resolveActiveService()
            ?: return statusBundle(SdkHookContract.STATUS_FRAMEWORK_UNAVAILABLE)
        if (!info.supportsRemotePrefs) {
            return frameworkBundle(SdkHookContract.STATUS_REMOTE_PREFS_UNAVAILABLE, targetPackage, info, inScope = false)
        }
        val scope = service.readScope()
            ?: return statusBundle(SdkHookContract.STATUS_FRAMEWORK_UNAVAILABLE)
        val inScope = targetPackage in scope
        // Out of scope, a policy may only remove blocks.
        if (!inScope && !service.publishedSdkIds(targetPackage).containsAll(policy.blockedSdks.map { it.sdkId })) {
            return frameworkBundle(SdkHookContract.STATUS_OUT_OF_SCOPE, targetPackage, info, inScope = false).apply {
                putBoolean(SdkHookContract.KEY_SYNC_APPLIED, false)
            }
        }

        val group = SdkHookContract.sdkHookPrefsGroup(targetPackage)
        val committed = service.writeRemoteString(group, SdkHookContract.PREFS_KEY_POLICY, serialized)
        if (!committed) {
            return frameworkBundle(SdkHookContract.STATUS_STORAGE_FAILED, targetPackage, info, inScope).apply {
                putBoolean(SdkHookContract.KEY_SYNC_APPLIED, false)
            }
        }

        return frameworkBundle(
            statusCode = if (inScope) SdkHookContract.STATUS_READY else SdkHookContract.STATUS_OUT_OF_SCOPE,
            targetPackage = targetPackage,
            info = info,
            inScope = inScope,
        ).apply {
            putBoolean(SdkHookContract.KEY_SYNC_APPLIED, true)
            // Keep canonical empty representation identical to handleGetStatus: omit policyRevision
            // when cleared and return an empty blockedSdkIds list.
            if (policy.blockedSdks.isNotEmpty()) {
                putString(SdkHookContract.KEY_POLICY_REVISION, policy.policyRevision)
            }
            putStringArrayList(
                SdkHookContract.KEY_BLOCKED_SDK_IDS,
                ArrayList(policy.blockedSdks.map { it.sdkId }),
            )
        }
    }

    private fun FrameworkService.publishedSdkIds(targetPackage: String): Set<String> {
        val stored = readRemoteString(SdkHookContract.sdkHookPrefsGroup(targetPackage), SdkHookContract.PREFS_KEY_POLICY)
        val policy = (stored as? RemotePrefReadResult.Found)?.let { decodePackageHookPolicy(it.value) }
        return policy?.blockedSdks.orEmpty().map { it.sdkId }.toSet()
    }

    private fun resolveActiveService(): Pair<FrameworkService, FrameworkInfo>? {
        val candidates = framework.currentServices().ifEmpty {
            // Never block the main thread; Binder IPC calls run on worker threads where a short
            // bounded wait bridges cold-start XposedService delivery cleanly.
            if (isMainThread()) return null
            runBlocking { framework.awaitServices(waitTimeoutMs) }
        }
        var fallback: Pair<FrameworkService, FrameworkInfo>? = null
        for (service in candidates) {
            val info = service.readInfo() ?: continue
            if (!info.isSupportedApi) continue
            if (info.supportsRemotePrefs) return service to info
            if (fallback == null) fallback = service to info
        }
        return fallback
    }

    private fun frameworkBundle(
        statusCode: Int,
        targetPackage: String,
        info: FrameworkInfo,
        inScope: Boolean,
    ): Bundle = statusBundle(statusCode).apply {
        putString(SdkHookContract.KEY_FRAMEWORK_NAME, info.frameworkName)
        putInt(SdkHookContract.KEY_FRAMEWORK_API_VERSION, info.apiVersion)
        putBoolean(SdkHookContract.KEY_IN_SCOPE, inScope)
        putBoolean(SdkHookContract.KEY_HAS_REMOTE_PREFS, info.supportsRemotePrefs)
        putString(
            SdkHookContract.KEY_SCOPE_REQUEST_STATE,
            if (inScope) SdkHookContract.SCOPE_REQUEST_NONE else scopeRequests.stateOf(targetPackage),
        )
    }

    private fun statusBundle(statusCode: Int): Bundle = Bundle().apply {
        putInt(SdkHookContract.KEY_PROTOCOL_VERSION, SdkHookContract.PROTOCOL_VERSION)
        putInt(SdkHookContract.KEY_MAX_POLICY_SCHEMA_VERSION, SdkHookContract.POLICY_SCHEMA_VERSION)
        putInt(SdkHookContract.KEY_STATUS_CODE, statusCode)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
