/*
 * Copyright 2025 Blocker
 * Copyright 2022 The Android Open Source Project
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

package com.merxury.blocker

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.merxury.blocker.MainActivityUiState.Loading
import com.merxury.blocker.MainActivityUiState.Success
import com.merxury.blocker.core.data.repository.userdata.UserDataRepository
import com.merxury.blocker.core.designsystem.theme.IconThemingState
import com.merxury.blocker.core.domain.control.BlockWarning
import com.merxury.blocker.core.model.preference.DarkThemeConfig
import com.merxury.blocker.core.model.preference.UserPreferenceData
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import java.util.Collections
import javax.inject.Inject

@HiltViewModel
class MainActivityViewModel @Inject internal constructor(
    userDataRepository: UserDataRepository,
    private val confirmations: BlockConfirmationQueue,
) : ViewModel(confirmations.attachHost()) {
    private val iconThemingState = MutableStateFlow(IconThemingState())

    val uiState: StateFlow<MainActivityUiState> = combine(
        userDataRepository.userData,
        iconThemingState,
        confirmations.pending,
    ) { userData, icons, dialog ->
        Success(userData, icons, dialog)
    }.stateIn(
        scope = viewModelScope,
        initialValue = Loading,
        started = SharingStarted.WhileSubscribed(5_000),
    )

    fun onBlockDecision(dialog: BlockDialogState, proceed: Boolean) {
        confirmations.answer(dialog, proceed)
    }

    fun updateIconThemingState(state: IconThemingState) {
        iconThemingState.value = state
    }
}

/** Each prompt has its own identity, even when its text matches the previous prompt. */
@Immutable
class BlockDialogState internal constructor(warning: BlockWarning) {
    val batch = warning.batch
    val total = warning.total
    val services: List<String> = Collections.unmodifiableList(warning.syncAdapters.map { it.flatten() })
    val systemPackages: List<String> = Collections.unmodifiableList(warning.systemPackages.toList())
    val lookupFailed = warning.lookupFailed
    val canContinue = warning.canContinue
}

sealed interface MainActivityUiState {
    val iconThemingState: IconThemingState
    val blockDialog: BlockDialogState?

    data object Loading : MainActivityUiState {
        override val iconThemingState = IconThemingState()
        override val blockDialog = null
    }

    data class Success(
        val userData: UserPreferenceData,
        override val iconThemingState: IconThemingState,
        override val blockDialog: BlockDialogState?,
    ) : MainActivityUiState {
        override val shouldUseDynamicTheming = userData.useDynamicColor

        override fun shouldUseDarkTheme(isSystemDarkTheme: Boolean) = when (userData.darkThemeConfig) {
            DarkThemeConfig.FOLLOW_SYSTEM -> isSystemDarkTheme
            DarkThemeConfig.LIGHT -> false
            DarkThemeConfig.DARK -> true
        }
    }

    /**
     * Returns `true` if the state wasn't loaded yet and it should keep showing the splash screen.
     */
    fun shouldKeepSplashScreen() = this is Loading

    /**
     * Returns `true` if the dynamic color is enabled.
     */
    val shouldUseDynamicTheming: Boolean get() = false

    /**
     * Returns `true` if dark theme should be used.
     */
    fun shouldUseDarkTheme(isSystemDarkTheme: Boolean) = isSystemDarkTheme
}
