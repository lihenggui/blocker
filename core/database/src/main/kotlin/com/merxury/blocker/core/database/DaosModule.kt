/*
 * Copyright 2025 Blocker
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

package com.merxury.blocker.core.database

import com.merxury.blocker.core.database.autorule.AutoRuleDao
import com.merxury.blocker.core.database.autorule.AutoRuleDatabase
import com.merxury.blocker.core.database.cache.ActivityManifestDao
import com.merxury.blocker.core.database.cache.ComponentCacheDao
import com.merxury.blocker.core.database.cache.ComponentCacheDatabase
import com.merxury.blocker.core.database.catalog.CatalogDao
import com.merxury.blocker.core.database.catalog.CatalogDatabase
import com.merxury.blocker.core.database.history.OperationHistoryDao
import com.merxury.blocker.core.database.history.OperationHistoryDatabase
import com.merxury.blocker.core.database.record.BlockerRecordsDatabase
import com.merxury.blocker.core.database.record.PmBlockRecordDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
internal object DaosModule {
    @Provides
    fun provideCatalogDao(database: CatalogDatabase): CatalogDao = database.catalogDao()

    @Provides
    fun provideComponentCacheDao(database: ComponentCacheDatabase): ComponentCacheDao = database.componentCacheDao()

    @Provides
    fun provideActivityManifestDao(database: ComponentCacheDatabase): ActivityManifestDao = database.activityManifestDao()

    @Provides
    fun providePmBlockRecordDao(database: BlockerRecordsDatabase): PmBlockRecordDao = database.pmBlockRecordDao()

    @Provides
    fun provideOperationHistoryDao(database: OperationHistoryDatabase): OperationHistoryDao = database.operationHistoryDao()

    @Provides
    fun provideAutoRuleDao(database: AutoRuleDatabase): AutoRuleDao = database.autoRuleDao()
}
