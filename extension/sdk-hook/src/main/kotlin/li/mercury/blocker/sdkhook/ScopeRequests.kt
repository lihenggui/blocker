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

import com.merxury.blocker.core.sdkhook.contract.SdkHookContract
import java.util.concurrent.ConcurrentHashMap

/**
 * The latest scope request of each target package. Kept in memory only: the framework stores an
 * approval itself, so a restarted process reads it from the module scope.
 */
internal class ScopeRequests {
    private class Attempt {
        @Volatile
        var failed = false
    }

    private val attempts = ConcurrentHashMap<String, Attempt>()

    /**
     * Sends a new request, even while an earlier one waits, as its notification may be gone by now.
     * An answer to the earlier one no longer changes [stateOf].
     */
    fun submit(targetPackage: String, service: FrameworkService) {
        val attempt = Attempt()
        attempts[targetPackage] = attempt
        val sent = service.requestScope(targetPackage) { approved ->
            if (approved) attempts.remove(targetPackage, attempt) else attempt.failed = true
        }
        if (!sent) attempt.failed = true
    }

    fun stateOf(targetPackage: String): String = when (attempts[targetPackage]?.failed) {
        null -> SdkHookContract.SCOPE_REQUEST_NONE
        false -> SdkHookContract.SCOPE_REQUEST_PENDING
        true -> SdkHookContract.SCOPE_REQUEST_FAILED
    }
}
