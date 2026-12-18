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

package com.merxury.blocker.core.data.device

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.merxury.blocker.core.appcontrol.AppControl
import com.merxury.blocker.core.control.ComponentControl
import com.merxury.blocker.core.control.ComponentControlPersistence
import com.merxury.blocker.core.control.PackageLocks
import com.merxury.blocker.core.data.history.OperationRecorder
import com.merxury.blocker.core.data.history.OperationScope
import com.merxury.blocker.core.database.cache.ComponentCacheDatabase
import com.merxury.blocker.core.database.history.OperationHistoryDatabase
import com.merxury.blocker.core.database.record.BlockerRecordsDatabase
import com.merxury.blocker.core.database.wake.WakeHistoryDatabase
import com.merxury.blocker.core.datastore.AppProperties
import com.merxury.blocker.core.datastore.BlockerAppPropertiesDataStore
import com.merxury.blocker.core.datastore.BlockerPreferencesDataSource
import com.merxury.blocker.core.datastore.UserPreferences
import com.merxury.blocker.core.datastore.test.InMemoryDataStore
import com.merxury.blocker.core.model.ComponentType
import com.merxury.blocker.core.model.component.AppKey
import com.merxury.blocker.core.model.component.ComponentDeclaration
import com.merxury.blocker.core.model.component.ComponentId
import com.merxury.blocker.core.model.component.ComponentKey
import com.merxury.blocker.core.model.component.ControlLayer
import com.merxury.blocker.core.model.component.ControlState
import com.merxury.blocker.core.model.component.IfwBlock
import com.merxury.blocker.core.model.component.PmSetting
import com.merxury.blocker.core.model.component.UIDS_PER_USER
import com.merxury.blocker.core.model.component.UserId
import com.merxury.blocker.core.model.control.ComponentOutcome
import com.merxury.blocker.core.model.control.ComponentWriteObserver
import com.merxury.blocker.core.model.control.ControlEvent
import com.merxury.blocker.core.model.control.ControlFailure
import com.merxury.blocker.core.model.control.ControlGoal
import com.merxury.blocker.core.model.control.ControlRequest
import com.merxury.blocker.core.model.control.ControlResult
import com.merxury.blocker.core.model.history.OperationSource
import com.merxury.blocker.core.model.privileged.CallFailure
import com.merxury.blocker.core.model.privileged.CallResult
import com.merxury.blocker.core.model.system.AppEnabledSetting
import com.merxury.blocker.core.model.system.DeviceUser
import com.merxury.blocker.core.model.system.InstalledApkSet
import com.merxury.blocker.core.model.system.InstalledApp
import com.merxury.blocker.core.model.system.PlatformActivityDeclaration
import com.merxury.blocker.core.model.system.ReadFailure
import com.merxury.blocker.core.model.system.ReadResult
import com.merxury.blocker.core.model.system.UserKind
import com.merxury.blocker.core.system.PackageRevision
import com.merxury.blocker.core.system.SystemPackageReader
import com.merxury.blocker.core.testing.controller.FakeIfwFileSystem
import com.merxury.blocker.core.testing.controller.FakePrivilegedChannel
import com.merxury.core.ifw.di.IfwModule
import com.merxury.core.ifw.xml.IfwXmlDeserializer
import com.merxury.core.ifw.xml.IfwXmlSerializer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.junit.After
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlin.time.Clock
import kotlin.time.Instant

internal const val PKG = "com.example"
internal const val OTHER_PKG = "com.example.other"

/** The package the repositories are told Blocker has. */
internal const val SELF_PKG = "com.merxury.blocker.test"
internal val OWNER = UserId(0)
internal val WORK = UserId(10)

internal fun deviceUser(id: UserId) = DeviceUser(
    id = id,
    name = "User ${id.value}",
    kind = if (id == OWNER) UserKind.OWNER else UserKind.WORK_PROFILE,
    parent = if (id == OWNER) null else OWNER,
    running = true,
)

