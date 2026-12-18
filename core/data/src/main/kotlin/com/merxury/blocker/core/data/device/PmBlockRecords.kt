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

package com.merxury.blocker.core.data.device

import com.merxury.blocker.core.database.record.PmBlockRecordDao
import com.merxury.blocker.core.database.record.PmBlockRecordEntity
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ControlLayer
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ComponentWriteObserver
import com.merxury.blocker.core.model.control.ControlEvent
import com.merxury.blocker.core.model.control.ControlFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/**
 * The record of components Blocker disabled through PackageManager, per user. The system does not
 * say who disabled a component, so this record is what tells Blocker's blocks apart from those of
 * the app itself or of the system, and what a reset of the PackageManager settings undoes.
 *
 * ## Who writes
 * - Component control prepares each intended PM disable with its live prior setting and
 *   installation stamp before sending it under the package lock, replacing any stale record when
 *   the live setting is no longer [PmSetting.DISABLED].
 * - Once read-back confirms [PmSetting.DISABLED], component control writes a confirmation token.
 *   Unconfirmed prepared records (non-null [PmBlockRecordEntity.previousSetting] with null
 *   [PmBlockRecordEntity.confirmedToken]) are excluded from [observe] and [of] so Reset PM never
 *   acts on an interrupted write whose outcome is uncertain.
 * - [afterControl] prunes the journal from read-back under the same lock. A reset also drops
 *   blocks the system refuses to clear even under root or the system UID.
 * - Component control can take over an existing block verified as belonging to wake protection.
 * - Wake protection checks records and drops stale ones under the same lock before it changes PM.
 * - [afterRefresh], for each package refresh under the same lock: drops what reads back as not
 *   disabled, which the user or the app changed elsewhere, and what the app no longer declares.
 * - [forgetApp] when a live read confirms the app is gone for the user,
 *   including records left behind by earlier removals.
 * - [forgetUser] removes the records of a removed user.
 * - [PmBlockRecordSeeder] records blocks from the legacy component list once during upgrade.
 *
 * An unreadable setting alone never drops a record.
 */
