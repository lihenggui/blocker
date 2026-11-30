// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.domain.wake

import com.merxury.blocker.core.model.component.isRegularAppUid
import com.merxury.blocker.core.model.component.userOfUid
import com.merxury.blocker.core.model.wake.Confidence
import com.merxury.blocker.core.model.wake.HoldCause
import com.merxury.blocker.core.model.wake.Justification
import com.merxury.blocker.core.model.wake.WakeFinding
import com.merxury.blocker.core.model.wake.WakeHoldAssociation
import com.merxury.blocker.core.model.wake.WakeHoldPeriod
import com.merxury.blocker.core.model.wake.WakeHoldProcess
import com.merxury.blocker.core.model.wake.WakeRecord
import com.merxury.blocker.core.model.wake.qualifiedWakeComponent
import java.time.Instant
import java.time.ZoneId

internal object WakeHolds {
    private const val PERSISTENT_FGS_SCREEN_OFF_MILLIS = 30 * 60 * 1000L
    private const val SYSTEM_ACTOR = "android"
    private const val SYSTEM_UI_PACKAGE = "com.android.systemui"

    private val knownChromiumPackages = setOf(
        "com.google.android.webview",
        "com.android.webview",
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
    )

    // Android formats external isolated WebView renderer processes as
    // `<webviewPkg>:sandboxed_processN:org.chromium.content.app.SandboxedProcessServiceN:M`
    // (prefix differs from target), and Chromium's own renderers/helpers under a known Chromium
    // package. Require zero FGS time, an unforgeable provider package, and a verified self-bound
    // Chromium renderer association so ordinary apps cannot evade detection.
    private val sandboxedRendererPattern = Regex(":sandboxed_process\\d+:(org\\.chromium\\.content\\.app\\.SandboxedProcessService\\d+:\\d+)$")
    private val privilegedRendererPattern = Regex(":privileged_process(\\d+)$")

    private fun isVerifiedRendererProcess(
        process: WakeHoldProcess,
        target: String,
        uid: Int,
        associations: List<WakeHoldAssociation>,
    ): Boolean {
        if (process.fgsScreenOffMillis > 0L || process.fgsScreenOnMillis > 0L) return false
        val provider = process.process.substringBefore(':')
        val trustedProvider = provider != target || provider in knownChromiumPackages
        if (!trustedProvider) return false
        val selfComponents = associations.asSequence()
            .filter { it.sourceUid == uid }
            .map { it.component }
            .toSet()
        sandboxedRendererPattern.find(process.process)?.let { match ->
            return match.groupValues[1] in selfComponents
        }
        privilegedRendererPattern.find(process.process)?.let { match ->
            return provider in knownChromiumPackages &&
                "org.chromium.content.app.PrivilegedProcessService${match.groupValues[1]}" in selfComponents
        }
        return false
    }

    private fun isIsolatedRendererComponent(component: String): Boolean = component.startsWith("org.chromium.content.app.SandboxedProcessService") ||
        component.startsWith("org.chromium.content.app.PrivilegedProcessService")

    // ServiceInfo.FOREGROUND_SERVICE_TYPE_* bits and their manifest names.
    private val fgsTypes = listOf(
        0 to "dataSync", 1 to "mediaPlayback", 2 to "phoneCall", 3 to "location", 4 to "connectedDevice",
        5 to "mediaProjection", 6 to "camera", 7 to "microphone", 8 to "health", 9 to "remoteMessaging",
        10 to "systemExempted", 11 to "shortService", 12 to "fileManagement", 13 to "mediaProcessing", 30 to "specialUse",
    )

    // Sound, a call, or the system's capture and recording indicators show these without a notification.
    private val perceptibleFgsTypes = setOf("mediaPlayback", "phoneCall", "mediaProjection", "camera", "microphone")

    // Android reserves systemExempted for roles and privileges such as VPN and device administration.
    private val legitimateOngoingFgsTypes = perceptibleFgsTypes + setOf("dataSync", "location", "connectedDevice", "health", "systemExempted")

    fun fgsTypeNames(mask: Long?): String? = mask?.takeIf { it > 0 }?.let { bits ->
        fgsTypes.filter { (bit, _) -> bits and (1L shl bit) != 0L }.joinToString(",") { it.second }.ifEmpty { null }
    }

    /** A cause candidate before the procstats cap. A [justification] set here overrides the one by cause. */
    private data class Candidate(
        val cause: HoldCause,
        val actor: String?,
        val detail: String?,
        val confidence: Confidence,
        val millis: Long,
        val justification: Justification? = null,
    )

