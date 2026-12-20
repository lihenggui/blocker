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

package com.merxury.blocker.core.ui

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

val LocalSnackbarHostState = compositionLocalOf<SnackbarHostState> {
    error("SnackbarHostState state should be initialized at runtime")
}

private class TrackedSnackbarVisuals(
    override val message: String,
    override val actionLabel: String?,
    override val withDismissAction: Boolean,
    override val duration: SnackbarDuration,
) : SnackbarVisuals

/**
 * Shows a snackbar on [this] host and invokes [onShown] once it finishes or is cancelled after
 * becoming visible. If cancelled while still waiting behind another snackbar on the same host,
 * [onShown] is not called so the unseen message remains pending.
 */
suspend fun SnackbarHostState.showTrackedSnackbar(
    message: String,
    actionLabel: String? = null,
    withDismissAction: Boolean = false,
    duration: SnackbarDuration = if (actionLabel == null) SnackbarDuration.Short else SnackbarDuration.Indefinite,
    onAction: () -> Unit = {},
    onShown: () -> Unit,
): SnackbarResult = coroutineScope {
    val visuals = TrackedSnackbarVisuals(
        message = message,
        actionLabel = actionLabel,
        withDismissAction = withDismissAction,
        duration = duration,
    )
    var displayed = false
    val observer = launch(start = CoroutineStart.UNDISPATCHED) {
        snapshotFlow { currentSnackbarData?.visuals === visuals }
            .collect { visible ->
                if (visible) displayed = true
            }
    }
    try {
        val result = showSnackbar(visuals)
        displayed = true
        if (result == SnackbarResult.ActionPerformed) onAction()
        result
    } finally {
        observer.cancel()
        if (displayed) onShown()
    }
}
