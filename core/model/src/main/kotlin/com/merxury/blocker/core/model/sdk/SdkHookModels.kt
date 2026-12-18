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

package com.merxury.blocker.core.model.sdk

/**
 * Whether an identified [SdkMatch] has a complete, conservatively hookable set of initialization
 * entry points in Phase 4.
 */
sealed interface SdkHookEligibility {
    /** Every observed startup entry point is concrete and accepted by the Phase 4 hook contract. */
    data class Supported(val entryPoints: List<String>) : SdkHookEligibility

    /** No observed startup paths, or at least one observed startup path is not safely hookable. */
    data object Unsupported : SdkHookEligibility

    /** Startup metadata could not be read reliably; withhold the switch rather than guessing. */
    data object MetadataIncomplete : SdkHookEligibility
}

/** Availability and readiness state of the Blocker Extension Pack for the current app. */
sealed interface SdkHookExtensionStatus {
    data object Unknown : SdkHookExtensionStatus
    data object NotInstalled : SdkHookExtensionStatus
    data object NotActive : SdkHookExtensionStatus
    data object OutOfScope : SdkHookExtensionStatus
    data object Ready : SdkHookExtensionStatus
    data object RemotePrefsUnavailable : SdkHookExtensionStatus
    data object Untrusted : SdkHookExtensionStatus
    data object Incompatible : SdkHookExtensionStatus
    data object UnsupportedProfile : SdkHookExtensionStatus
    data object StorageFailed : SdkHookExtensionStatus
}

/** Per-app SDK initialization hook state observed by the UI. */
data class SdkHookAppState(
    val status: SdkHookExtensionStatus = SdkHookExtensionStatus.Unknown,
    val blockedSdkIds: Set<String> = emptySet(),
    val pendingSdkIds: Set<String> = emptySet(),
)

/** Outcome of an explicit user toggle of one SDK's initialization switch. */
sealed interface SdkHookToggleResult {
    data object Applied : SdkHookToggleResult
    data class BlockedByStatus(val status: SdkHookExtensionStatus) : SdkHookToggleResult
    data object StaleScan : SdkHookToggleResult
    data object UnsupportedSdk : SdkHookToggleResult
    data object Failed : SdkHookToggleResult
}