    private data class Interval(val uid: Int, val key: String?, val actor: String?, val fromWall: Long, val toWall: Long)

    private data class PeriodKey(val periodId: String, val target: String)

    private data class HoldEvidence(
        val fgs: Map<Int, List<Interval>>,
        val wakelocks: Map<Int, List<Interval>>,
        val jobs: Map<Int, List<Interval>>,
        val associations: Map<Triple<String, String, Int>, List<WakeHoldAssociation>>,
        val periods: Map<String, WakeHoldPeriod>,
        val hosts: Map<Pair<String?, String>, String>,
    )

    /**
     * Pairs state changes per boot and key. A close without an open uses [openedFor] when the record
     * reports its duration. An open without a close lasts until the newest evidence of that boot.
     */
    private fun WakeEvidenceIndex.intervals(
        kind: String,
        uid: (WakeRecord) -> Int?,
        key: (WakeRecord) -> String?,
        opens: (WakeRecord) -> Boolean,
        closes: (WakeRecord) -> Boolean,
        actor: (WakeRecord) -> String? = { null },
        openedFor: (WakeRecord) -> Long? = { null },
    ): List<Interval> {
        val result = mutableListOf<Interval>()
        for ((group, list) in kind(kind).mapNotNull { record -> uid(record)?.let { Triple(record.boot, it, key(record)) to record } }.groupBy({ it.first }, { it.second })) {
            var open: WakeRecord? = null
            for (record in list.sortedBy { it.elapsedNanos }) {
                when {
                    opens(record) -> if (open == null) open = record

                    closes(record) -> {
                        val from = open?.wallMillis ?: openedFor(record)?.let { record.wallMillis - it }
                        if (from != null) result += Interval(group.second, group.third, actor(open ?: record), from, record.wallMillis)
                        open = null
                    }
                }
            }
            open?.let { result += Interval(group.second, group.third, actor(it), it.wallMillis, newestWall.getValue(group.first)) }
        }
        return result
    }

    /** The start and length in milliseconds of each local day's part of [period]. */
    private fun days(period: WakeHoldPeriod, zone: ZoneId): List<Pair<Long, Long>> {
        val result = mutableListOf<Pair<Long, Long>>()
        var from = period.startMillis
        while (from < period.endMillis) {
            val next = Instant.ofEpochMilli(from).atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val to = minOf(next, period.endMillis)
            result += from to to - from
            from = to
        }
        return result.ifEmpty { listOf(period.startMillis to 1L) }
    }

    fun detect(index: WakeEvidenceIndex, zone: ZoneId = ZoneId.systemDefault()): List<Detected> = with(index) {
        val holdEvidence = collectHoldEvidence()
        val byPeriodTarget = mutableMapOf<PeriodKey, MutableList<Detected>>()
        val maxPeriodScreenOffNanos = mutableMapOf<PeriodKey, Long>()
        for ((key, rawProcesses) in evidence.processes.groupBy { Triple(it.periodId, it.target, it.uid) }) {
            val (periodId, target, uid) = key
            // procstats files isolated processes under their host uid. Other non-regular uids are not the app's own time.
            if (!isRegularAppUid(uid)) continue
            val period = holdEvidence.periods[periodId] ?: continue
            val associations = holdEvidence.associations[key].orEmpty()
            val processes = rawProcesses.filterNot { isVerifiedRendererProcess(it, target, uid, associations) }
            if (processes.isEmpty()) continue
            val detected = attributeUidPeriod(period, target, uid, processes, holdEvidence, zone)
            if (detected.isEmpty()) continue
            val periodKey = PeriodKey(periodId, target)
            byPeriodTarget.getOrPut(periodKey) { mutableListOf() } += detected
            val timedIntervals = holdEvidence.fgs[uid].orEmpty() + holdEvidence.wakelocks[uid].orEmpty() + holdEvidence.jobs[uid].orEmpty()
            val uidCapMillis = effectiveScreenOffCapMillis(
                maxProcessOffMillis = processes.maxOf { it.screenOffMillis },
                sumProcessOffMillis = processes.sumOf { it.screenOffMillis },
                maxProcessOnMillis = processes.maxOf { it.screenOnMillis },
                timedIntervals = timedIntervals,
                period = period,
            )
            maxPeriodScreenOffNanos[periodKey] = maxOf(maxPeriodScreenOffNanos[periodKey] ?: 0L, uidCapMillis * 1_000_000L)
        }
        return mergePeriodHolds(byPeriodTarget, maxPeriodScreenOffNanos)
    }

