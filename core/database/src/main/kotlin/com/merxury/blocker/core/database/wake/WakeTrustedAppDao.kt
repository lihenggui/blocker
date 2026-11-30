// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.database.wake

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "WakeTrustedApp")
data class WakeTrustedAppEntity(
    @PrimaryKey val packageName: String,
    val signers: String,
)

@Dao
interface WakeTrustedAppDao {
    @Query("SELECT * FROM WakeTrustedApp ORDER BY packageName")
    fun observeAll(): Flow<List<WakeTrustedAppEntity>>

    @Query("SELECT * FROM WakeTrustedApp WHERE packageName = :packageName")
    fun observe(packageName: String): Flow<WakeTrustedAppEntity?>

    @Upsert
    suspend fun trust(entry: WakeTrustedAppEntity)

    @Query("DELETE FROM WakeTrustedApp WHERE packageName = :packageName")
    suspend fun untrust(packageName: String)
}