internal fun installedApp(
    packageName: String,
    user: UserId = OWNER,
    lastUpdateTime: Long = 2_000,
    enabledSetting: AppEnabledSetting = AppEnabledSetting.DEFAULT,
) = InstalledApp(
    key = AppKey(packageName, user),
    uid = 10_000 + user.value * UIDS_PER_USER,
    label = "Label of $packageName",
    versionName = "1.0",
    versionCode = 1,
    isSystem = false,
    enabled = !enabledSetting.isDisabled,
    enabledSetting = enabledSetting,
    apkPath = "/data/app/$packageName/base.apk",
    dataDir = null,
    firstInstallTime = Instant.fromEpochMilliseconds(1_000),
    lastUpdateTime = Instant.fromEpochMilliseconds(lastUpdateTime),
    minSdk = 26,
    targetSdk = 35,
)

internal fun declaration(simpleName: String, type: ComponentType = ComponentType.ACTIVITY, packageName: String = PKG) = ComponentDeclaration(ComponentId(packageName, "$packageName.$simpleName"), type, exported = true, enabledInManifest = true)

/** The repositories under test over a real in-memory cache, a fake system and a real rule store. */
abstract class DeviceRepositoryTestBase(queryExecutor: Executor? = null) {
    internal val db: ComponentCacheDatabase = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), ComponentCacheDatabase::class.java)
        .allowMainThreadQueries()
        .apply { queryExecutor?.let { setQueryExecutor(it).setTransactionExecutor(it) } }
        .build()
    internal val dao = db.componentCacheDao()
    internal val recordsDb: BlockerRecordsDatabase = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), BlockerRecordsDatabase::class.java)
        .allowMainThreadQueries()
        .apply { queryExecutor?.let { setQueryExecutor(it).setTransactionExecutor(it) } }
        .build()
    internal val recordDao = recordsDb.pmBlockRecordDao()
    internal val pmBlocks = PmBlockRecords(recordDao)
    internal val applicationContext: Context = ApplicationProvider.getApplicationContext()
    internal val appProperties = InMemoryDataStore(AppProperties.getDefaultInstance())
    internal val properties = BlockerAppPropertiesDataStore(appProperties)
    internal val preferences = BlockerPreferencesDataSource(InMemoryDataStore(UserPreferences.getDefaultInstance()))
    internal val wakeDb: WakeHistoryDatabase = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), WakeHistoryDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    internal val seeder = InstalledAppDbPmBlockRecordSeeder(applicationContext, Dispatchers.IO, properties, preferences, pmBlocks, wakeDb.history())
    internal val system = FakeSystem()
    internal val files = FakeIfwFileSystem()
    internal val store = IfwModule.providesIfwStore(files, IfwXmlSerializer(), IfwXmlDeserializer(), "com.merxury.blocker.test")
    internal val channel = FakePrivilegedChannel()
    internal val packageLocks = PackageLocks()
    internal val componentControl = FakeComponentControl(packageLocks, system)
    internal val appControl = FakeAppControl(system)
    internal val users = LocalDeviceUserRepository(dao, system, channel, pmBlocks)
    internal var elapsedRealtime: () -> Long = { 0L }
    internal val controlActivity = PackageControlActivity { elapsedRealtime() }
    internal val apps = LocalInstalledAppRepository(dao, system, users, appControl, pmBlocks, controlActivity, packageLocks)

    /** Starts collecting the rule store's changes in [scope], as the app scope would. */
    internal fun components(
        scope: CoroutineScope,
        control: ComponentControl = componentControl,
        readInstallationStamp: suspend (AppKey) -> String? = { app ->
            system.apps[app]?.let { "${it.firstInstallTime.toEpochMilliseconds()}/test-sig" }
        },
        nextClaimToken: () -> String = { UUID.randomUUID().toString() },
        claimedWakeBlocks: suspend (UserId, Set<ComponentId>) -> List<ComponentId> = { _, _ -> emptyList() },
    ) = LocalComponentStatusRepository(
        dao,
        apps,
        PackageStateReader(dao, system, store, channel, apps),
        control,
        pmBlocks,
        channel,
        store,
        scope,
        AppKey(SELF_PKG, OWNER),
        system,
        controlActivity,
        packageLocks,
        claimedWakeBlocks,
        readInstallationStamp,
        nextClaimToken,
    )

    internal fun realControl(
        beforeWrite: () -> Unit = {},
    ): ComponentControl = InMemoryComponentControl(
        channel = channel,
        system = system,
        store = store,
        locks = packageLocks,
        beforeWrite = beforeWrite,
    )

    private val historyDatabase = lazy {
        Room.inMemoryDatabaseBuilder(applicationContext, OperationHistoryDatabase::class.java).build()
    }
    internal val historyDb by historyDatabase

    internal suspend fun operation(): OperationScope = OperationRecorder({ historyDb.operationHistoryDao() }, Clock.System).withOperation(OperationSource.APP_DETAIL) { it }

    @After
    fun closeDatabase() {
        db.close()
        recordsDb.close()
        wakeDb.close()
        if (historyDatabase.isInitialized()) historyDb.close()
    }
}