class PmBlockRecords @Inject constructor(
    private val dao: PmBlockRecordDao,
) {
    /** Observes confirmed or legacy PackageManager blocks of [user]. */
    internal fun observe(user: UserId): Flow<Set<ComponentKey>> = dao.observeByUser(user.value).map { rows ->
        rows.filter { it.isConfirmedOrLegacy }.map { it.asKey() }.toSet()
    }

    /** Observes every stored PM block record of [user], including unconfirmed prepared writes. */
    fun observeRecords(user: UserId): Flow<List<PmBlockRecordEntity>> = dao.observeByUser(user.value)

    /** Confirmed or legacy recorded components of [user], by package and class name. */
    suspend fun of(user: UserId): List<ComponentKey> = dao.getByUser(user.value).filter { it.isConfirmedOrLegacy }.map { it.asKey() }

    /** Every stored PM block record of [user], including unconfirmed prepared writes. */
    suspend fun recordsOf(user: UserId): List<PmBlockRecordEntity> = dao.getByUser(user.value)

    /** Every package that has any PM block record (including unconfirmed) for [user]. */
    internal suspend fun allPackageNames(user: UserId): Set<String> = dao.getByUser(user.value).mapTo(mutableSetOf()) { it.packageName }

    /** Journals [keys] as Blocker claims an existing/legacy PM block; a recorded key keeps its time. */
    suspend fun record(keys: Collection<ComponentKey>) {
        recordNew(keys)
    }

    /** Inserts legacy PM block claims without modifying any existing row (confirmed, legacy or prepared). */
    internal suspend fun recordNew(keys: Collection<ComponentKey>): List<PmBlockRecordEntity> {
        if (keys.isEmpty()) return emptyList()
        val now = nextTimestamp()
        val records = keys.distinct().map { PmBlockRecordEntity(it.id.packageName, it.id.className, it.userId.value, now) }
        val inserted = dao.insertOrIgnore(records)
        return records.filterIndexed { index, _ -> inserted[index] != -1L }
    }

    /**
     * Claims verified Wake-owned blocks under the package lock, binding each record to
     * [installationStamp] and [confirmedToken]: inserts when absent, or atomically promotes an
     * unconfirmed prepared row (`previous_setting IS NOT NULL AND confirmed_token IS NULL`)
     * without ever overwriting a confirmed or existing legacy claim.
     */
    internal suspend fun takeOverWakeBlocks(
        keys: Collection<ComponentKey>,
        installationStamp: String,
        confirmedToken: String,
    ): List<PmBlockRecordEntity> {
        if (keys.isEmpty()) return emptyList()
        val now = nextTimestamp()
        val candidates = keys.distinct().map {
            PmBlockRecordEntity(
                packageName = it.id.packageName,
                className = it.id.className,
                userId = it.userId.value,
                recordedAt = now,
                previousSetting = null,
                installationStamp = installationStamp,
                confirmedToken = confirmedToken,
            )
        }
        val inserted = dao.insertOrIgnore(candidates)
        val added = mutableListOf<PmBlockRecordEntity>()
        val existing = mutableListOf<PmBlockRecordEntity>()
        candidates.forEachIndexed { index, candidate ->
            if (inserted[index] != -1L) added += candidate else existing += candidate
        }
        if (existing.isNotEmpty()) added += dao.promoteUnconfirmedForTakeover(existing)
        return added
    }

    /**
     * Journals a new PM disable before the system call, recording the live prior [PmSetting] and
     * [installationStamp] with a null confirmation token. Because every component in [before] was
     * verified under the package lock to be not currently disabled, any older claim for that
     * component is stale and is replaced atomically.
     */
    internal suspend fun prepareBlock(
        app: AppKey,
        before: Map<ComponentId, PmSetting>,
        installationStamp: String?,
    ): List<PmBlockRecordEntity> {
        val eligible = before.filterValues { it == PmSetting.DEFAULT || it == PmSetting.ENABLED }
        if (eligible.isEmpty()) return emptyList()
        val now = nextTimestamp()
        val records = eligible.map { (id, previous) ->
            PmBlockRecordEntity(
                packageName = app.packageName,
                className = id.className,
                userId = app.userId.value,
                recordedAt = now,
                previousSetting = previous,
                installationStamp = installationStamp,
                confirmedToken = null,
            )
        }
        dao.upsert(records)
        return records
    }

    /** Confirms prepared [records] with [token] once read-back verifies [PmSetting.DISABLED]. */
    internal suspend fun confirm(records: List<PmBlockRecordEntity>, token: String): List<PmBlockRecordEntity> {
        if (records.isEmpty()) return emptyList()
        return dao.confirm(records, token)
    }

    internal suspend fun recordsFor(app: AppKey): List<PmBlockRecordEntity> = dao.getByPackage(app.packageName, app.userId.value)

    private fun nextTimestamp(): Long = lastRecordedAt.updateAndGet { maxOf(System.currentTimeMillis(), it + 1) }

    /** Drops only claims still matching those made by the operation being undone. */
    internal suspend fun forgetIfUnchanged(records: Collection<PmBlockRecordEntity>) {
        if (records.isNotEmpty()) dao.deleteMatching(records.toList())
    }

    /** Drops the records of [keys]; keys not recorded are ignored. */
    suspend fun forget(keys: Collection<ComponentKey>) {
        if (keys.isEmpty()) return
        dao.delete(keys.map { PmBlockRecordEntity(it.id.packageName, it.id.className, it.userId.value, 0) })
    }

    /** Drops every record of [app]. */
    suspend fun forgetApp(app: AppKey) = dao.deleteByPackage(app.packageName, app.userId.value)

    suspend fun forgetUser(user: UserId) = dao.deleteByUser(user.value)

    /** Checks whether Blocker holds a confirmed or legacy block for [key]. Call under the package lock. */
    suspend fun contains(key: ComponentKey): Boolean = dao.getByPackage(key.id.packageName, key.userId.value)
        .any { it.className == key.id.className && it.isConfirmedOrLegacy }

    /** Drops confirmed clears, and permanently refused clears during Reset PM. */
    suspend fun afterControl(event: ControlEvent.PackageDone, forgetRefusedPmBlocks: Boolean) {
        val cleared = event.outcomes.filter { it.state.pm == PmSetting.DEFAULT || it.state.pm == PmSetting.ENABLED }
        val refused = if (forgetRefusedPmBlocks) {
            event.outcomes.filter { outcome ->
                val failure = outcome.failures[ControlLayer.PACKAGE_MANAGER]
                failure is ControlFailure.NotPermitted && failure.isSystemRefusal
            }.map { outcome ->
                Timber.w("Forget PM block ${outcome.key.id.flatten()} for user ${outcome.key.userId.value} after a system refusal")
                outcome.key
            }
        } else {
            emptyList()
        }
        forget(cleared.map { it.key } + refused)
    }

    /**
     * Updates the record of [app] from what one refresh read: drops the components whose setting
     * read DEFAULT or ENABLED and, when the declarations are current, those the app does not
     * declare. Nothing is dropped when the settings could not be read.
     */
    internal suspend fun afterRefresh(app: AppKey, refresh: PackageRefresh) {
        val settings = refresh.pmSettings ?: return
        if (refresh.pmFailure != null) return
        val gone = dao.getByPackage(app.packageName, app.userId.value).map { it.asKey() }.filter { key ->
            when (settings[key.id]) {
                null -> refresh.declarationsCurrent
                PmSetting.DEFAULT, PmSetting.ENABLED -> true
                PmSetting.DISABLED, PmSetting.UNKNOWN -> false
            }
        }
        if (gone.isNotEmpty()) Timber.i("Forget ${gone.size} PM blocks of $app that are no longer disabled or declared")
        forget(gone)
    }

    private companion object {
        val lastRecordedAt = AtomicLong()
    }
}

internal interface PmBlockClaimObserver : ComponentWriteObserver {
    fun onPmClaimsBefore(records: List<PmBlockRecordEntity>)
    fun onPmClaimsAdded(records: List<PmBlockRecordEntity>)
}

private fun PmBlockRecordEntity.asKey() = ComponentKey(ComponentId(packageName, className), UserId(userId))
