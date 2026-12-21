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

package com.merxury.blocker.core.privileged.shizuku

import android.app.ActivityManagerNative
import android.app.IActivityManager
import android.content.Context
import android.content.pm.IPackageInstaller
import android.content.pm.IPackageManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.IDeviceIdleController
import android.os.IUserManager
import com.android.internal.app.IAppOpsService
import com.merxury.blocker.core.di.ApplicationScope
import com.merxury.blocker.core.dispatchers.BlockerDispatchers.IO
import com.merxury.blocker.core.dispatchers.Dispatcher
import com.merxury.blocker.core.model.privileged.CallFailure
import com.merxury.blocker.core.model.privileged.CallResult
import com.merxury.blocker.core.model.privileged.ChannelState
import com.merxury.blocker.core.model.privileged.PrivilegedIdentity
import com.merxury.blocker.core.model.privileged.UnavailableReason
import com.merxury.blocker.core.privileged.AbstractPrivilegedTransport
import com.merxury.blocker.core.privileged.ChannelLostException
import com.merxury.blocker.core.privileged.PrivilegedCall
import com.merxury.blocker.core.privileged.SystemServices
import com.merxury.blocker.core.privileged.identityOfUid
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runs calls in this process against system services reached through Shizuku or Sui, as the
 * uid the Shizuku server runs as: root, the system uid, or the shell when Shizuku was started
 * through adb. When Shizuku runs as the shell (uid 2000), it probes whether `su` is available
 * inside the Shizuku shell (as on Android `userdebug` builds); if `su` yields uid 0, the channel
 * reports [PrivilegedIdentity.ROOT] and runs all calls inside the `su`-elevated helper process
 * managed by [ShizukuUserService].
 *
 * Connecting asks for the Shizuku permission when it has not been granted yet; connecting without
 * a prompt waits briefly for the binder and leaves the channel [UnavailableReason.DENIED] instead.
 *
 * Without `su` elevation, a call that [PrivilegedCall.needsPrivilegedProcess] runs in
 * [ShizukuUserService] instead, and one that [PrivilegedCall.needsSystemFiles] runs only when the
 * server's identity can write system files, as root or the system uid; as the shell it fails with
 * [CallFailure.NotPermitted] and starts nothing.
 *
 * Shizuku's binder events keep [state] current without a prompt: when the binder dies a ready
 * channel becomes [UnavailableReason.NOT_RUNNING], and when a new binder arrives a channel that is
 * ready, or waiting for Shizuku to run, becomes ready as the uid the new server runs as (probing
 * `su` when that uid is the shell), if the permission is granted. The listeners are registered
 * once, for the life of this singleton.
 */