/**
 * Users, apps, declarations and PackageManager settings in memory, read as [SystemPackageReader].
 * An absent setting is [PmSetting.DEFAULT].
 */
internal class FakeSystem : SystemPackageReader {
    val users: MutableList<DeviceUser> = Collections.synchronizedList(mutableListOf(deviceUser(OWNER), deviceUser(WORK)))
    internal val apps = ConcurrentHashMap<AppKey, InstalledApp>()
    val hidden = ConcurrentHashMap.newKeySet<AppKey>()
    val declarations = ConcurrentHashMap<String, List<ComponentDeclaration>>()
    val declarationsByUser = ConcurrentHashMap<AppKey, List<ComponentDeclaration>>()
    val apkSets = ConcurrentHashMap<AppKey, InstalledApkSet>()
    val activityDeclarations = ConcurrentHashMap<AppKey, List<PlatformActivityDeclaration>>()
    val apkSetFailures = ConcurrentHashMap<AppKey, ReadFailure>()
    val activityDeclarationFailures = ConcurrentHashMap<AppKey, ReadFailure>()
    val settings = ConcurrentHashMap<Pair<UserId, ComponentId>, PmSetting>()

    /** Each read as `users`, `apps <user>`, `app <key>`, `declarations <package>` or `pm <key>`. */
    val log: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Volatile var usersFailure: ReadFailure? = null
    val appsFailures = ConcurrentHashMap<UserId, ReadFailure>()
    val installationFailures = ConcurrentHashMap<AppKey, ReadFailure>()
    val declarationFailures = ConcurrentHashMap<String, ReadFailure>()
    val pmFailures = ConcurrentHashMap<String, ReadFailure>()

    var beforePmRead: suspend (AppKey) -> Unit = {}

    /** Runs after the settings were read and before they are returned. */
    @Volatile var afterPmRead: suspend (AppKey) -> Unit = {}

    fun install(app: InstalledApp, vararg components: ComponentDeclaration) {
        apps[app.key] = app
        if (components.isNotEmpty()) declarations[app.key.packageName] = components.toList()
    }

    fun put(user: UserId, component: ComponentDeclaration, setting: PmSetting) {
        settings[user to component.id] = setting
    }

    fun reads(prefix: String): Int = log.count { it.startsWith(prefix) }

    override suspend fun users(): ReadResult<List<DeviceUser>> {
        log += "users"
        return usersFailure?.let { ReadResult.Failure(it) } ?: ReadResult.Success(users.toList())
    }

    override suspend fun apps(user: UserId): ReadResult<List<InstalledApp>> {
        log += "apps ${user.value}"
        appsFailures[user]?.let { return ReadResult.Failure(it) }
        return ReadResult.Success(apps.values.filter { it.key.userId == user && it.key !in hidden }.sortedBy { it.key.packageName })
    }

