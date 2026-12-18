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

import com.merxury.blocker.core.model.sdk.SdkEntryPoint
import com.merxury.blocker.core.model.sdk.SdkHookEligibility
import com.merxury.blocker.core.model.sdk.SdkMatch
import com.merxury.blocker.core.sdkhook.contract.parseHookableEntryPoint

/**
 * Evaluates whether [match] satisfies the conservative Phase 4 SDK initialization hook contract.
 *
 * An SDK is [SdkHookEligibility.Supported] only when startup metadata was readable, at least one
 * startup entry point was observed, and **every** observed startup entry point is concrete and
 * accepted by [parseHookableEntryPoint].
 */
fun evaluateSdkHookEligibility(match: SdkMatch): SdkHookEligibility {
    if (!match.startupMetadataReadable) return SdkHookEligibility.MetadataIncomplete
    if (match.initialization.isEmpty()) return SdkHookEligibility.Unsupported

    val canonicalEntries = mutableListOf<String>()
    for (init in match.initialization) {
        if (!init.concrete) return SdkHookEligibility.Unsupported
        val canonical = init.entryPoint.toCanonicalEntryPoint()
        if (parseHookableEntryPoint(canonical) == null) {
            return SdkHookEligibility.Unsupported
        }
        canonicalEntries += canonical
    }
    return SdkHookEligibility.Supported(canonicalEntries.distinct().sorted())
}

internal fun SdkEntryPoint.toCanonicalEntryPoint(): String = when (this) {
    is SdkEntryPoint.StaticMethod -> "method:$descriptor"
    is SdkEntryPoint.InstanceMethod -> "instance:$descriptor"
    is SdkEntryPoint.Provider -> "component:provider:$className"
    is SdkEntryPoint.Initializer -> "initializer:$className"
}
