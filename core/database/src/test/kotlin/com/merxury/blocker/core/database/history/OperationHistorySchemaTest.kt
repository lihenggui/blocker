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

package com.merxury.blocker.core.database.history

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.history.OperationSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class OperationHistorySchemaTest {
    @get:Rule val folder = TemporaryFolder()

    private val schemas = File("schemas/com.merxury.blocker.core.database.history.OperationHistoryDatabase")

    private fun createVersion(version: Int, fill: (SQLiteDatabase) -> Unit = {}): Pair<File, JSONObject> {
        val exported = JSONObject(File(schemas, "$version.json").readText()).getJSONObject("database")
        val entities = exported.getJSONArray("entities")
        val tables = List(entities.length()) { entities.getJSONObject(it) }
        val file = folder.newFile("${OPERATION_HISTORY_DATABASE_NAME}_v$version")
        file.delete()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { database ->
            for (table in tables) {
                val tableName = table.getString("tableName")
                database.execSQL(table.getString("createSql").replace("\${TABLE_NAME}", tableName))
                val indices = table.getJSONArray("indices")
                for (i in 0 until indices.length()) {
                    database.execSQL(indices.getJSONObject(i).getString("createSql").replace("\${TABLE_NAME}", tableName))
                }
            }
            fill(database)
            // Leave out the Room identity table so opening the file validates its actual schema.
            database.version = exported.getInt("version")
        }
        return file to exported
    }

    @Test
    fun givenExportedVersionOneSchema_whenOpened_thenMigrationPreservesEntries() = runTest {
        val (file, _) = createVersion(1) { db ->
            db.execSQL("INSERT INTO operation (id, timestamp, source, ref, undone_by_operation_id) VALUES (1, 1000, 'DEBLOATER', 'com.example', NULL)")
            db.execSQL(
                """
                INSERT INTO operation_entry
                (operation_id, user_id, package_name, component_name, component_type, before_pm, after_pm, before_ifw, after_ifw)
                VALUES (1, 0, 'com.example', 'com.example.Share', 'ACTIVITY', 'DEFAULT', 'DISABLED', 'NOT_BLOCKED', 'NOT_BLOCKED'),
                       (1, 0, 'com.example', 'com.example.Uncertain', 'SERVICE', 'DEFAULT', 'UNKNOWN', 'NOT_BLOCKED', 'UNKNOWN')
                """.trimIndent(),
            )
        }

        val room = Room.databaseBuilder(ApplicationProvider.getApplicationContext<Context>(), OperationHistoryDatabase::class.java, file.path)
            .addMigrations(*OPERATION_HISTORY_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            assertThat(room.openHelper.readableDatabase.version).isEqualTo(3)
            val operations = room.operationHistoryDao().observeOperations().first()
            assertThat(operations.single().source).isEqualTo(OperationSource.APP_DETAIL)
            assertThat(operations.single().ref).isEqualTo("com.example")
            val entries = room.operationHistoryDao().getEntries(1)
            assertThat(entries).containsExactly(
                OperationEntryEntity(
                    operationId = 1,
                    userId = 0,
                    packageName = "com.example",
                    componentName = "com.example.Share",
                    componentType = ComponentType.ACTIVITY,
                    beforePm = PmSetting.DEFAULT,
                    afterPm = PmSetting.DISABLED,
                    beforeIfw = IfwBlock.NOT_BLOCKED,
                    afterIfw = IfwBlock.NOT_BLOCKED,
                    pmClaimToken = null,
                    pmUncertain = false,
                    ifwUncertain = false,
                ),
                OperationEntryEntity(
                    operationId = 1,
                    userId = 0,
                    packageName = "com.example",
                    componentName = "com.example.Uncertain",
                    componentType = ComponentType.SERVICE,
                    beforePm = PmSetting.DEFAULT,
                    afterPm = PmSetting.UNKNOWN,
                    beforeIfw = IfwBlock.NOT_BLOCKED,
                    afterIfw = IfwBlock.UNKNOWN,
                    pmClaimToken = null,
                    pmUncertain = true,
                    ifwUncertain = true,
                ),
            )
        } finally {
            room.close()
        }
    }

    @Test
    fun givenExportedVersionTwoSchema_whenOpened_thenMigrationRewritesDebloaterSourceToAppDetail() = runTest {
        val (file, _) = createVersion(2) { db ->
            db.execSQL("INSERT INTO operation (id, timestamp, source, ref, undone_by_operation_id) VALUES (1, 1000, 'DEBLOATER', 'com.example', NULL)")
            db.execSQL("INSERT INTO operation (id, timestamp, source, ref, undone_by_operation_id) VALUES (2, 2000, 'SHARE_CLEANER', NULL, NULL)")
        }

        val room = Room.databaseBuilder(ApplicationProvider.getApplicationContext<Context>(), OperationHistoryDatabase::class.java, file.path)
            .addMigrations(*OPERATION_HISTORY_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            assertThat(room.openHelper.readableDatabase.version).isEqualTo(3)
            val byId = room.operationHistoryDao().observeOperations().first().associateBy { it.id }
            assertThat(byId.getValue(1).source).isEqualTo(OperationSource.APP_DETAIL)
            assertThat(byId.getValue(1).ref).isEqualTo("com.example")
            assertThat(byId.getValue(2).source).isEqualTo(OperationSource.SHARE_CLEANER)
        } finally {
            room.close()
        }
    }

    @Test
    fun givenExportedVersionThreeSchema_whenOpened_thenRoomValidatesTheTables() {
        val (file, exported) = createVersion(3)

        val room = Room.databaseBuilder(ApplicationProvider.getApplicationContext<Context>(), OperationHistoryDatabase::class.java, file.path)
            .addMigrations(*OPERATION_HISTORY_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val database = room.openHelper.readableDatabase
            assertThat(database.version).isEqualTo(3)
            database.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use { cursor ->
                assertThat(cursor.moveToFirst()).isTrue()
                assertThat(cursor.getString(0)).isEqualTo(exported.getString("identityHash"))
            }
        } finally {
            room.close()
        }
    }
}