    var beforeRevisionsRead: suspend (UserId) -> Unit = {}

    override suspend fun packageRevisions(user: UserId): ReadResult<Map<String, PackageRevision>> {
        log += "revisions ${user.value}"
        beforeRevisionsRead(user)
        appsFailures[user]?.let { return ReadResult.Failure(it) }
        return ReadResult.Success(
            apps.values.filter { it.key.userId == user && it.key !in hidden }.associate { it.key.packageName to PackageRevision(it.versionCode, it.lastUpdateTime) },
        )
    }

    override suspend fun app(key: AppKey): ReadResult<InstalledApp> {
        log += "app $key"
        appsFailures[key.userId]?.let { return ReadResult.Failure(it) }
        return apps[key]?.takeUnless { key in hidden }?.let { ReadResult.Success(it) } ?: ReadResult.Failure(ReadFailure.PackageNotFound(key))
    }

    override suspend fun isInstalled(key: AppKey): ReadResult<Boolean> {
        installationFailures[key]?.let { return ReadResult.Failure(it) }
        appsFailures[key.userId]?.let { return ReadResult.Failure(it) }
        return ReadResult.Success(key in apps.keys)
    }

    override suspend fun declarations(app: AppKey): ReadResult<List<ComponentDeclaration>> {
        log += "declarations ${app.packageName}"
        declarationFailures[app.packageName]?.let { return ReadResult.Failure(it) }
        if (!apps.containsKey(app)) return ReadResult.Failure(ReadFailure.PackageNotFound(app))
        return ReadResult.Success(declarationsByUser[app] ?: declarations[app.packageName].orEmpty())
    }

    override suspend fun installedApkSet(app: AppKey): ReadResult<InstalledApkSet> {
        log += "apkSet $app"
        apkSetFailures[app]?.let { return ReadResult.Failure(it) }
        appsFailures[app.userId]?.let { return ReadResult.Failure(it) }
        apkSets[app]?.let { return ReadResult.Success(it) }
        val installed = apps[app] ?: return ReadResult.Failure(ReadFailure.PackageNotFound(app))
        val path = installed.apkPath ?: return ReadResult.Failure(ReadFailure.ManifestUnreadable(app.packageName))
        return ReadResult.Success(
            InstalledApkSet(
                packageName = app.packageName,
                versionCode = installed.versionCode,
                lastUpdateTime = installed.lastUpdateTime,
                baseApkPath = path,
            ),
        )
    }

    override suspend fun installedApkSets(user: UserId): ReadResult<Map<String, InstalledApkSet?>> {
        log += "apkSets ${user.value}"
        appsFailures[user]?.let { return ReadResult.Failure(it) }
        val map = apps.values
            .filter { it.key.userId == user && it.key !in hidden }
            .associate { installed ->
                val set = apkSets[installed.key] ?: installed.apkPath?.let { path ->
                    InstalledApkSet(
                        packageName = installed.key.packageName,
                        versionCode = installed.versionCode,
                        lastUpdateTime = installed.lastUpdateTime,
                        baseApkPath = path,
                    )
                }
                installed.key.packageName to set
            }
        return ReadResult.Success(map)
    }

    override suspend fun activityDeclarations(app: AppKey): ReadResult<List<PlatformActivityDeclaration>> {
        log += "activityDeclarations $app"
        activityDeclarationFailures[app]?.let { return ReadResult.Failure(it) }
        appsFailures[app.userId]?.let { return ReadResult.Failure(it) }
        if (!apps.containsKey(app)) return ReadResult.Failure(ReadFailure.PackageNotFound(app))
        activityDeclarations[app]?.let { return ReadResult.Success(it) }
        val comps = (declarationsByUser[app] ?: declarations[app.packageName].orEmpty())
            .filter { it.type == ComponentType.ACTIVITY }
            .map {
                PlatformActivityDeclaration(
                    id = it.id,
                    targetActivity = null,
                    exported = it.exported,
                    enabledInManifest = it.enabledInManifest,
                    permission = null,
                    splitName = null,
                )
            }
        return ReadResult.Success(comps)
    }

