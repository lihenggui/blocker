/*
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

package com.merxury.blocker.core.designsystem.component

import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.merxury.blocker.core.designsystem.R
import com.merxury.blocker.core.designsystem.theme.BlockerTheme

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BlockerLoadingWheel(
    modifier: Modifier = Modifier,
    contentDesc: String = stringResource(id = R.string.core_designsystem_loading),
) {
    LoadingIndicator(
        modifier = modifier
            .semantics { contentDescription = contentDesc }
            .testTag("loadingWheel"),
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BlockerOverlayLoadingWheel(
    contentDesc: String,
    modifier: Modifier = Modifier,
) {
    ContainedLoadingIndicator(
        modifier = modifier
            .semantics { contentDescription = contentDesc }
            .testTag("loadingWheel"),
    )
}

@PreviewThemes
@Composable
private fun BlockerLoadingWheelPreview() {
    BlockerTheme {
        Surface {
            BlockerLoadingWheel(contentDesc = "LoadingWheel")
        }
    }
}

@PreviewThemes
@Composable
private fun BlockerOverlayLoadingWheelPreview() {
    BlockerTheme {
        Surface {
            BlockerOverlayLoadingWheel(contentDesc = "LoadingWheel")
        }
    }
}