    private fun WakeEvidenceIndex.collectHoldEvidence(): HoldEvidence {
        val fgs = intervals(
            "ForegroundServiceStateChanged",
            { it.targetUid },
            { it.component },
            opens = { it.number("state") == 1L },
            closes = { it.number("state") == 2L },
            actor = { fgsTypeNames(it.number("fgs_types")) },
            openedFor = { it.number("fgs_duration_ms") },
        ).groupBy { it.uid }
        val wakelocks = intervals(
            "LongPartialWakelockStateChanged",
            { it.chainUid() },
            { it.attr("tag") },
            opens = { it.number("state") == 1L },
            closes = { it.number("state") == 0L },
        ).groupBy { it.uid }
        val jobs = intervals(
            "ScheduledJobStateChanged",
            { it.chainUid() },
            { listOf(it.attr("job_id"), it.attr("namespace_hash"), it.attr("job_name")).joinToString("/") },
            opens = { it.number("state") == 1L },
            closes = { it.number("state") == 0L },
            actor = { it.attr("job_name") },
        ).groupBy { it.uid }
        // The process each component runs in, from the service and provider snapshots. A component's
        // process is fixed by its manifest, so a snapshot from any time maps it.
        val hosts = kind("HeldConnection").mapNotNull { record ->
            val component = qualifiedWakeComponent(record.targetPackage, record.component) ?: return@mapNotNull null
            val process = record.attr("host_process") ?: return@mapNotNull null
            Triple(record.targetPackage, component, process)
        }.associate { (pkg, component, process) -> (pkg to component) to process }
        return HoldEvidence(
            fgs = fgs,
            wakelocks = wakelocks,
            jobs = jobs,
            associations = evidence.associations.groupBy { Triple(it.periodId, it.target, it.uid) },
            periods = evidence.periods.associateBy(WakeHoldPeriod::periodId),
            hosts = hosts,
        )
    }

    private fun WakeEvidenceIndex.attributeUidPeriod(
        period: WakeHoldPeriod,
        target: String,
        uid: Int,
        processes: List<WakeHoldProcess>,
        holdEvidence: HoldEvidence,
        zone: ZoneId,
    ): List<Detected> {
        val total = processes.sumOf { it.screenOffMillis + it.screenOnMillis }
        if (total <= 0) return emptyList()
        fun overlap(interval: Interval) = (minOf(interval.toWall, period.endMillis) - maxOf(interval.fromWall, period.startMillis)).coerceAtLeast(0)
        val services = holdEvidence.fgs[uid].orEmpty().groupBy { it.actor to it.key }.map { (cause, list) ->
            Candidate(HoldCause.FOREGROUND_SERVICE, cause.first, cause.second, Confidence.JOINED, list.sumOf(::overlap))
        }.filter { it.millis > 0 }
        // procstats reports the foreground service state itself (Android 12 and later), also for a
        // service that started before any state change was recorded. statsd only names its types.
        val fgsTotal = processes.sumOf { it.fgsScreenOffMillis + it.fgsScreenOnMillis }.coerceAtMost(total)
        val foreground = allocateForeground(services, fgsTotal)
        val candidates = mutableListOf<Candidate>()
        if (fgsTotal == 0L) candidates += services
        holdEvidence.jobs[uid].orEmpty().groupBy { it.actor }.forEach { (job, list) ->
            candidates += Candidate(HoldCause.RUNNING_JOB, null, job, Confidence.JOINED, list.sumOf(::overlap))
        }
        holdEvidence.wakelocks[uid].orEmpty().groupBy { it.key }.forEach { (tag, list) ->
            candidates += Candidate(HoldCause.WAKELOCK, null, tag, Confidence.JOINED, list.sumOf(::overlap))
        }
        candidates += buildAssociationCandidates(target, uid, holdEvidence.associations[Triple(period.periodId, target, uid)].orEmpty(), holdEvidence.hosts)
        // Never attribute more than procstats reports. Earlier causes take precedence.
        val foregroundTotal = foreground.sumOf { it.millis }
        val attributed = capCandidates(candidates, total - foregroundTotal, target, uid, period)
        // Compute FGS and residual non-FGS screen-off per process before taking the max so concurrent
        // processes do not multiply screen-off time and an FGS in one process cannot erase another's hold,
        // while preserving verified non-overlapping timed interval duration.
        val fgsIntervals = holdEvidence.fgs[uid].orEmpty()
        val maxScreenOn = processes.maxOf { it.screenOnMillis }
        val cappedFgsOff = effectiveScreenOffCapMillis(
            maxProcessOffMillis = processes.maxOf { it.fgsScreenOffMillis.coerceAtMost(it.screenOffMillis) },
            sumProcessOffMillis = processes.sumOf { it.fgsScreenOffMillis.coerceAtMost(it.screenOffMillis) },
            maxProcessOnMillis = maxScreenOn,
            timedIntervals = fgsIntervals,
            period = period,
        ).coerceAtMost(foregroundTotal)
        val otherTotal = total - foregroundTotal
        val otherIntervals = holdEvidence.wakelocks[uid].orEmpty() + holdEvidence.jobs[uid].orEmpty()
        val otherOff = effectiveScreenOffCapMillis(
            maxProcessOffMillis = processes.maxOf { (it.screenOffMillis - it.fgsScreenOffMillis.coerceAtMost(it.screenOffMillis)).coerceAtLeast(0L) },
            sumProcessOffMillis = processes.sumOf { (it.screenOffMillis - it.fgsScreenOffMillis.coerceAtMost(it.screenOffMillis)).coerceAtLeast(0L) },
            maxProcessOnMillis = maxScreenOn,
            timedIntervals = otherIntervals,
            period = period,
        ).coerceAtMost(otherTotal)
        val noNotifications = notificationsOff(target, uid, period.startMillis, period.endMillis)
        val daySlices = days(period, zone)
        return (foreground + attributed).flatMap { candidate ->
            val candidateScreenOffMillis = when {
                candidate.cause == HoldCause.FOREGROUND_SERVICE && foregroundTotal > 0 -> candidate.millis * cappedFgsOff / foregroundTotal
                otherTotal > 0 -> candidate.millis * otherOff / otherTotal
                else -> 0L
            }
            val justification = candidate.justification ?: judgeCandidate(candidate, target, uid, period, candidateScreenOffMillis, noNotifications)
            splitAcrossDays(target, candidate, justification, candidateScreenOffMillis, daySlices)
        }
    }

