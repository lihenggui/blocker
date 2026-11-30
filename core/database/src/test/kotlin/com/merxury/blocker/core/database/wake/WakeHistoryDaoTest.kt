// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.database.wake

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.wake.SYSTEM_WAKE_EVENTS
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class WakeHistoryDaoTest {
    @Test fun givenPartialIdentity_whenRefreshing_thenSignaturesAreFilledAndManifestIsRetained() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), WakeHistoryDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val dao = db.history()
            val row = WakeIdentity(10012, "pkg", "version", 1, "", "[]", 1, 2)
            dao.index(listOf(row))
            dao.index(listOf(row.copy(signatures = "signer", components = "[123]", lastSeen = 3)))
            val identity = dao.identities(1).single()
            assertThat(identity.components).isEmpty()
            assertThat(identity.signatures).isEqualTo("signer")
            dao.index(listOf(identity.copy(lastSeen = 4)))
            db.openHelper.readableDatabase.query("SELECT components,lastSeen FROM WakeIdentity").use {
                assertThat(it.moveToFirst()).isTrue()
                assertThat(it.getString(0)).isEqualTo("[123]")
                assertThat(it.getLong(1)).isEqualTo(4)
            }
        } finally {
            db.close()
        }
    }

    @Test fun givenBidirectionalRequests_whenQueryingRecurringPeers_thenTwoColdStartsEachWayAreRequired() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), WakeHistoryDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val dao = db.history()
            val forward = WakeRecord("a", "b", 10, 10, "statsd", "ServiceRequestEventReported", 10123, 10124, "client", "target", ".Service", null, 3, null, null, "{}")
            val reverse = forward.copy(id = "c", callerUid = 10124, targetUid = 10123, callerPackage = "target", targetPackage = "client")
            val requests = listOf(forward, forward.copy(id = "b"), reverse, reverse.copy(id = "d"), reverse.copy(id = "warm", startType = 1))
            val starts = requests.map { it.copy(id = it.id + "start", kind = "ProcessStartTime") }
            dao.importRecords(requests + starts, 0)
            val links = requests.map { WakeRelation(it.id, it.id + "start", "MATCHING_CALLER") }
            dao.putRelations(links.filter { it.requestId != "d" })
            assertThat(dao.recurringPeers().first()).isEmpty()
            dao.putRelations(links)
            assertThat(dao.recurringPeers().first().single()).isEqualTo(WakeReciprocalPair("client", "target", 2, 2))
            dao.replaceRelations(requests.map { it.id }, links, listOf(WakeContinuation("c", "a")))
            assertThat(dao.chains().first().single().middle).isEqualTo("target")
            dao.replaceRelations(requests.map { it.id }, emptyList(), emptyList())
            assertThat(dao.chains().first()).isEmpty()
        } finally {
            db.close()
        }
    }

    @Test fun givenManyRelations_whenReplacingThem_thenDeletesRespectSqliteBindLimit() = runTest {
        val sizes = mutableListOf<Int>()
        val callback = RoomDatabase.QueryCallback { sql, args ->
            if (sql.startsWith("DELETE FROM WakeContinuation WHERE incoming IN")) sizes.add(args.size)
        }
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), WakeHistoryDatabase::class.java)
            .setQueryCallback(callback, Runnable::run).allowMainThreadQueries().build()
        try {
            db.history().replaceRelations((1..700).map(Int::toString), emptyList(), emptyList())
            assertThat(sizes.sum()).isEqualTo(1400)
            assertThat(sizes.max()).isAtMost(999)
        } finally {
            db.close()
        }
    }

    @Test fun givenBindingSnapshots_whenSelectingProtectionEvidence_thenOnlyServiceRecordsWithActionsQualify() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), WakeHistoryDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val dao = db.history()
            val binding = WakeRecord("binding", "boot", 10, 10, "SERVICES", "HeldConnection", 10111, 10122, "a", "b", "b.Service", "peer.WAKE", null, null, null, "{}")
            dao.insertRecords(listOf(binding, binding.copy(id = "provider", source = "PROVIDERS"), binding.copy(id = "unknown", action = null)))

            assertThat(dao.componentRequests(10)).containsExactly(binding)
        } finally {
            db.close()
        }
    }

    @Test fun givenMixedEventSources_whenQueryingComponentStarts_thenOnlyVerifiedSystemEventsQualify() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), WakeHistoryDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val dao = db.history()
            val old = WakeRecord("old", "boot", 4, 1000, "EVENTS", "am_proc_start", null, 10124, null, "pkg", ".Service", null, null, 5, "pkg", "{}")
            dao.insertRecords(listOf(old, old.copy(id = "uptime", source = "EVENTS/system"), old.copy(id = "verified", source = SYSTEM_WAKE_EVENTS)))
            assertThat(dao.componentRequests(0).map { it.id }).containsExactly("verified")
        } finally {
            db.close()
        }
    }

    @Test fun givenOverlappingReports_whenReimportingAfterExpiry_thenTotalsCountEachEventOnce() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), WakeHistoryDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val dao = db.history()
            val event = WakeRecord(
                "a", "boot", 4, 1000, "statsd", "ServiceRequestEventReported", 10123, 10124,
                "client", "target", ".Service", "action", 3, null, null, "{}",
            )
            dao.importRecords(listOf(event, event), 0)
            assertThat(dao.paths().first().single().requests).isEqualTo(1)
            dao.expire(1001)
            dao.importRecords(listOf(event), 0)
            assertThat(dao.totals().first().single().count).isEqualTo(1)
            assertThat(dao.recent().first()).isEmpty()
        } finally {
            db.close()
        }
    }

    @Test fun givenPeriodicSnapshotsAndReplays_whenImporting_thenHeldConnectionsDeduplicateWithoutInflatingTotalsOrImportedIds() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), WakeHistoryDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val dao = db.history()
            val hour = 60L * 60 * 1_000L
            val baseWall = 100 * hour
            val intent = WakeRecord("intent-1", "boot", 1, baseWall, "INTENTS", "PendingIntentRegistration", 10123, 10123, "pkg", "pkg", ".Svc", null, null, null, null, "{}")
            val oldProvider = intent.copy(id = "prov-1", source = "PROVIDERS", kind = "HeldConnection", component = "pkg/.Prov", attributes = """{"host_process":"pkg:p"}""")
            val newProviderWithoutHost = oldProvider.copy(id = "prov-2", elapsedNanos = 2, wallMillis = baseWall + 3 * hour, attributes = "{}")
            val cloneProfileProvider = oldProvider.copy(id = "prov-clone", targetUid = 1010123, elapsedNanos = 2, wallMillis = baseWall + 3 * hour)
            val oldServiceNoAction = intent.copy(id = "svc-1", source = "SERVICES", kind = "HeldConnection", component = "pkg/.Svc", action = null)
            val newServiceNoAction = oldServiceNoAction.copy(id = "svc-2", elapsedNanos = 2, wallMillis = baseWall + 3 * hour)
            val oldServiceWithAction = intent.copy(id = "svc-action", source = "SERVICES", kind = "HeldConnection", component = "pkg/.Svc", action = "peer.WAKE")
            val oldEvent = intent.copy(id = "event-1", source = "statsd", kind = "ProcessStartTime")
            val laterEvent = oldEvent.copy(id = "event-2", elapsedNanos = 3, wallMillis = baseWall + 72 * hour)

            dao.importRecords(listOf(intent, oldProvider, oldServiceNoAction, oldServiceWithAction, oldEvent), cutoff = 0)
            // Replay existing snapshot and event rows alongside newer snapshots and events >48h later.
            dao.importRecords(listOf(intent, newProviderWithoutHost, cloneProfileProvider, newServiceNoAction, oldEvent, laterEvent), cutoff = 0)

            assertThat(dao.recent().first().map { it.id }).containsExactly(
                "event-2",
                "prov-1",
                "prov-2",
                "prov-clone",
                "svc-2",
                "intent-1",
                "svc-action",
                "event-1",
            )
            // Replayed intent and event rows did not inflate daily totals.
            val totals = dao.totals().first().associate { (it.day to it.kind) to it.count }
            assertThat(totals[baseWall / 86_400_000 to "PendingIntentRegistration"]).isEqualTo(1L)
            assertThat(totals[baseWall / 86_400_000 to "ProcessStartTime"]).isEqualTo(1L)
            // ImportedWakeId stores only non-snapshot events across the full retention cutoff.
            db.openHelper.readableDatabase.query("SELECT id FROM ImportedWakeId").use { cursor ->
                val seen = buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
                assertThat(seen).containsExactly("event-1", "event-2")
            }
        } finally {
            db.close()
        }
    }

    @Test fun givenTrimmedSnapshotAtSameTimestamp_whenRecordingTrimmed_thenOldestImportedIsStrictlyOlderThanOldestRecord() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), WakeHistoryDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val dao = db.history()
            val batchWall = 10_000L
            // Insert 50_001 rows sharing the same wallMillis so the size cap evicts one snapshot.
            val rows = (0 until 50_001).map { i ->
                WakeRecord(
                    id = "intent-%05d".format(i),
                    boot = "boot",
                    elapsedNanos = i.toLong(),
                    wallMillis = batchWall,
                    source = "INTENTS",
                    kind = "PendingIntentRegistration",
                    callerUid = 10123,
                    targetUid = 10123,
                    callerPackage = "pkg",
                    targetPackage = "pkg",
                    component = ".Svc",
                    action = null,
                    startType = null,
                    pid = null,
                    processName = null,
                    attributes = "{}",
                )
            }
            dao.importRecords(rows, cutoff = 1_000L)

            val oldestRecord = db.detection().oldestRecord()
            val oldestImported = db.detection().oldestImported()
            assertThat(oldestRecord).isEqualTo(batchWall)
            assertThat(oldestImported).isLessThan(oldestRecord)
        } finally {
            db.close()
        }
    }
}
