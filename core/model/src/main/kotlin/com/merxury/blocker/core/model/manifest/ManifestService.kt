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

package com.merxury.blocker.core.model.manifest

import kotlinx.serialization.Serializable

/**
 * Represents a service component declared in the manifest.
 *
 * Services run in the background to perform long-running operations.
 */
@Serializable
data class ManifestService(
    override val name: String,
    override val label: String? = null,
    override val icon: String? = null,
    override val enabled: Boolean = true,
    override val exported: Boolean = false,
    override val exportedExplicit: Boolean? = null,
    override val permission: String? = null,
    override val process: String? = null,
    override val metaData: List<ManifestMetaData> = emptyList(),
    val intentFilters: List<ManifestIntentFilter> = emptyList(),
    val foregroundServiceType: String? = null,
) : ManifestComponent()