    private fun allocateForeground(services: List<Candidate>, fgsTotal: Long): List<Candidate> {
        if (fgsTotal <= 0L) return emptyList()
        val named = services.sumOf { it.millis }
        return when {
            named == 0L -> listOf(Candidate(HoldCause.FOREGROUND_SERVICE, null, null, Confidence.SNAPSHOT, fgsTotal))
            named >= fgsTotal -> services.map { it.copy(millis = it.millis * fgsTotal / named) }
            else -> services + Candidate(HoldCause.FOREGROUND_SERVICE, null, null, Confidence.SNAPSHOT, fgsTotal - named)
        }.filter { it.millis > 0 }
    }

    private fun WakeEvidenceIndex.buildAssociationCandidates(
        target: String,
        uid: Int,
        rows: List<WakeHoldAssociation>,
        hosts: Map<Pair<String?, String>, String>,
    ): List<Candidate> {
        // The system keeps its bindings (input method, listeners, roles) while its own process is
        // persistent, so procstats records little "active" time for them. Count how long they were
        // bound. SystemUI runs under a regular app UID but acts as the system shell when UID
        // ownership confirms it. An app client only holds the target while it is itself above
        // cached; the app's own processes count their bound time too.
        fun sameApp(association: WakeHoldAssociation) = association.sourceUid == uid
        fun isSystemCaller(association: WakeHoldAssociation) = !isApp(association.sourceUid) ||
            packageOf(association.sourceUid, association.sourceProcess) == SYSTEM_UI_PACKAGE
        fun held(association: WakeHoldAssociation) = if (!isSystemCaller(association) && !sameApp(association)) association.activeMillis else association.boundMillis
        fun component(association: WakeHoldAssociation) = qualifiedWakeComponent(target, association.component) ?: association.component

        // Processes of the app that a system binding with a user grant kept during this period.
        val granted = rows.filter { isSystemCaller(it) && it.boundMillis > 0 }.map(::component)
            .filter { it !in providerComponents && grantedSpecialAccess(target, it, userOfUid(uid)) }
            .mapNotNull { hosts[target to it] }.toSet()

        // Outside causes come first; the app's own processes explain only what they leave.
        val candidates = mutableListOf<Candidate>()
        for (association in rows.sortedWith(compareBy(::sameApp).thenByDescending(::held))) {
            val component = component(association)
            if (sameApp(association) && isIsolatedRendererComponent(component)) continue
            val provider = component in providerComponents
            candidates += when {
                isSystemCaller(association) ->
                    Candidate(if (provider) HoldCause.PROVIDER_CLIENT else HoldCause.BOUND_BY_SYSTEM, SYSTEM_ACTOR, component, Confidence.SNAPSHOT, held(association))

                // An app's processes holding each other up. It is what the user granted when the
                // holding process is itself kept by a granted system binding.
                sameApp(association) -> Candidate(
                    HoldCause.BOUND_BY_PEER,
                    target,
                    component,
                    Confidence.SNAPSHOT,
                    held(association),
                    if (association.sourceProcess in granted) Justification.USER_GRANTED_ROLE else Justification.NONE,
                )

                else -> {
                    // The same app in another user is not an outside cause. A process name is never taken for a package.
                    if (target in evidence.packages[association.sourceUid].orEmpty()) continue
                    val source = packageOf(association.sourceUid, association.sourceProcess) ?: association.sourceUid.toString()
                    Candidate(if (provider) HoldCause.PROVIDER_CLIENT else HoldCause.BOUND_BY_PEER, source, component, Confidence.SNAPSHOT, held(association))
                }
            }
        }
        return candidates
    }

