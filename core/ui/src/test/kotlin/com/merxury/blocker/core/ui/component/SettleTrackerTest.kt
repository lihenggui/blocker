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

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class SettleTrackerTest {
    private val tracker = SettleTracker()
    private val blocking = SwitchRequest(target = false)
    private val blocked = SwitchRequest(target = false, ended = true)
    private val enabling = SwitchRequest(target = true)
    private val enabled = SwitchRequest(target = true, ended = true)

    @Test
    fun givenRequestTurnedOnScreen_whenTheCacheCatchesUp_thenItSettles() {
        assertThat(tracker.canSettle(blocking, cached = true)).isFalse()
        assertThat(tracker.canSettle(blocked, cached = true)).isFalse()

        assertThat(tracker.canSettle(blocked, cached = false)).isTrue()
    }

    @Test
    fun givenRowBehindAnEarlierChange_whenTheNextRequestEndsOnItsState_thenItWaitsForTheCacheToMove() {
        // Blocked, then enabled again before the row showed the block.
        tracker.canSettle(blocking, cached = true)
        tracker.canSettle(blocked, cached = true)
        tracker.canSettle(enabling, cached = true)

        assertThat(tracker.canSettle(enabled, cached = true)).isFalse()
        assertThat(tracker.canSettle(enabled, cached = false)).isFalse()
        assertThat(tracker.canSettle(enabled, cached = true)).isTrue()
    }

    @Test
    fun givenThirdRequest_whenTheRowStillShowsAnOlderSnapshot_thenItWaitsForItsOwnChange() {
        tracker.canSettle(blocking, cached = true)
        tracker.canSettle(blocked, cached = true)
        tracker.canSettle(enabling, cached = true)
        tracker.canSettle(enabled, cached = true)
        // The first block reaches the row while the third request runs.
        tracker.canSettle(enabled, cached = false)
        tracker.canSettle(blocking, cached = false)

        assertThat(tracker.canSettle(blocked, cached = false)).isFalse()
        assertThat(tracker.canSettle(blocked, cached = true)).isFalse()
        assertThat(tracker.canSettle(blocked, cached = false)).isTrue()
    }

    @Test
    fun givenRequestThatEndedBeforeTheRowAppeared_whenTheCacheShowsTheSame_thenItSettlesAtOnce() {
        assertThat(tracker.canSettle(blocked, cached = false)).isTrue()
    }

    @Test
    fun givenRequestThatEndedBeforeTheRowAppeared_whenTheCacheLagsBehind_thenItWaitsForTheCache() {
        assertThat(tracker.canSettle(blocked, cached = true)).isFalse()

        assertThat(tracker.canSettle(blocked, cached = false)).isTrue()
    }

    @Test
    fun givenRunningRequest_whenTheCacheShowsItsTarget_thenItDoesNotSettleBeforeItEnds() {
        tracker.canSettle(blocking, cached = true)

        assertThat(tracker.canSettle(blocking, cached = false)).isFalse()
        assertThat(tracker.canSettle(blocked, cached = false)).isTrue()
    }

    @Test
    fun givenRequestGone_whenANewOneStarts_thenItStartsFromTheCacheShownThen() {
        tracker.canSettle(blocking, cached = true)
        tracker.canSettle(null, cached = false)

        tracker.canSettle(enabling, cached = false)

        assertThat(tracker.canSettle(enabled, cached = false)).isFalse()
        assertThat(tracker.canSettle(enabled, cached = true)).isTrue()
    }
}
