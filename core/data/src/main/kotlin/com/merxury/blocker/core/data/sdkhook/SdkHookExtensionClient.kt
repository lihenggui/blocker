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

package com.merxury.blocker.core.data.sdkhook

import android.content.ContentProviderClient
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.merxury.blocker.core.data.BuildConfig
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.sdkhook.contract.PackageHookPolicy
import com.merxury.blocker.core.sdkhook.contract.SdkHookContract
import com.merxury.blocker.core.sdkhook.contract.encodePackageHookPolicy
import com.merxury.blocker.core.sdkhook.contract.isValidSha256
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

private const val COLD_START_RETRY_DELAY_MS = 250L
private const val SCOPE_ANSWER_POLL_MS = 500L
private const val SCOPE_ANSWER_TIMEOUT_MS = 120_000L

/** What became of the Extension Pack's latest scope request for an app. */
internal enum class ScopeRequestState { NONE, PENDING, FAILED }

/** Parsed IPC reply from the Blocker Extension Pack bridge. */
internal data class ExtensionBridgeReply(
    val status: SdkHookExtensionStatus,
    val syncApplied: Boolean = false,
    val publishedRevision: String? = null,
    val publishedBlockedSdkIds: Set<String> = emptySet(),
    val publishedPolicyJson: String? = null,
    val maxPolicySchemaVersion: Int = SdkHookContract.POLICY_SCHEMA_VERSION_V1,
    val bridgeResponded: Boolean = false,
    /** Null when the Extension Pack is too old to request scope. */
    val scopeRequest: ScopeRequestState? = null,
)

/** Narrow IPC client for communicating with the independent Blocker Extension Pack APK. */
internal interface SdkHookExtensionClient {
    suspend fun getStatus(targetPackage: String): ExtensionBridgeReply
    suspend fun syncPolicy(policy: PackageHookPolicy): ExtensionBridgeReply

    /**
     * Asks the user, through the framework, to add [targetPackage] to the module scope and waits
     * for the answer. The reply is ready once granted, and out of scope when the request was
     * refused, ignored for too long, or is not supported.
     */
    suspend fun requestScope(targetPackage: String): ExtensionBridgeReply
}