    private fun WakeEvidenceIndex.capCandidates(
        candidates: List<Candidate>,
        initialRemaining: Long,
        target: String,
        uid: Int,
        period: WakeHoldPeriod,
    ): List<Candidate> {
        var remaining = initialRemaining
        val attributed = mutableListOf<Candidate>()
        for (candidate in candidates) {
            val share = minOf(candidate.millis, remaining)
            if (share <= 0) continue
            remaining -= share
            attributed += candidate.copy(millis = share)
        }
        if (remaining > 0) {
            val cause = if (hasOverlayWindow(target, uid, period.startMillis, period.endMillis)) HoldCause.OVERLAY_WINDOW else HoldCause.UNKNOWN
            attributed += Candidate(cause, null, null, Confidence.SNAPSHOT, remaining)
        }
        return attributed
    }

    private fun WakeEvidenceIndex.judgeCandidate(
        candidate: Candidate,
        target: String,
        uid: Int,
        period: WakeHoldPeriod,
        screenOffMillis: Long,
        noNotifications: Boolean,
    ): Justification = when {
        // A foreground service shows an ongoing notification, unless the app may not notify:
        // from Android 13 the service still runs then. The user notices some types anyway.
        candidate.cause == HoldCause.FOREGROUND_SERVICE -> {
            val types = candidate.actor.orEmpty().split(',').filter { it.isNotBlank() }
            val unjustified = if (noNotifications) {
                val perceptible = types.filter { it in perceptibleFgsTypes }
                perceptible.isEmpty() ||
                    (perceptible == listOf("mediaPlayback") && silentAudio(uid, period.startMillis, period.endMillis))
            } else {
                screenOffMillis >= PERSISTENT_FGS_SCREEN_OFF_MILLIS &&
                    types.none { it in legitimateOngoingFgsTypes } && !grantedSpecialAccess(target, candidate.detail, userOfUid(uid))
            }
            if (unjustified) Justification.NONE else Justification.PRODUCTIVE
        }

        candidate.cause == HoldCause.BOUND_BY_SYSTEM && grantedSpecialAccess(target, candidate.detail, userOfUid(uid)) -> Justification.USER_GRANTED_ROLE

        else -> Justification.NONE
    }

    private fun splitAcrossDays(
        target: String,
        candidate: Candidate,
        justification: Justification,
        screenOffMillis: Long,
        daySlices: List<Pair<Long, Long>>,
    ): List<Detected> {
        val length = daySlices.sumOf { it.second }
        var durationLeft = candidate.millis * 1_000_000
        var screenOffLeft = screenOffMillis * 1_000_000
        return buildList {
            daySlices.forEachIndexed { i, (from, millis) ->
                val last = i == daySlices.lastIndex
                // Shares are taken in milliseconds: nanoseconds times a period length overflows.
                val duration = if (last) durationLeft else candidate.millis * millis / length * 1_000_000
                val screenOff = if (last) screenOffLeft else screenOffMillis * millis / length * 1_000_000
                durationLeft -= duration
                screenOffLeft -= screenOff
                if (duration <= 0) return@forEachIndexed
                add(
                    Detected(
                        WakeFinding.hold(target, candidate.cause, candidate.actor, candidate.detail, justification, candidate.confidence, from * 1_000_000, duration),
                        screenOff,
                    ),
                )
            }
        }
    }

