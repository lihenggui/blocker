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

package com.merxury.blocker.core.model.system

import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.UserId

/**
 * Trimmed activity match returned by PackageManager intent resolution.
 *
 * Deliberately omits full `ResolveInfo`, `ActivityInfo`, `ApplicationInfo`, `IntentFilter`,
 * bitmaps, and metadata bundles to minimize IPC and memory overhead.
 */
data class ResolvedActivityMatch(
    val id: ComponentId,
    val user: UserId,
    val aliasTarget: ComponentId?,
    val exported: Boolean,
    val permission: String?,
    val labelRes: Int,
    val iconRes: Int,
    val nonLocalizedLabel: String?,
    val resolvePackageName: String?,
)