    override suspend fun pmSettings(app: AppKey, components: Collection<ComponentId>): ReadResult<Map<ComponentId, PmSetting>> {
        log += "pm $app"
        beforePmRead(app)
        pmFailures[app.packageName]?.let { return ReadResult.Failure(it) }
        if (!apps.containsKey(app)) return ReadResult.Failure(ReadFailure.PackageNotFound(app))
        val read = components.associateWith { settings[app.userId to it] ?: PmSetting.DEFAULT }
        afterPmRead(app)
        return ReadResult.Success(read)
    }
}

/** Answers each request with [apply]; [state] is not used by the repositories. */
internal class FakeComponentControl(private val locks: PackageLocks, private val system: FakeSystem) : ComponentControl {
    var apply: (ControlRequest) -> Flow<ControlEvent> = { error("No control expected: $it") }
    var beforeIfw: Map<ComponentId, IfwBlock> = emptyMap()

    override suspend fun state(app: AppKey, components: Collection<ComponentDeclaration>): Map<ComponentId, ControlState> = error("Not used")

    override fun apply(
        request: ControlRequest,
        writeObserver: ComponentWriteObserver?,
        persistence: ComponentControlPersistence?,
        layersForComponent: (ComponentDeclaration) -> Set<ControlLayer>,
    ): Flow<ControlEvent> = flow {
        val before = system.settings.toMap()
        val guardedOut = mutableSetOf<ComponentId>()
        if (writeObserver != null && request.layers == setOf(ControlLayer.PACKAGE_MANAGER)) {
            request.components.groupBy { it.id.packageName }.forEach { (packageName, declarations) ->
                val all = declarations.mapTo(mutableSetOf()) { it.id }
                val allowed = locks.withLock(packageName) { writeObserver.selectPmChanges(AppKey(packageName, request.user), all) }
                guardedOut += all - allowed
            }
        }
        val filtered = request.components.filterNot { it.id in guardedOut }
        val emittedPackages = mutableSetOf<String>()
        if (filtered.isNotEmpty()) {
            apply.invoke(request.copy(components = filtered)).collect { event ->
                if (event is ControlEvent.PackageDone) {
                    emittedPackages += event.packageName
                    val skippedOutcomes = request.components.filter { it.id.packageName == event.packageName && it.id in guardedOut }.map { declaration ->
                        val pm = before[request.user to declaration.id] ?: PmSetting.DEFAULT
                        val ifw = beforeIfw[declaration.id] ?: IfwBlock.NOT_BLOCKED
                        ComponentOutcome(
                            ComponentKey(declaration.id, request.user),
                            ControlState(pm, ifw),
                            ControlResult.SKIPPED,
                            mapOf(ControlLayer.PACKAGE_MANAGER to ControlFailure.StateNotConfirmed),
                        )
                    }
                    val combined = event.copy(outcomes = event.outcomes + skippedOutcomes)
                    if (persistence != null) {
                        persistPackage(request, combined, before, layersForComponent, persistence)
                    }
                    emit(combined)
                } else {
                    emit(event)
                }
            }
        }
        request.components.filter { it.id in guardedOut && it.id.packageName !in emittedPackages }
            .groupBy { it.id.packageName }
            .forEach { (packageName, declarations) ->
                val outcomes = declarations.map { declaration ->
                    val pm = before[request.user to declaration.id] ?: PmSetting.DEFAULT
                    val ifw = beforeIfw[declaration.id] ?: IfwBlock.NOT_BLOCKED
                    ComponentOutcome(
                        ComponentKey(declaration.id, request.user),
                        ControlState(pm, ifw),
                        ControlResult.SKIPPED,
                        mapOf(ControlLayer.PACKAGE_MANAGER to ControlFailure.StateNotConfirmed),
                    )
                }
                val done = ControlEvent.PackageDone(packageName, outcomes)
                if (persistence != null) persistPackage(request, done, before, layersForComponent, persistence)
                emit(done)
            }
        if (filtered.isEmpty()) {
            emit(ControlEvent.Finished(achieved = 0, partial = 0, failed = 0, skipped = guardedOut.size))
        }
    }

