// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.di

import com.merxury.blocker.BlockConfirmationQueue
import com.merxury.blocker.core.domain.control.BlockConfirmationProvider
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
internal interface BlockConfirmationModule {
    @Binds
    fun bindBlockConfirmationProvider(queue: BlockConfirmationQueue): BlockConfirmationProvider
}
