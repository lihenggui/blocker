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

import android.util.Log
import com.merxury.blocker.core.sdkhook.contract.SdkHookContract
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal const val DEFAULT_FRAMEWORK_WAIT_MS: Long = 750L
private const val TAG = "BlockerExtFramework"

/** Framework capabilities read lazily off the [XposedServiceHelper] listener lock. */
internal data class FrameworkInfo(
    val frameworkName: String,
    val apiVersion: Int,
    val supportsRemotePrefs: Boolean,
) {
    val isSupportedApi: Boolean get() = apiVersion >= SdkHookContract.MIN_XPOSED_API_VERSION
}

/** Explicit result of reading a remote preference entry, distinguishing absence from failure/uncertainty. */
internal sealed interface RemotePrefReadResult {
    data class Found(val value: String) : RemotePrefReadResult
    data object Absent : RemotePrefReadResult
    data object Uncertain : RemotePrefReadResult
    data object Failed : RemotePrefReadResult
}

/** Minimal test-friendly facade over a bound [XposedService]. */
internal interface FrameworkService {
    fun readInfo(): FrameworkInfo?
    fun readScope(): Set<String>?
    fun readRemoteString(group: String, key: String): RemotePrefReadResult
    fun writeRemoteString(group: String, key: String, value: String?): Boolean

    /**
     * Asks the user, through the framework, to add [targetPackage] to the module scope. [onAnswer]
     * may run on a Binder thread, or never. Returns false when the request could not be sent.
     */
    fun requestScope(targetPackage: String, onAnswer: (approved: Boolean) -> Unit): Boolean
}

/**
 * Lightweight wrapper over [XposedService]. Performs zero remote IPC during construction so
 * [XposedServiceHelper.OnServiceListener] callbacks stay fast and cannot race with death notices.
 *
 * Tracks groups whose last `commit()` failed because libxposed's `RemotePreferences` mutates its
 * cached local map before sending the remote update; uncertain groups are never advertised as
 * confirmed state until replaced by a successful commit or a fresh service binding.
 */
private class LiveFrameworkService(private val delegate: XposedService) : FrameworkService {
    private val prefsLock = Any()
    private val uncertainGroups: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun readInfo(): FrameworkInfo? = try {
        val name = delegate.frameworkName
        val api = delegate.apiVersion
        val props = delegate.frameworkProperties
        FrameworkInfo(
            frameworkName = name.ifBlank { "Unknown" },
            apiVersion = api,
            supportsRemotePrefs = (props and XposedService.PROP_CAP_REMOTE) != 0L,
        )
    } catch (t: Throwable) {
        Log.w(TAG, "Failed to read framework info", t)
        null
    }

    override fun readScope(): Set<String>? = try {
        delegate.scope.toSet()
    } catch (t: Throwable) {
        Log.w(TAG, "Failed to read module scope", t)
        null
    }

    override fun readRemoteString(group: String, key: String): RemotePrefReadResult = synchronized(prefsLock) {
        if (group in uncertainGroups) return@synchronized RemotePrefReadResult.Uncertain
        try {
            val value = delegate.getRemotePreferences(group).getString(key, null)
            if (value == null) RemotePrefReadResult.Absent else RemotePrefReadResult.Found(value)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to read remote preferences for $group", t)
            RemotePrefReadResult.Failed
        }
    }

    override fun writeRemoteString(group: String, key: String, value: String?): Boolean = synchronized(prefsLock) {
        try {
            val editor = delegate.getRemotePreferences(group).edit()
            if (value == null) editor.remove(key) else editor.putString(key, value)
            // RemotePreferences updates its local cache before the remote IPC runs; serialize reads
            // and writes under prefsLock so concurrent getStatus() never observes unconfirmed state.
            val committed = editor.commit()
            if (committed) {
                uncertainGroups.remove(group)
            } else {
                uncertainGroups.add(group)
            }
            committed
        } catch (t: Throwable) {
            uncertainGroups.add(group)
            Log.w(TAG, "Failed to commit remote preferences for $group", t)
            false
        }
    }

    override fun requestScope(targetPackage: String, onAnswer: (approved: Boolean) -> Unit): Boolean = try {
        delegate.requestScope(
            listOf(targetPackage),
            object : XposedService.OnScopeEventListener {
                override fun onScopeRequestApproved(approved: List<String>) = onAnswer(targetPackage in approved)

                override fun onScopeRequestFailed(message: String) {
                    Log.i(TAG, "Scope request for $targetPackage failed: $message")
                    onAnswer(false)
                }
            },
        )
        true
    } catch (t: Throwable) {
        Log.w(TAG, "Failed to request scope for $targetPackage", t)
        false
    }
}

/**
 * Process-wide holder for bound Vector/LSPosed framework services.
 *
 * Uses a single identity-keyed state map and resettable [MutableStateFlow] for both production
 * callbacks and unit tests so death/rebind ordering stays deterministic and zero IPC runs inside
 * [XposedServiceHelper]'s internal lock.
 */
internal class FrameworkConnection(
    private val registerListener: (
        onBind: (key: Any, service: FrameworkService) -> Unit,
        onDied: (key: Any) -> Unit,
    ) -> Unit = { onBind, onDied ->
        XposedServiceHelper.registerListener(
            object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    onBind(service, LiveFrameworkService(service))
                }

                override fun onServiceDied(service: XposedService) {
                    onDied(service)
                }
            },
        )
    },
) {
    private val started = AtomicBoolean(false)
    private val lock = Any()
    private val liveByKey = IdentityHashMap<Any, FrameworkService>()
    private val deadBeforeBind = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
    private val services = MutableStateFlow<List<FrameworkService>>(emptyList())

    fun ensureStarted() {
        if (!started.compareAndSet(false, true)) return
        try {
            registerListener(::recordServiceBound, ::recordServiceDied)
        } catch (t: Throwable) {
            started.set(false)
            Log.w(TAG, "Failed to register XposedService listener", t)
        }
    }

    internal fun recordServiceBound(key: Any, service: FrameworkService) {
        synchronized(lock) {
            if (deadBeforeBind.remove(key)) {
                return
            }
            liveByKey[key] = service
            services.value = liveByKey.values.toList()
        }
    }

    internal fun recordServiceDied(key: Any) {
        synchronized(lock) {
            if (liveByKey.remove(key) == null) {
                deadBeforeBind.add(key)
            }
            services.value = liveByKey.values.toList()
        }
    }

    fun currentServices(): List<FrameworkService> = services.value

    suspend fun awaitServices(timeoutMs: Long = DEFAULT_FRAMEWORK_WAIT_MS): List<FrameworkService> {
        val current = services.value
        if (current.isNotEmpty()) return current
        if (timeoutMs <= 0L) return emptyList()
        return withTimeoutOrNull(timeoutMs) {
            services.first { it.isNotEmpty() }
        }.orEmpty()
    }

    companion object {
        val instance: FrameworkConnection = FrameworkConnection()
    }
}