    private suspend fun persistPackage(
        request: ControlRequest,
        event: ControlEvent.PackageDone,
        before: Map<Pair<UserId, ComponentId>, PmSetting>,
        layersForComponent: (ComponentDeclaration) -> Set<ControlLayer>,
        persistence: ComponentControlPersistence,
    ) {
        locks.withLock(event.packageName) {
            val app = AppKey(event.packageName, request.user)
            val components = request.components.associateBy { it.id }
            val intended = event.outcomes.mapNotNull { outcome ->
                val id = outcome.key.id
                val declaration = components.getValue(id)
                val prior = before[request.user to id] ?: PmSetting.DEFAULT
                if (
                    outcome.result != ControlResult.SKIPPED &&
                    request.goal == ControlGoal.BLOCK &&
                    ControlLayer.PACKAGE_MANAGER in layersForComponent(declaration) &&
                    prior != PmSetting.DISABLED
                ) {
                    id to prior
                } else {
                    null
                }
            }.toMap()
            withContext(NonCancellable) {
                persistence.beforePackageRead(app)
                if (intended.isNotEmpty()) persistence.beforePmBlock(app, intended)
                val alreadyDisabled = event.outcomes.mapNotNullTo(mutableSetOf()) { outcome ->
                    val id = outcome.key.id
                    id.takeIf {
                        outcome.result != ControlResult.SKIPPED &&
                            request.goal == ControlGoal.BLOCK &&
                            ControlLayer.PACKAGE_MANAGER in layersForComponent(components.getValue(id)) &&
                            before[request.user to id] == PmSetting.DISABLED
                    }
                }
                val beforeStates = event.outcomes.associate { outcome ->
                    val id = outcome.key.id
                    id to ControlState(before[request.user to id] ?: PmSetting.DEFAULT, beforeIfw[id] ?: outcome.state.ifw)
                }
                persistence.afterPackage(event, alreadyDisabled, beforeStates)
            }
        }
    }
}

/**
 * Changes the apps of [system]. [answer], when set, replaces what [setEnabled] returns, so tests
 * can tell the call's answer apart from the state read afterwards.
 */
internal class FakeAppControl(private val system: FakeSystem) : AppControl {
    var callFailure: CallFailure? = null
    var answer: AppEnabledSetting? = null

    override suspend fun setEnabled(app: AppKey, enabled: Boolean): CallResult<AppEnabledSetting> {
        callFailure?.let { return CallResult.Failure(it) }
        val installed = system.apps[app] ?: return CallResult.Failure(CallFailure.TargetNotFound(app.toString()))
        val setting = if (enabled) AppEnabledSetting.ENABLED else AppEnabledSetting.DISABLED_USER
        system.apps[app] = installed.copy(enabled = !setting.isDisabled, enabledSetting = setting)
        return CallResult.Success(answer ?: setting)
    }

    override suspend fun uninstall(app: AppKey): CallResult<Unit> {
        callFailure?.let { return CallResult.Failure(it) }
        system.apps.remove(app) ?: return CallResult.Failure(CallFailure.TargetNotFound(app.toString()))
        return CallResult.Success(Unit)
    }

    override suspend fun forceStop(app: AppKey): CallResult<Unit> = error("Not used")

    override suspend fun clearCache(app: AppKey): CallResult<Unit> = error("Not used")

    override suspend fun clearData(app: AppKey): CallResult<Unit> = error("Not used")

    override suspend fun runningPackages(user: UserId): CallResult<Set<String>> = error("Not used")

    override suspend fun startActivity(key: ComponentKey): CallResult<Unit> = error("Not used")
}
