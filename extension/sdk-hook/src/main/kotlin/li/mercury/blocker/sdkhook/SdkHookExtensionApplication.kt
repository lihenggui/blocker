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

import android.app.Application

/**
 * Registers the libxposed service listener as early as possible during process startup so cold
 * IPC requests can observe an already-bound framework service. Safe under Direct Boot (touches no
 * credential-encrypted storage).
 */
class SdkHookExtensionApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        FrameworkConnection.instance.ensureStarted()
    }
}
