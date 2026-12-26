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
import android.content.pm.ProviderInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Bundle
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.sdkhook.contract.BlockedSdkPolicy
import com.merxury.blocker.core.sdkhook.contract.SdkHookContract
import com.merxury.blocker.core.sdkhook.contract.buildPackageHookPolicy
import com.merxury.blocker.core.sdkhook.contract.encodePackageHookPolicy
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SdkHookBridgeProviderTest {
    private lateinit var context: Context
    private lateinit var connection: FrameworkConnection
    private val ownCertBytes = byteArrayOf(1, 2, 3, 4, 5)
    private val playCertBytes = byteArrayOf(9, 8, 7, 6, 5)
    private val untrustedCertBytes = byteArrayOf(42, 42, 42)
    private val apkIdentity = SdkHookContract.sha256Hex("runtime-target/1\nuid=10123\nbase.apk:123:456")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        connection = FrameworkConnection(registerListener = { _, _ -> })
        installSignedPackage(context.packageName, 10001, ownCertBytes)
        installSignedPackage(SdkHookContract.BLOCKER_PACKAGE_RELEASE, 10002, playCertBytes)
        installSignedPackage("com.attacker.app", 10003, untrustedCertBytes)
    }

    @Test
    fun givenUntrustedCaller_whenCallingBridge_thenReturnsUntrustedStatus() {
        val provider = createProvider(callingUid = 10003, callingPkg = "com.attacker.app")
        val reply = provider.call(
            SdkHookContract.METHOD_GET_STATUS,
            null,
            requestBundle("com.target.app"),
        )
        assertThat(reply.getInt(SdkHookContract.KEY_STATUS_CODE))
            .isEqualTo(SdkHookContract.STATUS_UNTRUSTED_CALLER)
    }

    @Test
    fun givenPlaySignedBlocker_whenServiceReadyAndInScope_thenSyncsAndClearsPolicyConsistently() {
        val service = FakeFrameworkService(scope = setOf("com.target.app"))
        connection.recordServiceBound(service, service)
        val provider = createProvider(
            callingUid = 10002,
            callingPkg = SdkHookContract.BLOCKER_PACKAGE_RELEASE,
            trustedReleaseCerts = setOf(SdkHookContract.sha256Hex(playCertBytes)),
        )

        val statusBefore = provider.call(
            SdkHookContract.METHOD_GET_STATUS,
            null,
            requestBundle("com.target.app"),
        )
        assertThat(statusBefore.getInt(SdkHookContract.KEY_STATUS_CODE))
            .isEqualTo(SdkHookContract.STATUS_READY)
        assertThat(statusBefore.getInt(SdkHookContract.KEY_MAX_POLICY_SCHEMA_VERSION))
            .isEqualTo(SdkHookContract.POLICY_SCHEMA_VERSION)
        assertThat(statusBefore.getBoolean(SdkHookContract.KEY_IN_SCOPE)).isTrue()
        assertThat(statusBefore.getString(SdkHookContract.KEY_POLICY_REVISION)).isNull()
        assertThat(statusBefore.getStringArrayList(SdkHookContract.KEY_BLOCKED_SDK_IDS)).isEmpty()

        val policy = buildPackageHookPolicy(
            targetPackage = "com.target.app",
            targetApkIdentity = apkIdentity,
            blockedSdks = listOf(
                BlockedSdkPolicy.exactAll("rule-24", listOf("method:Lcom/example/ads/Ads;->init()V")),
            ),
        )
        val syncReply = provider.call(
            SdkHookContract.METHOD_SYNC_POLICY,
            null,
            requestBundle("com.target.app").apply {
                putString(SdkHookContract.KEY_POLICY_JSON, encodePackageHookPolicy(policy))
            },
        )
        assertThat(syncReply.getInt(SdkHookContract.KEY_STATUS_CODE))
            .isEqualTo(SdkHookContract.STATUS_READY)
        assertThat(syncReply.getBoolean(SdkHookContract.KEY_SYNC_APPLIED)).isTrue()
        assertThat(syncReply.getString(SdkHookContract.KEY_POLICY_REVISION))
            .isEqualTo(policy.policyRevision)
        assertThat(syncReply.getStringArrayList(SdkHookContract.KEY_BLOCKED_SDK_IDS))
            .containsExactly("rule-24")

        val clearPolicy = buildPackageHookPolicy(
            targetPackage = "com.target.app",
            targetApkIdentity = "",
            blockedSdks = emptyList(),
        )
        val clearReply = provider.call(
            SdkHookContract.METHOD_SYNC_POLICY,
            null,
            requestBundle("com.target.app").apply {
                putString(SdkHookContract.KEY_POLICY_JSON, encodePackageHookPolicy(clearPolicy))
            },
        )
        assertThat(clearReply.getInt(SdkHookContract.KEY_STATUS_CODE))
            .isEqualTo(SdkHookContract.STATUS_READY)
        assertThat(clearReply.getBoolean(SdkHookContract.KEY_SYNC_APPLIED)).isTrue()
        assertThat(clearReply.getString(SdkHookContract.KEY_POLICY_REVISION)).isNull()
        assertThat(clearReply.getStringArrayList(SdkHookContract.KEY_BLOCKED_SDK_IDS)).isEmpty()
        assertThat(service.storage).isEmpty()
    }

    @Test
    fun givenFailedRemoteCommit_whenQueryingStatus_thenDoesNotAdvertiseUncommittedPolicy() {
        val service = FakeFrameworkService(scope = setOf("com.target.app"), commitResult = false)
        connection.recordServiceBound(service, service)
        val provider = createProvider(
            callingUid = 10002,
            callingPkg = SdkHookContract.BLOCKER_PACKAGE_RELEASE,
            trustedReleaseCerts = setOf(SdkHookContract.sha256Hex(playCertBytes)),
        )
        val policy = buildPackageHookPolicy(
            targetPackage = "com.target.app",
            targetApkIdentity = apkIdentity,
            blockedSdks = listOf(BlockedSdkPolicy.exactAll("rule-24", listOf("method:Lcom/example/ads/Ads;->init()V"))),
        )
        val failedSync = provider.call(
            SdkHookContract.METHOD_SYNC_POLICY,
            null,
            requestBundle("com.target.app").apply {
                putString(SdkHookContract.KEY_POLICY_JSON, encodePackageHookPolicy(policy))
            },
        )
        assertThat(failedSync.getInt(SdkHookContract.KEY_STATUS_CODE))
            .isEqualTo(SdkHookContract.STATUS_STORAGE_FAILED)
        assertThat(failedSync.getBoolean(SdkHookContract.KEY_SYNC_APPLIED)).isFalse()

        // Even though RemotePreferences mutated its local map, getStatus must report storage uncertain.
        val statusAfterFailure = provider.call(
            SdkHookContract.METHOD_GET_STATUS,
            null,
            requestBundle("com.target.app"),
        )
        assertThat(statusAfterFailure.getInt(SdkHookContract.KEY_STATUS_CODE))
            .isEqualTo(SdkHookContract.STATUS_STORAGE_FAILED)
        assertThat(statusAfterFailure.getString(SdkHookContract.KEY_POLICY_REVISION)).isNull()

        // A subsequent successful commit clears the uncertain state.
        service.commitResult = true
        val recoveredSync = provider.call(
            SdkHookContract.METHOD_SYNC_POLICY,
            null,
            requestBundle("com.target.app").apply {
                putString(SdkHookContract.KEY_POLICY_JSON, encodePackageHookPolicy(policy))
            },
        )
        assertThat(recoveredSync.getInt(SdkHookContract.KEY_STATUS_CODE))
            .isEqualTo(SdkHookContract.STATUS_READY)
        val statusAfterRecovery = provider.call(
            SdkHookContract.METHOD_GET_STATUS,
            null,
            requestBundle("com.target.app"),
        )
        assertThat(statusAfterRecovery.getInt(SdkHookContract.KEY_STATUS_CODE))
            .isEqualTo(SdkHookContract.STATUS_READY)
        assertThat(statusAfterRecovery.getString(SdkHookContract.KEY_POLICY_REVISION))
            .isEqualTo(policy.policyRevision)
    }

    @Test
    fun givenTargetOutOfScope_whenSyncingNonEmptyPolicy_thenRejectsButAllowsClear() {
        val service = FakeFrameworkService(scope = emptySet())
        connection.recordServiceBound(service, service)
        val provider = createProvider(
            callingUid = 10002,
            callingPkg = SdkHookContract.BLOCKER_PACKAGE_RELEASE,
            trustedReleaseCerts = setOf(SdkHookContract.sha256Hex(playCertBytes)),
        )
        val policy = buildPackageHookPolicy(
            targetPackage = "com.target.app",
            targetApkIdentity = apkIdentity,
            blockedSdks = listOf(BlockedSdkPolicy.exactAll("rule-24", listOf("method:Lcom/example/ads/Ads;->init()V"))),
        )
        val reply = provider.call(
            SdkHookContract.METHOD_SYNC_POLICY,
            null,
            requestBundle("com.target.app").apply {
                putString(SdkHookContract.KEY_POLICY_JSON, encodePackageHookPolicy(policy))
            },
        )
        assertThat(reply.getInt(SdkHookContract.KEY_STATUS_CODE))
            .isEqualTo(SdkHookContract.STATUS_OUT_OF_SCOPE)
        assertThat(reply.getBoolean(SdkHookContract.KEY_SYNC_APPLIED)).isFalse()
        assertThat(service.storage).isEmpty()

        val clearPolicy = buildPackageHookPolicy("com.target.app", "", emptyList())
        val clearReply = provider.call(
            SdkHookContract.METHOD_SYNC_POLICY,
            null,
            requestBundle("com.target.app").apply {
                putString(SdkHookContract.KEY_POLICY_JSON, encodePackageHookPolicy(clearPolicy))
            },
        )
        assertThat(clearReply.getInt(SdkHookContract.KEY_STATUS_CODE))
            .isEqualTo(SdkHookContract.STATUS_OUT_OF_SCOPE)
        assertThat(clearReply.getBoolean(SdkHookContract.KEY_SYNC_APPLIED)).isTrue()
        assertThat(clearReply.getString(SdkHookContract.KEY_POLICY_REVISION)).isNull()
    }

    @Test
    fun givenTargetLeftScope_whenSyncingPolicy_thenAcceptsOnlyFewerBlocks() {
        val service = FakeFrameworkService(scope = setOf("com.target.app"))
        connection.recordServiceBound(service, service)
        val provider = createTrustedProvider()
        assertThat(provider.syncBlocks("ads", "tracker").getBoolean(SdkHookContract.KEY_SYNC_APPLIED)).isTrue()
        service.scope = emptySet()

        val fewer = provider.syncBlocks("tracker")
        assertThat(fewer.getInt(SdkHookContract.KEY_STATUS_CODE)).isEqualTo(SdkHookContract.STATUS_OUT_OF_SCOPE)
        assertThat(fewer.getBoolean(SdkHookContract.KEY_SYNC_APPLIED)).isTrue()

        assertThat(provider.syncBlocks("ads", "tracker").getBoolean(SdkHookContract.KEY_SYNC_APPLIED)).isFalse()
        val status = provider.call(SdkHookContract.METHOD_GET_STATUS, null, requestBundle("com.target.app"))
        assertThat(status.getStringArrayList(SdkHookContract.KEY_BLOCKED_SDK_IDS)).containsExactly("tracker")
    }

    @Test
    fun givenUnsupportedApiVersion_whenGettingStatus_thenReturnsFrameworkUnavailable() {
        val legacy = FakeFrameworkService(apiVersion = 100, scope = setOf("com.target.app"))
        connection.recordServiceBound(legacy, legacy)
        val provider = createProvider(
            callingUid = 10002,
            callingPkg = SdkHookContract.BLOCKER_PACKAGE_RELEASE,
            trustedReleaseCerts = setOf(SdkHookContract.sha256Hex(playCertBytes)),
        )
        val reply = provider.call(
            SdkHookContract.METHOD_GET_STATUS,
            null,
            requestBundle("com.target.app"),
        )
        assertThat(reply.getInt(SdkHookContract.KEY_STATUS_CODE))
            .isEqualTo(SdkHookContract.STATUS_FRAMEWORK_UNAVAILABLE)
    }

    @Test
    fun givenMultipleFormattedReleaseCerts_whenParsingAllowlist_thenNormalizesAllValidFingerprints() {
        val fp1 = SdkHookContract.sha256Hex(playCertBytes)
        val fp2 = SdkHookContract.sha256Hex(ownCertBytes)
        val colonFormatted = fp1.chunked(2).joinToString(":").uppercase()
        val parsed = CallerAuthenticator.parseSha256Allowlist("$colonFormatted, invalid, $fp2")
        assertThat(parsed).containsExactly(fp1, fp2)
    }

    @Test
    fun givenV1AndV2Policies_whenSyncingThroughBridge_thenAcceptsBothSchemas() {
        val service = FakeFrameworkService(scope = setOf("com.target.app"))
        connection.recordServiceBound(service, service)
        val provider = createProvider(
            callingUid = 10002,
            callingPkg = SdkHookContract.BLOCKER_PACKAGE_RELEASE,
            trustedReleaseCerts = setOf(SdkHookContract.sha256Hex(playCertBytes)),
        )

        val v1Policy = buildPackageHookPolicy(
            targetPackage = "com.target.app",
            targetApkIdentity = apkIdentity,
            blockedSdks = listOf(BlockedSdkPolicy.exactAll("rule-24", listOf("method:Lcom/example/ads/Ads;->init()V"))),
            schemaVersion = SdkHookContract.POLICY_SCHEMA_VERSION_V1,
        )
        val v1Reply = provider.call(
            SdkHookContract.METHOD_SYNC_POLICY,
            null,
            requestBundle("com.target.app").apply {
                putString(SdkHookContract.KEY_POLICY_JSON, encodePackageHookPolicy(v1Policy))
            },
        )
        assertThat(v1Reply.getBoolean(SdkHookContract.KEY_SYNC_APPLIED)).isTrue()
        assertThat(v1Reply.getString(SdkHookContract.KEY_POLICY_REVISION)).isEqualTo(v1Policy.policyRevision)

        val v2Policy = buildPackageHookPolicy(
            targetPackage = "com.target.app",
            targetApkIdentity = apkIdentity,
            blockedSdks = listOf(BlockedSdkPolicy.anyPresent("rule-24", listOf("method:Lcom/example/ads/Ads;->init()V"))),
            schemaVersion = SdkHookContract.POLICY_SCHEMA_VERSION,
        )
        val v2Reply = provider.call(
            SdkHookContract.METHOD_SYNC_POLICY,
            null,
            requestBundle("com.target.app").apply {
                putString(SdkHookContract.KEY_POLICY_JSON, encodePackageHookPolicy(v2Policy))
            },
        )
        assertThat(v2Reply.getBoolean(SdkHookContract.KEY_SYNC_APPLIED)).isTrue()
        assertThat(v2Reply.getString(SdkHookContract.KEY_POLICY_REVISION)).isEqualTo(v2Policy.policyRevision)
    }

    @Test
    fun givenTargetOutOfScope_whenRequestingScope_thenReportsPendingUntilApproved() {
        val service = FakeFrameworkService(scope = emptySet())
        connection.recordServiceBound(service, service)
        val provider = createTrustedProvider()
        assertThat(provider.scopeRequestState()).isEqualTo(SdkHookContract.SCOPE_REQUEST_NONE)

        val sent = provider.requestScope()
        assertThat(sent.getInt(SdkHookContract.KEY_STATUS_CODE)).isEqualTo(SdkHookContract.STATUS_OUT_OF_SCOPE)
        assertThat(sent.getString(SdkHookContract.KEY_SCOPE_REQUEST_STATE)).isEqualTo(SdkHookContract.SCOPE_REQUEST_PENDING)
        assertThat(provider.scopeRequestState()).isEqualTo(SdkHookContract.SCOPE_REQUEST_PENDING)

        service.scopeAnswers.single().invoke(true)
        val granted = provider.call(SdkHookContract.METHOD_GET_STATUS, null, requestBundle("com.target.app"))
        assertThat(granted.getInt(SdkHookContract.KEY_STATUS_CODE)).isEqualTo(SdkHookContract.STATUS_READY)
        assertThat(granted.getString(SdkHookContract.KEY_SCOPE_REQUEST_STATE)).isEqualTo(SdkHookContract.SCOPE_REQUEST_NONE)

        // A target already in scope needs no prompt.
        assertThat(provider.requestScope().getInt(SdkHookContract.KEY_STATUS_CODE)).isEqualTo(SdkHookContract.STATUS_READY)
        assertThat(service.scopeAnswers).hasSize(1)
    }

    @Test
    fun givenRefusedScopeRequest_whenRequestingAgain_thenEarlierAnswersNoLongerCount() {
        val service = FakeFrameworkService(scope = emptySet())
        connection.recordServiceBound(service, service)
        val provider = createTrustedProvider()

        provider.requestScope()
        service.scopeAnswers.single().invoke(false)
        assertThat(provider.scopeRequestState()).isEqualTo(SdkHookContract.SCOPE_REQUEST_FAILED)

        provider.requestScope()
        assertThat(provider.scopeRequestState()).isEqualTo(SdkHookContract.SCOPE_REQUEST_PENDING)
        service.scopeAnswers.first().invoke(false)
        assertThat(provider.scopeRequestState()).isEqualTo(SdkHookContract.SCOPE_REQUEST_PENDING)
    }

    @Test
    fun givenFrameworkRejectsScopeRequests_whenRequestingScope_thenReportsFailureAtOnce() {
        val service = FakeFrameworkService(scope = emptySet(), acceptsScopeRequests = false)
        connection.recordServiceBound(service, service)

        val reply = createTrustedProvider().requestScope()

        assertThat(reply.getString(SdkHookContract.KEY_SCOPE_REQUEST_STATE)).isEqualTo(SdkHookContract.SCOPE_REQUEST_FAILED)
    }

    @Test
    fun givenUntrustedCaller_whenRequestingScope_thenSendsNoRequest() {
        val service = FakeFrameworkService(scope = emptySet())
        connection.recordServiceBound(service, service)
        val provider = createProvider(callingUid = 10003, callingPkg = "com.attacker.app")

        assertThat(provider.requestScope().getInt(SdkHookContract.KEY_STATUS_CODE))
            .isEqualTo(SdkHookContract.STATUS_UNTRUSTED_CALLER)
        assertThat(service.scopeAnswers).isEmpty()
    }

    private fun SdkHookBridgeProvider.syncBlocks(vararg sdkIds: String): Bundle {
        val policy = buildPackageHookPolicy(
            targetPackage = "com.target.app",
            targetApkIdentity = apkIdentity,
            blockedSdks = sdkIds.map { BlockedSdkPolicy.exactAll(it, listOf("method:Lcom/example/$it/Sdk;->init()V")) },
        )
        val extras = requestBundle("com.target.app").apply {
            putString(SdkHookContract.KEY_POLICY_JSON, encodePackageHookPolicy(policy))
        }
        return checkNotNull(call(SdkHookContract.METHOD_SYNC_POLICY, null, extras))
    }

    private fun SdkHookBridgeProvider.requestScope(): Bundle = call(SdkHookContract.METHOD_REQUEST_SCOPE, null, requestBundle("com.target.app"))

    private fun SdkHookBridgeProvider.scopeRequestState(): String? = call(SdkHookContract.METHOD_GET_STATUS, null, requestBundle("com.target.app"))
        .getString(SdkHookContract.KEY_SCOPE_REQUEST_STATE)

    private fun createTrustedProvider() = createProvider(
        callingUid = 10002,
        callingPkg = SdkHookContract.BLOCKER_PACKAGE_RELEASE,
        trustedReleaseCerts = setOf(SdkHookContract.sha256Hex(playCertBytes)),
    )

    private fun createProvider(
        callingUid: Int,
        callingPkg: String,
        trustedReleaseCerts: Set<String> = emptySet(),
    ): SdkHookBridgeProvider {
        val authenticator = CallerAuthenticator(
            expectedBlockerPackage = SdkHookContract.BLOCKER_PACKAGE_RELEASE,
            trustedReleaseCertSha256s = trustedReleaseCerts,
            isDebugBuild = false,
            myUserHandle = { Process.myUserHandle() },
            userHandleForUid = { Process.myUserHandle() },
        )
        val provider = SdkHookBridgeProvider(
            framework = connection,
            authenticator = authenticator,
            waitTimeoutMs = 10L,
            callingUidProvider = { callingUid },
            callingPackageProvider = { callingPkg },
            isMainThread = { false },
        )
        val info = ProviderInfo().apply {
            authority = SdkHookContract.providerAuthority(context.packageName)
            packageName = context.packageName
        }
        provider.attachInfo(context, info)
        return provider
    }

    private fun requestBundle(targetPackage: String): Bundle = Bundle().apply {
        putInt(SdkHookContract.KEY_PROTOCOL_VERSION, SdkHookContract.PROTOCOL_VERSION)
        putString(SdkHookContract.KEY_TARGET_PACKAGE, targetPackage)
    }

    private fun installSignedPackage(packageName: String, uid: Int, certBytes: ByteArray) {
        val pm = shadowOf(context.packageManager)
        val pkgInfo = PackageInfo().apply {
            this.packageName = packageName
            this.signingInfo = SigningInfo().also {
                shadowOf(it).setSignatures(arrayOf(Signature(certBytes)))
            }
        }
        pm.installPackage(pkgInfo)
        pm.setPackagesForUid(uid, packageName)
    }
}