    /**
     * Merges findings across profiles within each (period, package) so concurrent profiles never
     * accumulate more unjustified screen-off time than the period's longest held process, then
     * sums across distinct periods sharing the same day-start key.
     */
    private fun mergePeriodHolds(
        byPeriodTarget: Map<PeriodKey, List<Detected>>,
        maxPeriodScreenOffNanos: Map<PeriodKey, Long>,
    ): List<Detected> {
        val perPeriod = byPeriodTarget.flatMap { (periodKey, list) ->
            val deduped = list.groupBy { it.finding.copy(durationNanos = 0) }.map { (_, same) ->
                val finding = same.first().finding
                Detected(
                    finding.copy(durationNanos = same.maxOf { it.finding.durationNanos }),
                    same.maxOf { it.screenOffNanos },
                )
            }
            boundPeriodScreenOff(deduped, maxPeriodScreenOffNanos.getValue(periodKey))
        }
        return perPeriod.groupBy { it.finding.copy(durationNanos = 0) }.map { (finding, list) ->
            Detected(finding.copy(durationNanos = list.sumOf { it.finding.durationNanos }), list.sumOf { it.screenOffNanos })
        }
    }

    private fun effectiveScreenOffCapMillis(
        maxProcessOffMillis: Long,
        sumProcessOffMillis: Long,
        maxProcessOnMillis: Long,
        timedIntervals: List<Interval>,
        period: WakeHoldPeriod,
    ): Long {
        val periodLength = (period.endMillis - period.startMillis).coerceAtLeast(0L)
        val maxPeriodScreenOff = if (periodLength > 0L) {
            (periodLength - maxProcessOnMillis).coerceAtLeast(maxProcessOffMillis)
        } else {
            Long.MAX_VALUE
        }
        val timedUnion = unionDurationMillis(timedIntervals, period)
        return maxOf(maxProcessOffMillis, minOf(timedUnion, sumProcessOffMillis, maxPeriodScreenOff))
    }

    private fun unionDurationMillis(intervals: List<Interval>, period: WakeHoldPeriod): Long {
        val clipped = intervals.mapNotNull { interval ->
            val start = maxOf(interval.fromWall, period.startMillis)
            val end = minOf(interval.toWall, period.endMillis)
            if (end > start) start to end else null
        }.sortedBy { it.first }
        if (clipped.isEmpty()) return 0L
        var total = 0L
        var currentStart = clipped.first().first
        var currentEnd = clipped.first().second
        for (i in 1 until clipped.size) {
            val (start, end) = clipped[i]
            if (start <= currentEnd) {
                currentEnd = maxOf(currentEnd, end)
            } else {
                total += currentEnd - currentStart
                currentStart = start
                currentEnd = end
            }
        }
        return total + (currentEnd - currentStart)
    }

    private fun boundPeriodScreenOff(findings: List<Detected>, maxScreenOffNanos: Long): List<Detected> {
        val capMillis = maxScreenOffNanos / 1_000_000L
        val indexed = findings.withIndex().filter { it.value.finding.countsTowardScreenOffVerdict && it.value.screenOffNanos > 0L }
        val totalMillis = indexed.sumOf { it.value.screenOffNanos / 1_000_000L }
        if (totalMillis <= capMillis || totalMillis <= 0L) return findings
        // Scale in milliseconds with largest-remainder distribution so rounding never drops the sum below cap.
        val floors = indexed.map { (i, item) ->
            val itemMillis = item.screenOffNanos / 1_000_000L
            val product = itemMillis * capMillis
            Triple(i, product / totalMillis, product % totalMillis)
        }
        var remainder = capMillis - floors.sumOf { it.second }
        val scaledByIndex = floors.sortedByDescending { it.third }.associate { (i, base, _) ->
            val extra = if (remainder > 0L) {
                remainder--
                1L
            } else {
                0L
            }
            i to (base + extra) * 1_000_000L
        }
        return findings.mapIndexed { i, item -> scaledByIndex[i]?.let { item.copy(screenOffNanos = it) } ?: item }
    }

    private val WakeFinding.countsTowardScreenOffVerdict get() =
        hold != null &&
            justification == Justification.NONE &&
            hold != HoldCause.BOUND_BY_SYSTEM &&
            !(hold == HoldCause.PROVIDER_CLIENT && actor == SYSTEM_ACTOR)
}
