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

package com.merxury.blocker.core.sdkhook.contract

import java.security.MessageDigest

/**
 * Shared IPC and execution-policy contract between Blocker and the independent Blocker Extension
 * Pack (`:extension:sdk-hook`). Kept free of Android framework and Xposed dependencies.
 */
object SdkHookContract {
    const val PROTOCOL_VERSION: Int = 1
    const val POLICY_SCHEMA_VERSION_V1: Int = 1
    const val POLICY_SCHEMA_VERSION: Int = 2
    const val MIN_XPOSED_API_VERSION: Int = 101

    const val BLOCKER_PACKAGE_RELEASE: String = "com.merxury.blocker"
    const val BLOCKER_PACKAGE_DEBUG: String = "com.merxury.blocker.debug"

    const val EXTENSION_PACKAGE_RELEASE: String = "li.mercury.blocker.sdkhook"
    const val EXTENSION_PACKAGE_DEBUG: String = "li.mercury.blocker.sdkhook.debug"

    /** ContentProvider.call() methods exposed by the Extension Pack bridge. */
    const val METHOD_GET_STATUS: String = "get_status"
    const val METHOD_SYNC_POLICY: String = "sync_policy"

    /** Asks the framework to add the target to the module scope. Older Extension Packs reject it as invalid. */
    const val METHOD_REQUEST_SCOPE: String = "request_scope"

    /** Request / response Bundle keys. */
    const val KEY_PROTOCOL_VERSION: String = "protocol_version"
    const val KEY_TARGET_PACKAGE: String = "target_package"
    const val KEY_POLICY_JSON: String = "policy_json"
    const val KEY_STATUS_CODE: String = "status_code"
    const val KEY_SYNC_APPLIED: String = "sync_applied"
    const val KEY_FRAMEWORK_NAME: String = "framework_name"
    const val KEY_FRAMEWORK_API_VERSION: String = "framework_api_version"
    const val KEY_IN_SCOPE: String = "in_scope"
    const val KEY_HAS_REMOTE_PREFS: String = "has_remote_prefs"
    const val KEY_POLICY_REVISION: String = "policy_revision"
    const val KEY_BLOCKED_SDK_IDS: String = "blocked_sdk_ids"
    const val KEY_MAX_POLICY_SCHEMA_VERSION: String = "max_policy_schema_version"

    /** One of the `SCOPE_REQUEST_*` values. Older Extension Packs omit it. */
    const val KEY_SCOPE_REQUEST_STATE: String = "scope_request_state"

    /** Values of [KEY_SCOPE_REQUEST_STATE]. A refusal and a timeout are both [SCOPE_REQUEST_FAILED]. */
    const val SCOPE_REQUEST_NONE: String = "none"
    const val SCOPE_REQUEST_PENDING: String = "pending"
    const val SCOPE_REQUEST_FAILED: String = "failed"

    /** Status codes returned by every bridge method. */
    const val STATUS_READY: Int = 0
    const val STATUS_FRAMEWORK_UNAVAILABLE: Int = 1
    const val STATUS_OUT_OF_SCOPE: Int = 2
    const val STATUS_REMOTE_PREFS_UNAVAILABLE: Int = 3
    const val STATUS_UNTRUSTED_CALLER: Int = 4
    const val STATUS_INVALID_REQUEST: Int = 5
    const val STATUS_INCOMPATIBLE_PROTOCOL: Int = 6
    const val STATUS_STORAGE_FAILED: Int = 7

    /** RemotePreferences key inside the per-package preference group. */
    const val PREFS_KEY_POLICY: String = "policy"

    /** Strict upper bounds on IPC policy payloads. */
    const val MAX_POLICY_JSON_CHARS: Int = 65_536
    const val MAX_SDKS_PER_PACKAGE: Int = 128
    const val MAX_GROUPS_PER_SDK: Int = 8
    const val MAX_ENTRY_POINTS_PER_PACKAGE: Int = 256
    const val MAX_ENTRY_POINT_LENGTH: Int = 512
    const val MAX_CANDIDATE_OWNERS_PER_PACKAGE: Int = 64

    fun extensionPackage(isDebug: Boolean): String = if (isDebug) EXTENSION_PACKAGE_DEBUG else EXTENSION_PACKAGE_RELEASE

    fun blockerPackage(isDebug: Boolean): String = if (isDebug) BLOCKER_PACKAGE_DEBUG else BLOCKER_PACKAGE_RELEASE

    fun providerAuthority(extensionPackage: String): String = "$extensionPackage.bridge"

    fun sdkHookPrefsGroup(targetPackage: String): String = "sdk_hook_v1_${sha256Hex(targetPackage)}"

    fun sha256Hex(input: String): String = sha256Hex(input.toByteArray(Charsets.UTF_8))

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            out.append(HEX_CHARS[value ushr 4])
            out.append(HEX_CHARS[value and 0x0F])
        }
        return out.toString()
    }

    private const val HEX_CHARS = "0123456789abcdef"
}

/** Validated file metadata for one base or split APK used in runtime target identity digests. */
data class RuntimeApkFile(
    val name: String,
    val length: Long,
    val lastModified: Long,
)
