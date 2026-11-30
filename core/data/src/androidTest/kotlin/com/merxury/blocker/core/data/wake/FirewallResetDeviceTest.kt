// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.data.wake

import android.os.Build
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.merxury.blocker.core.data.repository.userdata.UserDataRepository
import com.merxury.blocker.core.model.data.ControllerType
import com.merxury.blocker.core.model.ifw.IfwResult
import com.merxury.blocker.core.wake.ManagedWakeReset
import com.merxury.core.ifw.IfwStore
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.lsposed.hiddenapibypass.HiddenApiBypass
import javax.inject.Inject
import kotlin.test.assertEquals
import kotlin.test.assertNull

private const val TAG = "FirewallResetDeviceTest"

/**
 * Runs the reset [ResetIfwWorker][com.merxury.blocker.core.rule.work.ResetIfwWorker] uses, with the
 * production IFW store and privileged channel, and records requests to reset wake rules. The rule
 * files are placed in `/data/system/ifw` before the run and listed after it.
 *
 * Argument `firewallReset=<case>`: `root` (su allows this package; the controller type is root),
 * `shizuku-root` (Shizuku runs as root and allows this package, su does not) or `shizuku-shell`
 * (Shizuku runs as the shell). Without it every test is skipped.
 */
@HiltAndroidTest
class FirewallResetDeviceTest {

    @get:Rule
    val hilt = HiltAndroidRule(this)

    @Inject
    lateinit var repository: FirewallResetRepository

    @Inject
    lateinit var userData: UserDataRepository

    @Inject
    lateinit var store: IfwStore

    private val case: String? = InstrumentationRegistry.getArguments().getString("firewallReset")
    private val wakeResetTargets = mutableListOf<String?>()

    @BindValue
    @JvmField
    val managedWakeReset = ManagedWakeReset { target ->
        wakeResetTargets += target
        case != "shizuku-shell"
    }

    @Before
    fun allowHiddenApis() {
        // The Shizuku transport calls hidden interfaces in this process, as the app does.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) HiddenApiBypass.addHiddenApiExemptions("")
    }

    /**
     * Skips unless the case is one of [cases], then injects. Only the test that runs injects: each
     * injection builds a new graph, and a second one would open the same DataStore files again.
     */
    private fun runCase(vararg cases: String) {
        assumeTrue(case in cases)
        hilt.inject()
    }

    @Test
    fun givenDamagedValidAndOwnRuleFiles_whenResetAll_thenEveryOneDeleted() = runBlocking<Unit> {
        runCase("root", "shizuku-root")
        userData.setControllerType(if (case == "root") ControllerType.PM else ControllerType.SHIZUKU)
        val before = (store.ruleFileNames() as IfwResult.Success).value
        val reported = mutableListOf<String>()

        val removed = repository.reset(null) { pkg, index, total -> reported += "$pkg $index/$total" }

        Log.i(TAG, "$case: files before $before, removed $removed, reported $reported")
        assertEquals(before.size, removed)
        assertEquals(IfwResult.Success(emptyList()), store.ruleFileNames())
        assertEquals(listOf<String?>(null), wakeResetTargets)
    }

    /**
     * Argument `resetPackage=<package>`: the one package whose file is reset; the other files
     * placed before the run must stay.
     */
    @Test
    fun givenSeveralRuleFiles_whenResetOnePackage_thenOnlyItsFileDeleted() = runBlocking<Unit> {
        val target = InstrumentationRegistry.getArguments().getString("resetPackage")
        assumeTrue(target != null)
        runCase("root", "shizuku-root")
        userData.setControllerType(if (case == "root") ControllerType.PM else ControllerType.SHIZUKU)
        val before = (store.ruleFileNames() as IfwResult.Success).value

        val removed = repository.reset(target) { _, _, _ -> }

        val after = (store.ruleFileNames() as IfwResult.Success).value
        Log.i(TAG, "$case: files before $before, removed $removed for $target, after $after")
        assertEquals(1, removed)
        assertEquals(before - target, after)
        assertEquals(listOf(target), wakeResetTargets)
    }

    @Test
    fun givenShellIdentity_whenResetAll_thenNoAccessAndNothingDeleted() = runBlocking<Unit> {
        runCase("shizuku-shell")
        userData.setControllerType(ControllerType.SHIZUKU)

        val removed = repository.reset(null) { pkg, _, _ -> error("Asked to delete $pkg as the shell") }

        Log.i(TAG, "$case: removed $removed")
        assertNull(removed)
        assertEquals(listOf<String?>(null), wakeResetTargets)
    }
}
