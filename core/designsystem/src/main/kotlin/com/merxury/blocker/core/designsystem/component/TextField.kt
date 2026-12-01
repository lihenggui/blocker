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

package com.merxury.blocker.core.designsystem.component

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.merxury.blocker.core.designsystem.R
import com.merxury.blocker.core.designsystem.icon.BlockerIcons
import com.merxury.blocker.core.designsystem.theme.BlockerTheme

/**
 * A rounded search field with a clear button.
 *
 * @param focusOnStart whether the field takes the focus, which opens the keyboard, when first shown
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BlockerSearchTextField(
    onSearchQueryChange: (String) -> Unit,
    onSearchTrigger: (String) -> Unit,
    modifier: Modifier = Modifier,
    searchQuery: String = "",
    placeholder: @Composable (() -> Unit)? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default.copy(imeAction = ImeAction.Done),
    focusOnStart: Boolean = true,
) {
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    var isFieldFocused by remember { mutableStateOf(false) }

    val onSearchExplicitlyTriggered = {
        keyboardController?.hide()
        onSearchTrigger(searchQuery)
    }
    TextField(
        value = searchQuery,
        colors = TextFieldDefaults.colors(
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
        ),
        leadingIcon = {
            Icon(
                imageVector = BlockerIcons.Search,
                contentDescription = stringResource(id = R.string.core_designsystem_search_icon),
                tint = MaterialTheme.colorScheme.onSurface,
            )
        },
        trailingIcon = {
            val motion = MaterialTheme.motionScheme
            AnimatedVisibility(
                visible = searchQuery.isNotEmpty(),
                enter = fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), initialScale = 0.8f),
                exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = 0.8f),
            ) {
                IconButton(
                    onClick = {
                        onSearchQueryChange("")
                    },
                ) {
                    Icon(
                        imageVector = BlockerIcons.Clear,
                        contentDescription = stringResource(id = R.string.core_designsystem_clear_search_text_content_desc),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        },
        onValueChange = {
            if (!it.contains("\n")) {
                onSearchQueryChange(it)
            }
        },
        modifier = modifier
            .padding(horizontal = 16.dp, vertical = 2.dp)
            .focusRequester(focusRequester)
            .onFocusChanged { isFieldFocused = it.isFocused }
            .onPreviewKeyEvent { event ->
                if (isFieldFocused && event.key == Key.Enter) {
                    // Consume KeyDown before the text field can handle it as an IME action.
                    if (event.type == KeyEventType.KeyUp) onSearchExplicitlyTriggered()
                    true
                } else {
                    false
                }
            }
            .testTag("BlockerSearchTextField"),
        placeholder = placeholder,
        maxLines = 1,
        singleLine = true,
        keyboardOptions = keyboardOptions,
        keyboardActions = KeyboardActions(
            onDone = { onSearchExplicitlyTriggered() },
            onSearch = { onSearchExplicitlyTriggered() },
        ),
        shape = RoundedCornerShape(56.dp),
    )
    LaunchedEffect(Unit) {
        if (focusOnStart) focusRequester.requestFocus()
    }
}

@Composable
@Preview
private fun BlockerTextFieldPreview() {
    BlockerTheme {
        Surface {
            BlockerSearchTextField(
                onSearchQueryChange = {},
                onSearchTrigger = {},
                placeholder = {
                    Text(text = "test")
                },
            )
        }
    }
}
