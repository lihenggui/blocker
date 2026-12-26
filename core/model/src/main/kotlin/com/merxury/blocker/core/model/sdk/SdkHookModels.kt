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

/** Target resolution strategy for one group of SDK initialization entry points. */
enum class SdkHookTargetMode {
    /** Every entry point in the group was statically verified and must resolve atomically. */
    EXACT_ALL,

    /** Each candidate entry point present at runtime is hooked independently. */
    ANY_PRESENT,
}

/** One group of canonical SDK initialization entry points and its resolution strategy. */
data class SdkHookTargetGroup(
    val mode: SdkHookTargetMode,
    val entryPoints: List<String>,
)

/**
 * Whether an identified [SdkMatch] has a safely hookable set of initialization entry points.
 */
sealed interface SdkHookEligibility {
    /**
     * Supported for initialization control via one or more canonical target [groups].
     *
     * [verified] is true when entry points were verified directly against the app's DEX/manifest
     * (`EXACT_ALL`), and false when derived as runtime candidates (`ANY_PRESENT`).
     */
    data class Supported(
        val groups: List<SdkHookTargetGroup>,
        val verified: Boolean = true,
    ) : SdkHookEligibility {
        val entryPoints: List<String>
            get() = groups.flatMap { it.entryPoints }

        companion object {
            fun exactAll(entryPoints: List<String>): Supported = Supported(
                groups = listOf(SdkHookTargetGroup(SdkHookTargetMode.EXACT_ALL, entryPoints)),
                verified = true,
            )

            fun anyPresent(entryPoints: List<String>): Supported = Supported(
                groups = listOf(SdkHookTargetGroup(SdkHookTargetMode.ANY_PRESENT, entryPoints)),
                verified = false,
            )
        }
    }

    /** No safe hookable startup paths are available for this match. */
    data object Unsupported : SdkHookEligibility

    /** Startup metadata could not be read reliably; withhold the switch rather than guessing. */
    data object MetadataIncomplete : SdkHookEligibility
}

/** Availability and readiness state of the Blocker Extension Pack for the current app. */
sealed interface SdkHookExtensionStatus {
    data object Unknown : SdkHookExtensionStatus
    data object NotInstalled : SdkHookExtensionStatus
    data object BridgeUnavailable : SdkHookExtensionStatus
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
    /** Saved. Takes effect after the app restarts. */
    data object Applied : SdkHookToggleResult

    /** Saved. The app is not running, so it takes effect on the next start. */
    data object AppliedToStoppedApp : SdkHookToggleResult
    data class BlockedByStatus(val status: SdkHookExtensionStatus) : SdkHookToggleResult
    data object StaleScan : SdkHookToggleResult
    data object UnsupportedSdk : SdkHookToggleResult
    data object Failed : SdkHookToggleResult
}
