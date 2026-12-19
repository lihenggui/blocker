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

package li.mercury.blocker.sdkhook

import java.util.concurrent.CopyOnWriteArrayList

private const val ANDROID_BOOT_CLASS_LOADER = "java.lang.BootClassLoader"

/**
 * Explicit registry of ClassLoaders accepted as defining owners for target-app SDK classes.
 *
 * All comparisons use strict reference identity (`===`) so custom `ClassLoader.equals()`
 * overrides cannot spoof ownership, and boot/framework or Extension Pack loaders are always
 * rejected.
 */
internal class SdkLoaderOwnership(
    private val moduleClassLoader: ClassLoader? = SdkInitHookModule::class.java.classLoader,
    private val bootClassLoader: ClassLoader? = Any::class.java.classLoader,
) {
    private val accepted = CopyOnWriteArrayList<ClassLoader>()

    /**
     * Registers [loader] as an accepted target-package ClassLoader.
     * Returns `true` when [loader] was newly added, or `false` if rejected or already present.
     */
    fun register(loader: ClassLoader?): Boolean {
        if (loader == null || isForbiddenLoader(loader)) return false
        synchronized(accepted) {
            if (accepted.any { it === loader }) return false
            accepted.add(loader)
            return true
        }
    }

    /** Returns `true` iff [definingLoader] is explicitly registered by reference identity (`===`). */
    fun isAcceptedDefiningLoader(definingLoader: ClassLoader?): Boolean {
        if (definingLoader == null || isForbiddenLoader(definingLoader)) return false
        return accepted.any { it === definingLoader }
    }

    /**
     * Returns accepted loaders in reverse registration order so newly attached unpacked loaders
     * are consulted before earlier stub loaders.
     */
    fun loadersNewestFirst(): List<ClassLoader> = accepted.toList().asReversed()

    private fun isForbiddenLoader(loader: ClassLoader): Boolean {
        if (bootClassLoader != null && loader === bootClassLoader) return true
        if (moduleClassLoader != null && loader === moduleClassLoader) return true
        return loader.javaClass.name == ANDROID_BOOT_CLASS_LOADER
    }
}