@Singleton
internal class ShizukuTransport(
    private val initializer: ShizukuInitializer,
    private val shizuku: ShizukuApi,
    private val system: SystemServices,
    private val userService: ShizukuUserService,
    private val ioDispatcher: CoroutineDispatcher,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
) : AbstractPrivilegedTransport() {

    @Inject constructor(
        initializer: ShizukuInitializer,
        shizuku: ShizukuApi,
        system: ShizukuSystemServices,
        userService: ShizukuUserService,
        @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
        @ApplicationScope scope: CoroutineScope,
    ) : this(initializer, shizuku, system as SystemServices, userService, ioDispatcher, scope)

    @Volatile
    private var elevatedViaSu = false

    private val binderLock = Any()
    private var binderGeneration = 0L
    private var binderProbeJob: Job? = null

    init {
        shizuku.addBinderDeadListener { onBinderDead() }
        shizuku.addBinderReceivedListener { onBinderReceived() }
    }

    override suspend fun acquire(): ChannelState = resolveState(initializer.registerShizuku())

    override suspend fun acquireIfGranted(): ChannelState = resolveState(initializer.registerShizukuIfGranted())

    private suspend fun resolveState(result: RegisterShizukuResult): ChannelState {
        cancelPendingBinderProbe()
        return when (result) {
            is RegisterShizukuResult.Granted -> resolveGranted(result.uid)

            RegisterShizukuResult.Denied -> {
                elevatedViaSu = false
                ChannelState.Unavailable(UnavailableReason.DENIED)
            }

            RegisterShizukuResult.NotRunning -> {
                elevatedViaSu = false
                ChannelState.Unavailable(UnavailableReason.NOT_RUNNING)
            }

            RegisterShizukuResult.UnsupportedVersion -> {
                elevatedViaSu = false
                ChannelState.Unavailable(UnavailableReason.UNSUPPORTED_VERSION)
            }

            RegisterShizukuResult.TimedOut -> {
                elevatedViaSu = false
                ChannelState.Unavailable(UnavailableReason.TIMED_OUT)
            }

            // DefaultShizukuInitializer has logged the cause.
            is RegisterShizukuResult.Failed -> {
                elevatedViaSu = false
                ChannelState.Unavailable(UnavailableReason.FAILED)
            }
        }
    }

    private suspend fun resolveGranted(uid: Int): ChannelState {
        val base = identityOfUid(uid) ?: run {
            elevatedViaSu = false
            Timber.e("Shizuku runs as uid $uid, which is not root, system or the shell")
            return ChannelState.Unavailable(UnavailableReason.FAILED)
        }
        if (base == PrivilegedIdentity.SHELL) {
            val suRoot = probeSuRoot()
            elevatedViaSu = suRoot
            if (suRoot) {
                Timber.i("Shizuku runs as shell, elevated to root via su")
                return ChannelState.Ready(PrivilegedIdentity.ROOT)
            }
        } else {
            elevatedViaSu = false
        }
        return ChannelState.Ready(base)
    }

    private suspend fun probeSuRoot(): Boolean = withContext(ioDispatcher) {
        try {
            userService.canElevateToRoot()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Cannot probe su root through Shizuku shell")
            false
        }
    }

    override suspend fun <R> send(call: PrivilegedCall<R>): CallResult<R> = withContext(ioDispatcher) {
        if (!shizuku.pingBinder()) {
            elevatedViaSu = false
            throw ChannelLostException(UnavailableReason.NOT_RUNNING, "Shizuku is not running")
        }
        synchronized(binderLock) { binderProbeJob }?.join()
        val useSuRoot = elevatedViaSu
        val inProcess = !useSuRoot && !call.needsPrivilegedProcess
        val identity = (state.value as? ChannelState.Ready)?.identity
        if (call.needsSystemFiles && identity?.canWriteSystemFiles != true) {
            return@withContext CallResult.Failure(CallFailure.NotPermitted("$call needs Shizuku running as root or system, not $identity"))
        }
        try {
            when {
                useSuRoot -> userService.runAsSuRoot(call)
                inProcess -> CallResult.Success(call.run(system))
                else -> userService.run(call)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ChannelLostException) {
            elevatedViaSu = false
            throw e
        } catch (e: Exception) {
            // Shizuku reports its own death in several ways, most of them a bare RuntimeException.
            if (!shizuku.pingBinder()) {
                elevatedViaSu = false
                throw ChannelLostException(UnavailableReason.NOT_RUNNING, "Shizuku stopped", e)
            }
            throw e
        }
    }

    private fun onBinderDead() {
        cancelPendingBinderProbe()
        elevatedViaSu = false
        userService.reset()
        updateState { current ->
            if (current is ChannelState.Ready) NOT_RUNNING else current
        }
    }

    // Never asks for the permission: a listener must not show a prompt.
    private fun onBinderReceived() {
        val generation = synchronized(binderLock) {
            binderProbeJob?.cancel()
            binderProbeJob = null
            ++binderGeneration
        }
        elevatedViaSu = false
        // A new server may run as another uid; its user services are new too.
        userService.reset()
        // A refusal or a failure stands until the next connect.
        val current = state.value
        if (current !is ChannelState.Ready && current != NOT_RUNNING) return
        val next = try {
            if (shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                identityOfUid(shizuku.getUid())?.let { ChannelState.Ready(it) }
                    ?: ChannelState.Unavailable(UnavailableReason.FAILED)
            } else {
                ChannelState.Unavailable(UnavailableReason.DENIED)
            }
        } catch (e: Exception) {
            Timber.e(e, "Cannot read the state of the new Shizuku binder")
            ChannelState.Unavailable(UnavailableReason.FAILED)
        }
        if (next == ChannelState.Ready(PrivilegedIdentity.SHELL)) {
            val job = scope.launch(ioDispatcher) {
                val suRoot = probeSuRoot()
                synchronized(binderLock) {
                    if (binderGeneration != generation) return@launch
                    elevatedViaSu = suRoot
                }
                val resolved = ChannelState.Ready(if (suRoot) PrivilegedIdentity.ROOT else PrivilegedIdentity.SHELL)
                publishBinderState(resolved)
            }
            synchronized(binderLock) {
                if (binderGeneration == generation) binderProbeJob = job else job.cancel()
            }
            return
        }
        if (next !is ChannelState.Ready) Timber.w("Shizuku is back, but the channel stays unavailable: $next")
        publishBinderState(next)
    }

    private fun publishBinderState(next: ChannelState) {
        updateState { current ->
            when {
                // A ready channel may now run as another uid, or no longer be allowed.
                current is ChannelState.Ready -> next

                current == NOT_RUNNING && next is ChannelState.Ready -> next

                else -> current
            }
        }
    }

    private fun cancelPendingBinderProbe() {
        synchronized(binderLock) {
            binderGeneration++
            binderProbeJob?.cancel()
            binderProbeJob = null
        }
    }

    private companion object {
        val NOT_RUNNING = ChannelState.Unavailable(UnavailableReason.NOT_RUNNING)
    }
}

/** The system services as reached through Shizuku, in this process. */
internal class ShizukuSystemServices @Inject constructor(
    @ApplicationContext private val context: Context,
) : SystemServices {
    override val packageManager: IPackageManager by lazy { IPackageManager.Stub.asInterface(service("package")) }

    override val activityManager: IActivityManager by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            IActivityManager.Stub.asInterface(service("activity"))
        } else {
            ActivityManagerNative.asInterface(service("activity"))
        }
    }

    override val userManager: IUserManager by lazy { IUserManager.Stub.asInterface(service("user")) }

    override val appOps: IAppOpsService by lazy { IAppOpsService.Stub.asInterface(service("appops")) }

    override val deviceIdle: IDeviceIdleController by lazy { IDeviceIdleController.Stub.asInterface(service("deviceidle")) }

    // The binder the package manager hands out would be called as this app; wrap it too.
    override val packageInstaller: IPackageInstaller by lazy {
        IPackageInstaller.Stub.asInterface(ShizukuBinderWrapper(packageManager.packageInstaller.asBinder()))
    }

    override val callerPackage: String get() = context.packageName

    override val callerUid: Int get() = Shizuku.getUid()

    private fun service(name: String) = ShizukuBinderWrapper(
        checkNotNull(SystemServiceHelper.getSystemService(name)) { "No $name service" },
    )
}
