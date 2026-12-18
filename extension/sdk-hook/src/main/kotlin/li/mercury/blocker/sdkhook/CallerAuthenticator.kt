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

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.UserHandle
import com.merxury.blocker.core.sdkhook.contract.SdkHookContract
import com.merxury.blocker.core.sdkhook.contract.isValidSha256

/**
 * Authenticates incoming [SdkHookBridgeProvider] IPC requests by verifying:
 * 1. The calling UID belongs to the current Android profile.
 * 2. The framework-verified `callingPackage` is owned by `callingUid`.
 * 3. The caller matches the exact expected Blocker package for this build variant.
 * 4. Signing trust policy:
 *    - Debug builds accept the debug Blocker package signed with the same debug key as this
 *      Extension Pack.
 *    - Release builds accept `com.merxury.blocker` signed with either this Extension Pack's own
 *      signing certificate (GitHub / self-signed release pair) OR any configured official release
 *      trust anchor (e.g. Google Play App Signing certificate SHA-256, supporting key rotation via
 *      comma-separated fingerprints). Release builds never accept `.debug` callers.
 */
internal class CallerAuthenticator(
    private val expectedBlockerPackage: String = SdkHookContract.blockerPackage(BuildConfig.DEBUG),
    private val trustedReleaseCertSha256s: Set<String> = buildReleaseTrustAnchors(),
    private val isDebugBuild: Boolean = BuildConfig.DEBUG,
    private val myUserHandle: () -> UserHandle = Process::myUserHandle,
    private val userHandleForUid: (Int) -> UserHandle = UserHandle::getUserHandleForUid,
) {
    fun isTrustedCaller(
        context: Context,
        callingUid: Int,
        callingPackage: String?,
    ): Boolean {
        if (callingUid < 0 || callingPackage.isNullOrBlank()) return false
        if (callingPackage != expectedBlockerPackage) return false
        if (!isDebugBuild && callingPackage.endsWith(".debug")) return false
        if (userHandleForUid(callingUid) != myUserHandle()) return false

        val pm = context.packageManager
        val uidPackages = try {
            pm.getPackagesForUid(callingUid)
        } catch (_: SecurityException) {
            return false
        } ?: return false
        if (callingPackage !in uidPackages) return false

        val callerCerts = signingCertSha256s(pm, callingPackage)
        if (callerCerts.isEmpty()) return false

        val ownCerts = signingCertSha256s(pm, context.packageName)
        if (ownCerts.isNotEmpty() && callerCerts.any { it in ownCerts }) {
            return true
        }
        return !isDebugBuild && trustedReleaseCertSha256s.isNotEmpty() &&
            callerCerts.any { it in trustedReleaseCertSha256s }
    }

    internal companion object {
        fun buildReleaseTrustAnchors(
            rawPlayCerts: String = BuildConfig.BLOCKER_PLAY_CERT_SHA256,
            rawReleaseCerts: String = BuildConfig.BLOCKER_RELEASE_CERT_SHA256,
            isDebugBuild: Boolean = BuildConfig.DEBUG,
        ): Set<String> {
            if (isDebugBuild) return emptySet()
            return parseSha256Allowlist(rawPlayCerts) + parseSha256Allowlist(rawReleaseCerts)
        }

        fun parseSha256Allowlist(raw: String): Set<String> = raw
            .split(',', ';', ' ', '\n', '\t')
            .asSequence()
            .map { it.trim().lowercase().replace(":", "") }
            .filter(::isValidSha256)
            .toCollection(linkedSetOf())

        @Suppress("DEPRECATION")
        fun signingCertSha256s(pm: PackageManager, packageName: String): Set<String> {
            val info: PackageInfo = try {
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
