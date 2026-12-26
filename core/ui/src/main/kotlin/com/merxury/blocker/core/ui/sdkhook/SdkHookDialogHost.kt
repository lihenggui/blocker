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

package com.merxury.blocker.core.ui.sdkhook

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The Extension Pack dialog of a screen. Changes take turns using it, so an open [dialog] always
 * belongs to the change being made and stays until the user has dealt with it.
 *
 * Use it from the main thread only.
 */
class SdkHookDialogHost<D : Any> {
    val dialog = MutableStateFlow<D?>(null)
    private val turn = Mutex()

    /** Runs [block] once no other change runs and no dialog is open, except one that [isOwn]. */
    suspend fun inTurn(isOwn: (D) -> Boolean = { false }, block: suspend () -> Unit) {
        val isFree = { open: D? -> open == null || isOwn(open) }
        while (true) {
            // Waits without the turn, which the buttons of the open dialog may need.
            dialog.first(isFree)
            turn.withLock {
                if (isFree(dialog.value)) return block()
            }
        }
    }

    /** Shows [waiting] while [request] runs. Closing the dialog cancels [request] and returns null. */
    suspend fun <R : Any> showWhile(waiting: D, request: suspend () -> R): R? {
        dialog.value = waiting
        return try {
            merge(
                flow<R?> { emit(request()) },
                dialog.filter { it != waiting }.map { null },
            ).first()
        } finally {
            dialog.compareAndSet(waiting, null)
        }
    }
}
