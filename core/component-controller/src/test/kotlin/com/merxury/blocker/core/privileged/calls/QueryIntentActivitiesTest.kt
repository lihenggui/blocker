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

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.UserInfo
import android.os.Build
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.privileged.CallFailure
import com.merxury.blocker.core.model.privileged.CallResult
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.privileged.UnavailableReason
import com.merxury.blocker.core.model.share.ResolutionContext
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.model.system.ReadResult
import com.merxury.blocker.core.model.system.ResolvedActivityMatch
import com.merxury.blocker.core.model.system.getOrNull
import com.merxury.blocker.core.privileged.ChannelActivityResolver
import com.merxury.blocker.core.privileged.FakeSystemServices
import com.merxury.blocker.core.privileged.PrivilegedCall
import com.merxury.blocker.core.privileged.PrivilegedExecutor
import com.merxury.blocker.core.system.ActivityQueryResult
import com.merxury.blocker.core.system.ActivityResolver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class QueryIntentActivitiesTest {

    @Test
    fun givenResolveInfosWithAliasDuplicatesAndMalformedTarget_whenRunningCall_thenTrimsAndFiltersSafely() {
        val services = FakeSystemServices()
        val user = UserId(10)
        services.userManager.users += UserInfo(10, "Work", 0)

        val valid = resolveInfo("com.example.a", ".ShareAlias", target = ".Main", label = "Share A")
        val duplicate = resolveInfo("com.example.a", "com.example.a.ShareAlias", target = ".Main", label = "Dup")
        val malformedTarget = resolveInfo("com.example.b", ".BadAlias", target = "@1234", label = "Bad")
        services.packageManager.queryResults[10] = listOf(valid, duplicate, malformedTarget)

        val call = QueryIntentActivities(
            action = Intent.ACTION_SEND,
            mimeType = "text/plain",
            categories = emptyList(),
            flags = PackageManager.MATCH_DEFAULT_ONLY,
            user = user,
        )
        assertThat(call.needsPrivilegedProcess).isFalse()
        assertThat(call.retryable).isTrue()

        val result = call.run(services)

        assertThat(services.packageManager.lastQueryWasLongFlags).isTrue()
        assertThat(result).hasSize(1)
        val model = result.single().toModel()!!
        assertThat(model.id).isEqualTo(ComponentId("com.example.a", "com.example.a.ShareAlias"))
        assertThat(model.aliasTarget).isEqualTo(ComponentId("com.example.a", "com.example.a.Main"))
        assertThat(model.nonLocalizedLabel).isEqualTo("Share A")
        assertThat(model.user).isEqualTo(user)
    }

    @Test
    fun givenNoSuchMethodErrorOnLongOverload_whenQuerying_thenFallsBackViaReflection() {
        val services = FakeSystemServices()
        val item = resolveInfo("com.example.a", ".Share")
        services.packageManager.queryResults[0] = listOf(item)
        services.packageManager.failFirstLongQueryIntentActivities = true

        val call = QueryIntentActivities(Intent.ACTION_SEND, null, emptyList(), PackageManager.MATCH_DEFAULT_ONLY, UserId(0))
        val raw = call.query(
            pm = services.packageManager,
            intent = Intent(Intent.ACTION_SEND),
            resolvedType = null,
            flags = PackageManager.MATCH_DEFAULT_ONLY,
            userId = 0,
            sdk = Build.VERSION_CODES.TIRAMISU,
        )

        assertThat(services.packageManager.lastQueryWasLongFlags).isTrue()
        assertThat(raw).containsExactly(item)
    }

    @Test
    fun givenOwnUserAndWorkUser_whenResolvingViaChannelResolver_thenUsesLocalForOwnAndChannelForWork() = runTest {
        val own = UserId(0)
        val work = UserId(10)
        val localMatch = ResolvedActivityMatch(
            id = ComponentId("com.example.local", "com.example.local.Share"),
            user = own,
            aliasTarget = null,
            exported = true,
            permission = null,
            labelRes = 0,
            iconRes = 0,
            nonLocalizedLabel = "Local",
            resolvePackageName = null,
        )
        val workMatch = ParcelableActivityMatch.fromModel(
            localMatch.copy(id = ComponentId("com.example.work", "com.example.work.Share"), user = work),
        )
        val localResolver = object : ActivityResolver {
            override suspend fun queryActivities(
                action: String,
                mimeType: String?,
                categories: Set<String>,
                flags: Int,
                user: UserId,
            ): ReadResult<ActivityQueryResult> = ReadResult.Success(
                ActivityQueryResult(listOf(localMatch), ResolutionContext.LOCAL_PM),
            )
        }
        val executor = FakePrivilegedExecutor(
            stateFlow = MutableStateFlow(ChannelState.Unavailable(UnavailableReason.DENIED)),
            handler = { CallResult.Success(listOf(workMatch)) },
        )
        val resolver = ChannelActivityResolver(executor, localResolver, own)

        // Own user always uses local fast path even when channel is unavailable.
        val ownResult = resolver.queryActivities(Intent.ACTION_SEND, "*/*", user = own).getOrNull()!!
        assertThat(ownResult.context).isEqualTo(ResolutionContext.LOCAL_PM)
        assertThat(ownResult.matches).containsExactly(localMatch)
        assertThat(executor.calls).isEmpty()

        // Work user fails with UserNotReachable while channel is unavailable.
        assertThat(resolver.queryActivities(Intent.ACTION_SEND, "*/*", user = work))
            .isEqualTo(ReadResult.Failure(ReadFailure.UserNotReachable(work)))

        // Work user routes through privileged channel once ready.
        executor.stateFlow.value = ChannelState.Ready(PrivilegedIdentity.ROOT)
        val workResult = resolver.queryActivities(Intent.ACTION_SEND, "*/*", user = work).getOrNull()!!
        assertThat(workResult.context).isEqualTo(ResolutionContext.PRIVILEGED_PM)
        assertThat(workResult.matches.single().id).isEqualTo(ComponentId("com.example.work", "com.example.work.Share"))
    }

    private fun resolveInfo(
        pkg: String,
        name: String,
        target: String? = null,
        label: String? = null,
    ) = ResolveInfo().apply {
        nonLocalizedLabel = label
        activityInfo = ActivityInfo().apply {
            packageName = pkg
            this.name = name
            targetActivity = target
            exported = true
        }
    }

    private class FakePrivilegedExecutor(
        val stateFlow: MutableStateFlow<ChannelState>,
        val handler: (PrivilegedCall<*>) -> CallResult<Any?>,
    ) : PrivilegedExecutor {
        val calls = mutableListOf<PrivilegedCall<*>>()
        override suspend fun checkedState(): ChannelState = stateFlow.value

        @Suppress("UNCHECKED_CAST")
        override suspend fun <R> execute(call: PrivilegedCall<R>): CallResult<R> {
            calls += call
            return handler(call) as CallResult<R>
        }

        @Suppress("UNCHECKED_CAST")
        override suspend fun <R> executeIfReady(call: PrivilegedCall<R>): CallResult<R> {
            if (stateFlow.value !is ChannelState.Ready) return CallResult.Failure(CallFailure.ChannelUnavailable)
            calls += call
            return handler(call) as CallResult<R>
        }
    }
}