@Singleton
internal class AndroidSdkHookExtensionClient internal constructor(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher,
    private val trustedReleaseExtensionCerts: Set<String>,
    private val retryDelayMs: Long = COLD_START_RETRY_DELAY_MS,
) : SdkHookExtensionClient {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    ) : this(
        context = context,
        ioDispatcher = ioDispatcher,
        trustedReleaseExtensionCerts = parseSha256Allowlist(BuildConfig.SDK_HOOK_EXTENSION_CERT_SHA256),
    )

    override suspend fun getStatus(targetPackage: String): ExtensionBridgeReply = callBridge(
        method = SdkHookContract.METHOD_GET_STATUS,
        targetPackage = targetPackage,
        policyJson = null,
    )

    override suspend fun syncPolicy(policy: PackageHookPolicy): ExtensionBridgeReply {
        val encoded = try {
            encodePackageHookPolicy(policy)
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "Refusing to send invalid SDK hook policy for %s", policy.targetPackage)
            return ExtensionBridgeReply(status = SdkHookExtensionStatus.Incompatible)
        }
        return callBridge(
            method = SdkHookContract.METHOD_SYNC_POLICY,
            targetPackage = policy.targetPackage,
            policyJson = encoded,
        )
    }

    override suspend fun requestScope(targetPackage: String): ExtensionBridgeReply {
        // Verifies the Extension Pack before connecting to it, and tells whether it can request scope.
        val current = getStatus(targetPackage)
        if (current.status != SdkHookExtensionStatus.OutOfScope || current.scopeRequest == null) return current
        return keepingExtensionAlive {
            var reply = callBridge(SdkHookContract.METHOD_REQUEST_SCOPE, targetPackage, policyJson = null)
            withTimeoutOrNull(SCOPE_ANSWER_TIMEOUT_MS) {
                while (reply.awaitsScopeAnswer) {
                    delay(SCOPE_ANSWER_POLL_MS)
                    reply = getStatus(targetPackage)
                }
            }
            reply
        }
    }

    private val ExtensionBridgeReply.awaitsScopeAnswer: Boolean
        get() = when (scopeRequest) {
            ScopeRequestState.PENDING -> true

            // The Extension Pack restarted and lost the request, but its prompt can still be answered.
            ScopeRequestState.NONE -> status == SdkHookExtensionStatus.OutOfScope

            ScopeRequestState.FAILED, null -> false
        }

    /**
     * Holds a provider connection while [block] runs. Vector 2.2 drops an approval when the
     * process that asked for it has died.
     */
    private suspend fun <T> keepingExtensionAlive(block: suspend () -> T): T {
        val extensionPackage = SdkHookContract.extensionPackage(
            isDebug = context.packageName == SdkHookContract.BLOCKER_PACKAGE_DEBUG,
        )
        var connection: ContentProviderClient? = null
        return try {
            withContext(ioDispatcher) {
                try {
                    connection = context.contentResolver.acquireUnstableContentProviderClient(
                        SdkHookContract.providerAuthority(extensionPackage),
                    )
                } catch (e: SecurityException) {
                    Timber.w(e, "Cannot hold a connection to %s", extensionPackage)
                }
            }
            block()
        } finally {
            connection?.close()
        }
    }

    private suspend fun callBridge(
        method: String,
        targetPackage: String,
        policyJson: String?,
    ): ExtensionBridgeReply = withContext(ioDispatcher) {
        val isDebugBlocker = when (context.packageName) {
            SdkHookContract.BLOCKER_PACKAGE_DEBUG -> true
            SdkHookContract.BLOCKER_PACKAGE_RELEASE -> false
            else -> return@withContext ExtensionBridgeReply(SdkHookExtensionStatus.Untrusted)
        }
        val expectedExtPackage = SdkHookContract.extensionPackage(isDebugBlocker)
        val authority = SdkHookContract.providerAuthority(expectedExtPackage)

        val resolved = resolveAndVerifyExtension(expectedExtPackage, authority, isDebugBlocker)
        if (resolved != null) return@withContext ExtensionBridgeReply(resolved)

        val first = invokeProvider(expectedExtPackage, authority, method, targetPackage, policyJson)
        if (first.status == SdkHookExtensionStatus.NotActive && retryDelayMs > 0L) {
            delay(retryDelayMs)
            return@withContext invokeProvider(expectedExtPackage, authority, method, targetPackage, policyJson)
        }
        first
    }

    private fun resolveAndVerifyExtension(
        expectedExtPackage: String,
        authority: String,
        isDebugBlocker: Boolean,
    ): SdkHookExtensionStatus? {
        val pm = context.packageManager
        val providerInfo = try {
            pm.resolveContentProvider(authority, 0)
        } catch (_: SecurityException) {
            null
        }
        if (providerInfo == null) {
            if (!isPackageInstalled(pm, expectedExtPackage)) {
                return SdkHookExtensionStatus.NotInstalled
            }
            return if (isTrustedExtension(pm, expectedExtPackage, isDebugBlocker)) {
                Timber.w(
                    "Extension package %s is installed but bridge authority %s is disabled or unresolved",
                    expectedExtPackage,
                    authority,
                )
                SdkHookExtensionStatus.BridgeUnavailable
            } else {
                Timber.w("Extension package %s failed signing certificate verification", expectedExtPackage)
                SdkHookExtensionStatus.Untrusted
            }
        }

        if (providerInfo.packageName != expectedExtPackage) {
            Timber.w("Extension bridge authority %s resolved to unexpected package %s", authority, providerInfo.packageName)
            return SdkHookExtensionStatus.Untrusted
        }
        if (!isDebugBlocker && providerInfo.packageName.endsWith(".debug")) {
            return SdkHookExtensionStatus.Untrusted
        }

        return if (isTrustedExtension(pm, expectedExtPackage, isDebugBlocker)) {
            null
        } else {
            Timber.w("Extension package %s failed signing certificate verification", expectedExtPackage)
            SdkHookExtensionStatus.Untrusted
        }
    }

    private fun isTrustedExtension(
        pm: PackageManager,
        expectedExtPackage: String,
        isDebugBlocker: Boolean,
    ): Boolean {
        val extCerts = signingCertSha256s(pm, expectedExtPackage)
        if (extCerts.isEmpty()) return false

        val ownCerts = signingCertSha256s(pm, context.packageName)
        val trustedBySameSigner = ownCerts.isNotEmpty() && extCerts.any { it in ownCerts }
        val trustedByReleaseAnchor = !isDebugBlocker &&
            trustedReleaseExtensionCerts.isNotEmpty() &&
            extCerts.any { it in trustedReleaseExtensionCerts }
        return trustedBySameSigner || trustedByReleaseAnchor
    }

    @Suppress("DEPRECATION")
    private fun isPackageInstalled(pm: PackageManager, packageName: String): Boolean = try {
        pm.getPackageInfo(packageName, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun invokeProvider(
        expectedExtPackage: String,
        authority: String,
        method: String,
        targetPackage: String,
        policyJson: String?,
    ): ExtensionBridgeReply {
        val extras = Bundle().apply {
            putInt(SdkHookContract.KEY_PROTOCOL_VERSION, SdkHookContract.PROTOCOL_VERSION)
            putString(SdkHookContract.KEY_TARGET_PACKAGE, targetPackage)
            if (policyJson != null) {
                putString(SdkHookContract.KEY_POLICY_JSON, policyJson)
            }
        }
        val authorityUri = Uri.Builder()
            .scheme("content")
            .authority(authority)
            .build()
        val reply = try {
            context.contentResolver.call(authorityUri, method, null, extras)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            Timber.w(e, "Extension bridge rejected IPC call %s", method)
            return ExtensionBridgeReply(SdkHookExtensionStatus.Untrusted)
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "Extension bridge authority %s unavailable", authority)
            val status = if (isPackageInstalled(context.packageManager, expectedExtPackage)) {
                SdkHookExtensionStatus.BridgeUnavailable
            } else {
                SdkHookExtensionStatus.NotInstalled
            }
            return ExtensionBridgeReply(status)
        } catch (e: RuntimeException) {
            Timber.w(e, "Extension bridge IPC call %s failed", method)
            return ExtensionBridgeReply(SdkHookExtensionStatus.StorageFailed)
        } ?: return ExtensionBridgeReply(SdkHookExtensionStatus.Incompatible)

        return reply.toBridgeReply()
    }

    private fun Bundle.toBridgeReply(): ExtensionBridgeReply {
        val version = getInt(SdkHookContract.KEY_PROTOCOL_VERSION, -1)
        if (version != SdkHookContract.PROTOCOL_VERSION) {
            return ExtensionBridgeReply(SdkHookExtensionStatus.Incompatible)
        }
        val status = when (getInt(SdkHookContract.KEY_STATUS_CODE, -1)) {
            SdkHookContract.STATUS_READY -> SdkHookExtensionStatus.Ready

            SdkHookContract.STATUS_FRAMEWORK_UNAVAILABLE -> SdkHookExtensionStatus.NotActive

            SdkHookContract.STATUS_OUT_OF_SCOPE -> SdkHookExtensionStatus.OutOfScope

            SdkHookContract.STATUS_REMOTE_PREFS_UNAVAILABLE -> SdkHookExtensionStatus.RemotePrefsUnavailable

            SdkHookContract.STATUS_UNTRUSTED_CALLER -> SdkHookExtensionStatus.Untrusted

            SdkHookContract.STATUS_INCOMPATIBLE_PROTOCOL,
            SdkHookContract.STATUS_INVALID_REQUEST,
            -> SdkHookExtensionStatus.Incompatible

            SdkHookContract.STATUS_STORAGE_FAILED -> SdkHookExtensionStatus.StorageFailed

            else -> SdkHookExtensionStatus.Incompatible
        }
        val blockedIds = getStringArrayList(SdkHookContract.KEY_BLOCKED_SDK_IDS).orEmpty().toSet()
        val maxPolicySchemaVersion = getInt(
            SdkHookContract.KEY_MAX_POLICY_SCHEMA_VERSION,
            SdkHookContract.POLICY_SCHEMA_VERSION_V1,
        ).coerceAtLeast(SdkHookContract.POLICY_SCHEMA_VERSION_V1)
        return ExtensionBridgeReply(
            status = status,
            syncApplied = getBoolean(SdkHookContract.KEY_SYNC_APPLIED, false),
            publishedRevision = getString(SdkHookContract.KEY_POLICY_REVISION),
            publishedBlockedSdkIds = blockedIds,
            publishedPolicyJson = getString(SdkHookContract.KEY_POLICY_JSON),
            maxPolicySchemaVersion = maxPolicySchemaVersion,
            bridgeResponded = true,
            scopeRequest = getString(SdkHookContract.KEY_SCOPE_REQUEST_STATE)?.let(::scopeRequestStateOf),
        )
    }

    private fun scopeRequestStateOf(value: String): ScopeRequestState = when (value) {
        SdkHookContract.SCOPE_REQUEST_PENDING -> ScopeRequestState.PENDING
        SdkHookContract.SCOPE_REQUEST_FAILED -> ScopeRequestState.FAILED
        else -> ScopeRequestState.NONE
    }

    internal companion object {
        fun parseSha256Allowlist(raw: String): Set<String> = raw
            .split(',', ';', ' ', '\n', '\t')
            .asSequence()
            .map { it.trim().lowercase().replace(":", "") }
            .filter(::isValidSha256)
            .toCollection(linkedSetOf())

        @Suppress("DEPRECATION")
        fun signingCertSha256s(pm: PackageManager, packageName: String): Set<String> {
            val info = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                } else {
                    pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
                }
            } catch (_: PackageManager.NameNotFoundException) {
                return emptySet()
            } catch (_: SecurityException) {
                return emptySet()
            }
            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.signingInfo?.apkContentsSigners
            } else {
                info.signatures
            }.orEmpty()
            return signatures.mapTo(linkedSetOf()) { SdkHookContract.sha256Hex(it.toByteArray()) }
        }
    }
}
