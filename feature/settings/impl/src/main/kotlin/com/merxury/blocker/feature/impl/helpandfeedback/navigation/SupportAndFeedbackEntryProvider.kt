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

package com.merxury.blocker.feature.impl.helpandfeedback.navigation

import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavKey
import com.merxury.blocker.core.navigation.Navigator
import com.merxury.blocker.core.ui.LocalSnackbarHostState
import com.merxury.blocker.feature.impl.helpandfeedback.SupportAndFeedbackScreen
import com.merxury.blocker.feature.settings.api.navigation.SupportAndFeedbackNavKey
import com.merxury.blocker.feature.settings.api.navigation.navigateToLicenses

fun EntryProviderScope<NavKey>.supportAndFeedbackEntry(navigator: Navigator) {
    entry<SupportAndFeedbackNavKey> { key ->
        val snackbarHostState = LocalSnackbarHostState.current
        SupportAndFeedbackScreen(
            onNavigationClick = { navigator.goBackFrom(key) },
            navigateToLicenses = navigator::navigateToLicenses,
            snackbarHostState = snackbarHostState,
        )
    }
}
