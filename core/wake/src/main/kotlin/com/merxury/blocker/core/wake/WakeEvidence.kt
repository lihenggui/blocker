// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.wake

const val WAKE_START_INFO = "ApplicationStartInfo"

const val WAKE_START_INFO_SOURCE = "START_INFO"

/** Timestamp clock of a start-info record: `uptime` (CLOCK_MONOTONIC) or `elapsed` (with deep sleep). */
const val WAKE_START_INFO_CLOCK = "clock"

/**
 * How much later than its recorded elapsed time an `uptime` record may have happened: the deep sleep
 * between the previous read of this boot (or boot) and this read. Zero for `elapsed` records.
 */
const val WAKE_START_INFO_SLEEP = "sleep_ns"

/** One snapshot of the apps that may not show notifications: attribute "apps" lists them as `package/uid`. */
const val WAKE_NOTIFICATIONS_OFF = "NotificationsOff"

/** Snapshots of visible overlay packages and app UIDs with started, unmuted audio tracks. */
const val WAKE_OVERLAY_WINDOWS = "OverlayWindow"
const val WAKE_AUDIO_PLAYBACK = "AudioPlayback"
const val WAKE_DEVICE_ADMIN = "DeviceAdmin"
