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

package com.merxury.blocker.core.ui.component

/**
 * Tells when a row has seen its cached state catch up with the switch request it shows, so the
 * request can go, see [SwitchRequests.settle].
 *
 * Matching alone is not enough: a row behind an earlier change can show the requested state by
 * chance. So each request that starts while the row is shown takes the row's cached state as its
 * starting point, and the request settles once that state has moved and reached what was read
 * back. A request that had already ended when the row first showed it settles as soon as the
 * cache shows the same, since the row cannot have seen it move.
 *
 * One tracker serves one row; use it from the main thread.
 */
internal class SettleTracker {
    private var seen: SwitchRequest? = null
    private var startState: Boolean? = null
    private var moved = false

    /** Whether [request], shown over the cached state [cached], can settle now. */
    fun canSettle(request: SwitchRequest?, cached: Boolean): Boolean {
        if (request == null) {
            seen = null
            startState = null
            moved = false
            return false
        }
        val firstSight = startState == null
        if (firstSight || (request != seen && !request.ended)) {
            startState = cached
            moved = false
        }
        seen = request
        if (cached != startState) moved = true
        val caughtUp = moved || (firstSight && request.ended)
        return request.ended && caughtUp && request.target == cached
    }
}
