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

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.sdk.SdkHookExtensionStatus
import com.merxury.blocker.core.sdkhook.contract.SdkHookContract
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidSdkHookExtensionClientTest {
    private lateinit var baseContext: Context
    private val blockerPlayCert = byteArrayOf(1, 2, 3, 4)
    private val extReleaseCert = byteArrayOf(9, 8, 7, 6)
    private val attackerCert = byteArrayOf(55, 55, 55)

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        StubBridgeProvider.handler = { _, _ -> null }
        installSignedPackage(SdkHookContract.BLOCKER_PACKAGE_RELEASE, blockerPlayCert)
    }

    @Test
    fun givenExtensionNotInstalled_whenGettingStatus_thenReturnsNotInstalled() = runTest {
        val client = createReleaseClient(testScheduler, setOf(SdkHookContract.sha256Hex(extReleaseCert)))
        val reply = client.getStatus("com.target.app")
        assertThat(reply.status).isEqualTo(SdkHookExtensionStatus.NotInstalled)
    }

    @Test
    fun givenUntrustedExtensionCertificate_whenGettingStatus_thenReturnsUntrusted() = runTest {
        val authority = SdkHookContract.providerAuthority(SdkHookContract.EXTENSION_PACKAGE_RELEASE)
        installSignedPackage(SdkHookContract.EXTENSION_PACKAGE_RELEASE, attackerCert, authority)

        val client = createReleaseClient(testScheduler, setOf(SdkHookContract.sha256Hex(extReleaseCert)))
        val reply = client.getStatus("com.target.app")
        assertThat(reply.status).isEqualTo(SdkHookExtensionStatus.Untrusted)
    }

    @Test
    fun givenTrustedExtensionInstalledButBridgeUnavailable_whenGettingStatus_thenReturnsBridgeUnavailable() = runTest {
        val authority = SdkHookContract.providerAuthority(SdkHookContract.EXTENSION_PACKAGE_RELEASE)
        installSignedPackage(SdkHookContract.EXTENSION_PACKAGE_RELEASE, extReleaseCert, authority)

        // Package and provider are installed and trusted, but ContentResolver.call throws
        // Unknown authority (matching OEM auto-start / associated-launch blocking).
        StubBridgeProvider.handler = { _, _ ->
            throw IllegalArgumentException("Unknown authority $authority")
        }
        val provider = StubBridgeProvider().apply {
            attachInfo(
                baseContext,
                ProviderInfo().apply {
                    this.authority = authority
                    this.packageName = SdkHookContract.EXTENSION_PACKAGE_RELEASE
                },
            )
        }
        ShadowContentResolver.registerProviderInternal(authority, provider)

        val client = createReleaseClient(testScheduler, setOf(SdkHookContract.sha256Hex(extReleaseCert)))
        val reply = client.getStatus("com.target.app")
        assertThat(reply.status).isEqualTo(SdkHookExtensionStatus.BridgeUnavailable)
    }

    @Test
    fun givenExtensionUninstalledMidCall_whenGettingStatus_thenReturnsNotInstalled() = runTest {
        val authority = SdkHookContract.providerAuthority(SdkHookContract.EXTENSION_PACKAGE_RELEASE)
        installSignedPackage(SdkHookContract.EXTENSION_PACKAGE_RELEASE, extReleaseCert, authority)

        StubBridgeProvider.handler = { _, _ ->
            shadowOf(baseContext.packageManager).removePackage(SdkHookContract.EXTENSION_PACKAGE_RELEASE)
            throw IllegalArgumentException("Unknown authority $authority")
        }
        val provider = StubBridgeProvider().apply {
            attachInfo(
                baseContext,
                ProviderInfo().apply {
                    this.authority = authority
                    this.packageName = SdkHookContract.EXTENSION_PACKAGE_RELEASE
                },
            )
        }
        ShadowContentResolver.registerProviderInternal(authority, provider)

        val client = createReleaseClient(testScheduler, setOf(SdkHookContract.sha256Hex(extReleaseCert)))
        val reply = client.getStatus("com.target.app")
        assertThat(reply.status).isEqualTo(SdkHookExtensionStatus.NotInstalled)
    }

    @Test
    fun givenTrustedExtensionInstalledWithoutEnabledProvider_whenGettingStatus_thenReturnsBridgeUnavailable() = runTest {
        installSignedPackage(SdkHookContract.EXTENSION_PACKAGE_RELEASE, extReleaseCert, providerAuthority = null)

        val client = createReleaseClient(testScheduler, setOf(SdkHookContract.sha256Hex(extReleaseCert)))
        val reply = client.getStatus("com.target.app")
        assertThat(reply.status).isEqualTo(SdkHookExtensionStatus.BridgeUnavailable)
    }

    @Test
    fun givenUntrustedExtensionInstalledWithoutEnabledProvider_whenGettingStatus_thenReturnsUntrusted() = runTest {
        installSignedPackage(SdkHookContract.EXTENSION_PACKAGE_RELEASE, attackerCert, providerAuthority = null)

        val client = createReleaseClient(testScheduler, setOf(SdkHookContract.sha256Hex(extReleaseCert)))
        val reply = client.getStatus("com.target.app")
        assertThat(reply.status).isEqualTo(SdkHookExtensionStatus.Untrusted)
    }

    @Test
    fun givenTrustedExtensionAndColdStartUnavailable_whenGettingStatus_thenRetriesOnceAndReturnsReady() = runTest {
        val authority = SdkHookContract.providerAuthority(SdkHookContract.EXTENSION_PACKAGE_RELEASE)
        installSignedPackage(SdkHookContract.EXTENSION_PACKAGE_RELEASE, extReleaseCert, authority)

        var callCount = 0
        StubBridgeProvider.handler = { _, _ ->
            callCount++
            Bundle().apply {
                putInt(SdkHookContract.KEY_PROTOCOL_VERSION, SdkHookContract.PROTOCOL_VERSION)
                putInt(
                    SdkHookContract.KEY_STATUS_CODE,
                    if (callCount == 1) SdkHookContract.STATUS_FRAMEWORK_UNAVAILABLE else SdkHookContract.STATUS_READY,
                )
            }
        }
        val provider = StubBridgeProvider().apply {
            attachInfo(
                baseContext,
                ProviderInfo().apply {
                    this.authority = authority
                    this.packageName = SdkHookContract.EXTENSION_PACKAGE_RELEASE
                },
            )
        }
        ShadowContentResolver.registerProviderInternal(authority, provider)

        val client = createReleaseClient(testScheduler, setOf(SdkHookContract.sha256Hex(extReleaseCert)))
        val reply = client.getStatus("com.target.app")
        assertThat(callCount).isEqualTo(2)
        assertThat(reply.status).isEqualTo(SdkHookExtensionStatus.Ready)
        assertThat(reply.maxPolicySchemaVersion).isEqualTo(SdkHookContract.POLICY_SCHEMA_VERSION_V1)
        assertThat(reply.bridgeResponded).isTrue()
    }

    @Test
    fun givenUpdatedExtensionReportingSchemaV2_whenGettingStatus_thenParsesMaxPolicySchemaVersion() = runTest {
        val authority = SdkHookContract.providerAuthority(SdkHookContract.EXTENSION_PACKAGE_RELEASE)
        installSignedPackage(SdkHookContract.EXTENSION_PACKAGE_RELEASE, extReleaseCert, authority)

        StubBridgeProvider.handler = { _, _ ->
            Bundle().apply {
                putInt(SdkHookContract.KEY_PROTOCOL_VERSION, SdkHookContract.PROTOCOL_VERSION)
                putInt(SdkHookContract.KEY_MAX_POLICY_SCHEMA_VERSION, SdkHookContract.POLICY_SCHEMA_VERSION)
                putInt(SdkHookContract.KEY_STATUS_CODE, SdkHookContract.STATUS_READY)
            }
        }
        val provider = StubBridgeProvider().apply {
            attachInfo(
                baseContext,
                ProviderInfo().apply {
                    this.authority = authority
                    this.packageName = SdkHookContract.EXTENSION_PACKAGE_RELEASE
                },
            )
        }
        ShadowContentResolver.registerProviderInternal(authority, provider)

        val client = createReleaseClient(testScheduler, setOf(SdkHookContract.sha256Hex(extReleaseCert)))
        val reply = client.getStatus("com.target.app")
        assertThat(reply.status).isEqualTo(SdkHookExtensionStatus.Ready)
        assertThat(reply.maxPolicySchemaVersion).isEqualTo(SdkHookContract.POLICY_SCHEMA_VERSION)
        assertThat(reply.bridgeResponded).isTrue()
    }

    @Test
    fun givenPendingScopeRequest_whenUserApproves_thenWaitsAndReturnsReady() = runTest {
        val methods = mutableListOf<String>()
        installTrustedBridge { method, _ ->
            methods += method
            when (methods.size) {
                1 -> outOfScopeReply(SdkHookContract.SCOPE_REQUEST_NONE)
                2, 3 -> outOfScopeReply(SdkHookContract.SCOPE_REQUEST_PENDING)
                else -> bridgeReply(SdkHookContract.STATUS_READY)
            }
        }

        val reply = createTrustedClient(testScheduler).requestScope("com.target.app")

        assertThat(reply.status).isEqualTo(SdkHookExtensionStatus.Ready)
        assertThat(methods).containsExactly(
            SdkHookContract.METHOD_GET_STATUS,
            SdkHookContract.METHOD_REQUEST_SCOPE,
            SdkHookContract.METHOD_GET_STATUS,
            SdkHookContract.METHOD_GET_STATUS,
        ).inOrder()
    }

    @Test
    fun givenPendingScopeRequest_whenRefusedOrIgnored_thenReturnsOutOfScope() = runTest {
        val client = createTrustedClient(testScheduler)
        installTrustedBridge { method, _ ->
            outOfScopeReply(
                if (method == SdkHookContract.METHOD_REQUEST_SCOPE) {
                    SdkHookContract.SCOPE_REQUEST_PENDING
                } else {
                    SdkHookContract.SCOPE_REQUEST_FAILED
                },
            )
        }
        val refused = client.requestScope("com.target.app")
        assertThat(refused.status).isEqualTo(SdkHookExtensionStatus.OutOfScope)
        assertThat(refused.scopeRequest).isEqualTo(ScopeRequestState.FAILED)

        StubBridgeProvider.handler = { _, _ -> outOfScopeReply(SdkHookContract.SCOPE_REQUEST_PENDING) }
        val startedAt = testScheduler.currentTime
        val ignored = client.requestScope("com.target.app")
        assertThat(ignored.status).isEqualTo(SdkHookExtensionStatus.OutOfScope)
        assertThat(testScheduler.currentTime - startedAt).isEqualTo(120_000L)
    }

    @Test
    fun givenOlderExtension_whenRequestingScope_thenReturnsItsStatusWithoutWaiting() = runTest {
        val methods = mutableListOf<String>()
        installTrustedBridge { method, _ ->
            methods += method
            bridgeReply(SdkHookContract.STATUS_OUT_OF_SCOPE)
        }

        val reply = createTrustedClient(testScheduler).requestScope("com.target.app")

        assertThat(reply.status).isEqualTo(SdkHookExtensionStatus.OutOfScope)
        assertThat(methods).containsExactly(SdkHookContract.METHOD_GET_STATUS)
        assertThat(testScheduler.currentTime).isEqualTo(0L)
    }

    @Test
    fun givenPendingScopeRequest_whenPolicyCannotBeRead_thenKeepsWaitingForTheAnswer() = runTest {
        var calls = 0
        installTrustedBridge { _, _ ->
            when (++calls) {
                1 -> outOfScopeReply(SdkHookContract.SCOPE_REQUEST_NONE)

                2 -> outOfScopeReply(SdkHookContract.SCOPE_REQUEST_PENDING)

                3 -> bridgeReply(SdkHookContract.STATUS_STORAGE_FAILED).apply {
                    putString(SdkHookContract.KEY_SCOPE_REQUEST_STATE, SdkHookContract.SCOPE_REQUEST_PENDING)
                }

                else -> bridgeReply(SdkHookContract.STATUS_READY)
            }
        }

        val reply = createTrustedClient(testScheduler).requestScope("com.target.app")

        assertThat(reply.status).isEqualTo(SdkHookExtensionStatus.Ready)
        assertThat(calls).isEqualTo(4)
    }

    private fun installTrustedBridge(handler: (String, Bundle?) -> Bundle?) {
        val authority = SdkHookContract.providerAuthority(SdkHookContract.EXTENSION_PACKAGE_RELEASE)
        installSignedPackage(SdkHookContract.EXTENSION_PACKAGE_RELEASE, extReleaseCert, authority)
        StubBridgeProvider.handler = handler
        val provider = StubBridgeProvider().apply {
            attachInfo(
                baseContext,
                ProviderInfo().apply {
                    this.authority = authority
                    this.packageName = SdkHookContract.EXTENSION_PACKAGE_RELEASE
                },
            )
        }
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    private fun bridgeReply(statusCode: Int) = Bundle().apply {
        putInt(SdkHookContract.KEY_PROTOCOL_VERSION, SdkHookContract.PROTOCOL_VERSION)
        putInt(SdkHookContract.KEY_STATUS_CODE, statusCode)
    }

    private fun outOfScopeReply(scopeRequest: String) = bridgeReply(SdkHookContract.STATUS_OUT_OF_SCOPE).apply {
        putString(SdkHookContract.KEY_SCOPE_REQUEST_STATE, scopeRequest)
    }

    private fun createTrustedClient(scheduler: TestCoroutineScheduler) = createReleaseClient(scheduler, setOf(SdkHookContract.sha256Hex(extReleaseCert)))

    private fun createReleaseClient(
        scheduler: TestCoroutineScheduler,
        trustedExtensionCerts: Set<String>,
    ): AndroidSdkHookExtensionClient {
        val wrapped = object : ContextWrapper(baseContext) {
            override fun getPackageName(): String = SdkHookContract.BLOCKER_PACKAGE_RELEASE
        }
        return AndroidSdkHookExtensionClient(
            context = wrapped,
            ioDispatcher = UnconfinedTestDispatcher(scheduler),
            trustedReleaseExtensionCerts = trustedExtensionCerts,
            retryDelayMs = 1L,
        )
    }

    private fun installSignedPackage(
        packageName: String,
        certBytes: ByteArray,
        providerAuthority: String? = null,
    ) {
        val pm = shadowOf(baseContext.packageManager)
        val pkgInfo = PackageInfo().apply {
            this.packageName = packageName
            this.signingInfo = SigningInfo().also {
                shadowOf(it).setSignatures(arrayOf(Signature(certBytes)))
            }
            if (providerAuthority != null) {
                this.providers = arrayOf(
                    ProviderInfo().apply {
                        this.packageName = packageName
                        this.name = StubBridgeProvider::class.java.name
                        this.authority = providerAuthority
                    },
                )
            }
        }
        pm.installPackage(pkgInfo)
    }
}

internal class StubBridgeProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = handler(method, extras)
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

    companion object {
        var handler: (String, Bundle?) -> Bundle? = { _, _ -> null }
    }
}
