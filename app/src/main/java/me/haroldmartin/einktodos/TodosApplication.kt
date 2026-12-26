package me.haroldmartin.einktodos

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.core.content.edit
import androidx.glance.appwidget.updateAll
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import me.haroldmartin.todos.sync.ActionJournal
import me.haroldmartin.todos.sync.Change
import me.haroldmartin.todos.sync.EditSession
import me.haroldmartin.todos.sync.HostEvent
import me.haroldmartin.todos.sync.LocalState
import me.haroldmartin.todos.sync.NetworkSession
import me.haroldmartin.todos.sync.Pairing
import me.haroldmartin.todos.sync.Replica
import me.haroldmartin.todos.sync.TodoItem
import me.haroldmartin.todos.sync.endpoint
import me.haroldmartin.todos.sync.pairWithPin
import java.net.URI
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal val Context.todos get() = checkNotNull(applicationContext as? TodosApplication).repository

class TodosApplication : Application() {
    private val main by lazy { TodoRepository(this) }

    /** Device tests use a repository whose storage and clock they control. */
    @Suppress("AvoidVarsExceptWithDelegate")
    internal var testRepository: TodoRepository? = null
    internal val repository get() = testRepository ?: main

    override fun onCreate() {
        super.onCreate()
        ProcessLifecycleOwner.get().lifecycle.addObserver(repository)
    }
}

/** A swiped todo. Its row stays hidden after the Undo time, until the deletion is saved. */
internal data class Removal(val todo: TodoItem, val isUndoable: Boolean)

internal data class ScreenState(
    val isReady: Boolean = false,
    val isPaired: Boolean = false,
    val pairingRevision: Int = 0,
    val isPairing: Boolean = false,
    val local: LocalState = LocalState(),
    val event: HostEvent = HostEvent.OFFLINE,
    val isSynced: Boolean = false,
    val hasWarning: Boolean = false,
    val isFresh: Boolean = false,
    val vpn: String = "",
    val isAccessMissing: Boolean = false,
    val isSaveBlocked: Boolean = false,
    val problem: String? = null,
    val removing: List<Removal> = emptyList(),
) {
    val isStopped get() = event in setOf(HostEvent.REVOKED, HostEvent.UPDATE_MAC, HostEvent.REJECTED)
    val items get() = local.snapshot.items.filter { todo -> local.snapshot.lists.any { it.id == todo.listId } }
    val status: String
        get() = when {
            event == HostEvent.REVOKED -> "Pairing revoked"
            isAccessMissing -> "Allow local network access"
            event == HostEvent.UPDATE_MAC -> "Update Todos-Mac"
            event == HostEvent.REJECTED -> "Pairing rejected. Check your Mac."
            local.pending > 0 -> "Waiting for Mac"
            isSynced -> "Synced with Mac"
            event == HostEvent.CONNECTED -> "Syncing with Mac…"
            else -> "Waiting for Mac"
        }
}

internal enum class NetworkMode { OFF, DISCOVER, SYNC }

internal fun ScreenState.networkMode(active: Boolean) = when {
    !active || isAccessMissing -> NetworkMode.OFF
    !isPaired || isStopped || isSaveBlocked -> NetworkMode.DISCOVER
    else -> NetworkMode.SYNC
}

private const val UNDO_MS = 6_000L
private const val POLL_MS = 1_000L
private const val WORK_TIMEOUT_MS = 25_000L
private const val PERIOD_MINUTES = 15L
private const val PERIODIC = "periodic"

// The Mac can be reachable on local Wi-Fi without validated internet access.
private val connected by lazy {
    Constraints.Builder()
        .setRequiredNetworkRequest(
            NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),
            NetworkType.CONNECTED,
        )
        .build()
}

private const val FP_LENGTH = 12
private const val REVOKED = "revoked"
private const val PAIRING_ID = "pairing-id"

/** Device tests replace these to interrupt a save or move the clock. */
@Suppress("AvoidMutableCollections") // java.nio.file.Path
internal data class Storage(
    val now: () -> Long = System::currentTimeMillis,
    val replica: (Path) -> Replica = { Replica(it) },
    val journal: (Path, Pairing, String) -> ActionJournal = { file, pair, id ->
        ActionJournal(file, pair.document.toString(), id)
    },
)

// Only the serial dispatcher mutates this process-wide owner of the native document.
@Suppress("AvoidVarsExceptWithDelegate", "TooManyFunctions")
internal class TodoRepository(
    private val app: Application,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val storage: Storage = Storage(),
) : DefaultLifecycleObserver, TodoStore {
    private val io = dispatcher.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val preferences = app.getSharedPreferences("sync", Context.MODE_PRIVATE)
    private val store by lazy { PairStore(app) }
    private val discovery = Discovery(app)
    val macs = discovery.macs
    private val mutable = MutableStateFlow(ScreenState())
    val state = mutable.asStateFlow()
    private val work by lazy { WorkManager.getInstance(app) }
    private val alerts = Alerts(app)
    private var pairing: Pairing? = null
    private var replica: Replica? = null
    private var journal: ActionJournal? = null
    private var session: NetworkSession? = null
    private var generation = 0L
    private var isForeground = false

    // The Undo timer of each accepted swipe, and the swipes whose time is over but not yet applied.
    @Suppress("AvoidMutableCollections")
    private val removals = mutableMapOf<String, kotlinx.coroutines.Job>()

    @Suppress("AvoidMutableCollections")
    private val expired = mutableSetOf<String>()
    private var workers = 0
    private val isActive get() = isForeground || workers > 0

    init {
        scope.launch {
            runCatching { store.read()?.let { open(it) } }.onFailure {
                update { copy(problem = "Could not open local data. Your files are still on this device.") }
            }
            update { copy(isReady = true) }
            discovery.macs.collect { found ->
                if (found.isNotEmpty() && pairing != null && state.value.event == HostEvent.OFFLINE) reconnect()
            }
        }
        val network = app.getSystemService(ConnectivityManager::class.java)
        network.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scope.launch { if (isActive) reconnect() }
            }
        })
        scope.launch {
            while (true) {
                delay(POLL_MS)
                if (isActive && session != null) exchange()
            }
        }
    }

    private fun update(block: ScreenState.() -> ScreenState) {
        mutable.value = state.value.block()
    }

    // Detekt treats java.nio.file.Path as a mutable collection because it is Iterable.
    @Suppress("AvoidMutableCollections")
    private fun path(pair: Pairing, name: String) =
        app.noBackupFilesDir.resolve(pair.document.toString().removePrefix("automerge:")).resolve(name).toPath()

    @Suppress("AvoidMutableCollections") // java.nio.file.Path
    private fun open(pair: Pairing) {
        val actions = storage.journal(app.noBackupFilesDir.resolve("actions").toPath(), pair, pairingId())
        val local = storage.replica(path(pair, "local"))
        disconnect()
        replica?.close()
        pairing = pair
        replica = local
        journal = actions
        // Opening the replica verified the visible checkpoint. Finish what the app had already accepted.
        val opened = local.state
        expired.addAll(actions.expired(storage.now()) - removals.keys)
        val isSettled = runCatching { replay(local) }.isSuccess
        update {
            copy(
                isPaired = true,
                pairingRevision = pairingRevision + 1,
                local = local.state,
                vpn = preferences.getString("vpn", "").orEmpty(),
                event = if (preferences.getBoolean(REVOKED, false)) HostEvent.REVOKED else HostEvent.OFFLINE,
                hasWarning = preferences.getBoolean("warning", false),
                isSaveBlocked = !isSettled,
                problem = null,
            )
        }
        watchRemovals()
        if (state.value.event == HostEvent.REVOKED) {
            cancelSyncWork()
        } else {
            val periodic = PeriodicWorkRequestBuilder<SyncWorker>(PERIOD_MINUTES, TimeUnit.MINUTES)
                .addTag(PERIODIC)
                .setConstraints(connected)
                .build()
            work.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, periodic)
        }
        when {
            isSettled && local.state !== opened -> publishSave(local)
            local.state.initialized -> refreshSurfaces()
        }
        if (isActive) reconnect()
    }

    // Accepted actions belong to one pairing. A new pairing for the same document gets a new ID.
    private fun pairingId() = preferences.getString(PAIRING_ID, null)
        ?: UUID.randomUUID().toString().also { preferences.edit(commit = true) { putString(PAIRING_ID, it) } }

    // A failed write leaves the new value in memory. Committing it again writes only what the disk still lacks.
    // The KTX function drops the result.
    @SuppressLint("UseKtx")
    private fun isPairingIdSaved() = preferences.edit().putString(PAIRING_ID, pairingId()).commit()

    override fun onStart(owner: LifecycleOwner) {
        scope.launch {
            isForeground = true
            reconnect()
            if (state.value.local.initialized) refreshSurfaces()
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        scope.launch {
            isForeground = false
            if (!isActive) disconnect()
        }
    }

    private fun disconnect() {
        generation++
        session?.close()
        session = null
        if (!isActive) discovery.active(false)
        update {
            copy(isSynced = false, isFresh = false, event = if (isStopped) event else HostEvent.OFFLINE)
        }
    }

    private fun cancelSyncWork() {
        work.cancelUniqueWork(PERIODIC)
        work.cancelUniqueWork("changes")
    }

    fun retry() {
        scope.launch {
            if (state.value.event != HostEvent.REVOKED) update { copy(event = HostEvent.OFFLINE) }
            reconnect()
        }
    }

    @Suppress("AvoidMutableCollections") // java.nio.file.Path
    private fun reconnect() {
        disconnect()
        val isAllowed = app.networkAllowed()
        update { copy(isAccessMissing = !isAllowed) }
        // Pair again needs discovery even when dialing the old credential is disabled.
        val mode = state.value.networkMode(isActive)
        discovery.active(mode != NetworkMode.OFF)
        if (mode != NetworkMode.SYNC) return
        val pair = pairing ?: return
        val token = generation
        val path = path(pair, "repo")
        runCatching {
            session = NetworkSession(pair, path, { candidates(pair) }) { event, uri ->
                scope.launch { if (generation == token) onHost(event, uri) }
            }
        }.onFailure { update { copy(problem = "Could not start sync. Retry in Settings.") } }
    }

    private fun candidates(pair: Pairing): List<URI> {
        if (!app.networkAllowed()) return emptyList()
        val vpn = state.value.vpn
        val last = preferences.getString("last", null)
        return buildList {
            if (last != null) runCatching { endpoint(last) }.getOrNull()?.let { add(it) }
            macs.value.filter { it.fingerprint == pair.fingerprint.take(FP_LENGTH) }.forEach { addAll(it.endpoints) }
            if (vpn.isNotBlank()) runCatching { endpoint(vpn) }.getOrNull()?.let { add(it) }
            pair.remembered?.let { add(it) }
        }
    }

    private fun onHost(event: HostEvent, uri: URI?) {
        when (event) {
            HostEvent.HEALTHY, HostEvent.ATTENTION -> {
                val isAttention = event == HostEvent.ATTENTION
                preferences.edit { putBoolean("warning", isAttention) }
                update { copy(hasWarning = isAttention, isFresh = true) }
            }
            HostEvent.CONNECTED -> {
                preferences.edit { putString("last", uri.toString()) }
                update { copy(event = event, isSynced = false, isFresh = false, problem = null) }
            }
            HostEvent.REVOKED, HostEvent.REJECTED, HostEvent.UPDATE_MAC, HostEvent.OFFLINE -> {
                if (event == HostEvent.REVOKED) preferences.edit(commit = true) { putBoolean(REVOKED, true) }
                update { copy(event = event, isSynced = false, isFresh = false) }
                if (state.value.isStopped) disconnect()
                if (event == HostEvent.REVOKED) cancelSyncWork()
            }
        }
    }

    private fun exchange() {
        val local = replica ?: return
        val live = session ?: return
        runCatching {
            val isSent = live.pump(local)
            val hasChanged = state.value.local !== local.state
            update { copy(local = local.state, isSynced = isSent && event == HostEvent.CONNECTED) }
            if (hasChanged) refreshSurfaces()
        }.onFailure {
            if (local.needsRecovery) {
                pauseForRecovery()
            } else {
                disconnect()
                update { copy(problem = "Could not sync. Your saved edits are on this device.") }
            }
        }
    }

    private fun refreshSurfaces() {
        runCatching { alerts.refresh(state.value) }.onFailure {
            update { copy(problem = "Could not schedule alerts. Check notification permissions.") }
        }
        refreshWidgets()
    }

    private fun refreshWidgets() {
        scope.launch {
            try {
                TodosWidget().updateAll(app)
            } catch (_: java.io.IOException) {
                update { copy(problem = "Widget update failed. Open the app to retry.") }
            }
        }
    }

    fun pair(address: String, pin: String) {
        scope.launch {
            if (!app.networkAllowed() || state.value.isPairing) return@launch
            update { copy(isPairing = true, problem = null) }
            runCatching {
                val pair = Pairing(pairWithPin(address.trim(), Build.MODEL, pin))
                require(pairing == null || pairing?.document == pair.document)
                store.write(pair)
                preferences.edit {
                    remove(REVOKED).remove("last")
                    if (pairing == null) remove(PAIRING_ID)
                }
                open(pair)
            }.onFailure {
                update { copy(problem = "Pairing failed. Check the Mac address and request a fresh PIN.") }
            }
            update { copy(isPairing = false) }
        }
    }

    fun unpair() {
        scope.launch {
            disconnect()
            cancelSyncWork()
            // Forget accepted actions first. They must not return with a later pairing.
            journal?.clear()
            journal = null
            watchRemovals()
            alerts.clear()
            store.forget()
            replica?.close()
            replica = null
            pairing = null
            preferences.edit { clear() }
            mutable.value = ScreenState(
                isReady = true,
                pairingRevision = state.value.pairingRevision + 1,
                isAccessMissing = !app.networkAllowed(),
            )
            discovery.active(isForeground && app.networkAllowed())
            refreshSurfaces()
        }
    }

    fun vpn(value: String) {
        scope.launch {
            if (value.isNotBlank() && runCatching { endpoint(value) }.isFailure) {
                update { copy(problem = "Enter a hostname or host:port.") }
                return@launch
            }
            preferences.edit { putString("vpn", value) }
            update { copy(vpn = value, problem = null) }
            if (state.value.event != HostEvent.REVOKED) update { copy(event = HostEvent.OFFLINE) }
            reconnect()
        }
    }

    suspend fun edit(item: TodoItem) = withContext(io) {
        runCatching { checkNotNull(replica).edit(item) }.getOrNull()
    }

    /** Open a todo by ID, including one that waits under Needs a list. */
    suspend fun open(id: String) = withContext(io) { runCatching { replica?.open(id) }.getOrNull() }

    override suspend fun resume(editor: EditSession) = withContext(io) {
        runCatching { replica?.resume(editor) }.getOrNull()
    }

    override suspend fun save(editor: EditSession, value: TodoItem) =
        mutate(waitForRecovery = true) { save(editor, value) }

    // Widget and notification taps must return promptly. Record them to finish after recovery.
    suspend fun complete(id: String, done: Boolean): Boolean = withContext(io) {
        if (state.value.isSaveBlocked) {
            accept("Could not record the change. Check device storage and tap the todo again.") {
                record(id, if (done) Change.COMPLETE else Change.REOPEN)
            }
        } else {
            mutate { complete(id, done) }
        }
    }

    fun remove(todo: TodoItem) {
        val deadline = storage.now() + UNDO_MS
        scope.launch {
            accept("Could not remove “${todo.title}”. Check device storage and swipe again.") {
                record(todo.id, Change.DELETE, deadline)
            }
        }
    }

    fun undo(id: String) {
        scope.launch {
            val swipe = journal?.run { actions.find { it.todo == id && it.change == Change.DELETE } }
            if (swipe == null || swipe.id in expired) return@launch
            accept("Could not undo. Check device storage and tap Undo again.") { retire(swipe.id) }
        }
    }

    // Report a change as accepted only once the journal holds it under an ID that the next start will find.
    private fun accept(problem: String, change: ActionJournal.() -> Unit): Boolean {
        val actions = journal ?: return false
        return runCatching {
            if (!isPairingIdSaved()) throw java.io.IOException("Could not save the pairing ID")
            actions.change()
        }
            .onSuccess { watchRemovals() }
            .onFailure { update { copy(problem = problem) } }
            .isSuccess
    }

    // Offer Undo for the time that each swipe has left, including after a restart.
    private fun watchRemovals() {
        val swipes = journal?.actions.orEmpty().filter { it.change == Change.DELETE }
        val ids = swipes.map { it.id }.toSet()
        (removals.keys - ids).forEach { removals.remove(it)?.cancel() }
        expired.retainAll(ids)
        for (swipe in swipes.filter { it.id !in removals }) {
            val left = (swipe.deadline ?: 0) - storage.now()
            removals[swipe.id] = scope.launch {
                delay(left.coerceIn(0, UNDO_MS))
                expired.add(swipe.id)
                settle()
            }
        }
        val local = replica?.state ?: LocalState()
        val todos = (local.drafts.orphaned + local.snapshot.items).associateBy { it.id }
        update {
            copy(removing = swipes.mapNotNull { todos[it.todo]?.let { todo -> Removal(todo, it.id !in expired) } })
        }
    }

    private fun settle() {
        val local = replica ?: return
        val before = local.state
        if (!state.value.isSaveBlocked) {
            runCatching { replay(local) }
                .onSuccess { if (local.state !== before) publishSave(local) }
                .onFailure { pauseForRecovery() }
        }
        watchRemovals()
    }

    private fun replay(local: Replica) {
        journal?.replay(local, expired)
    }

    private suspend fun awaitRecovery() {
        state.first { !it.isSaveBlocked }
    }

    private fun pauseForRecovery() {
        disconnect()
        update { copy(isSaveBlocked = true, problem = null) }
        refreshWidgets()
    }

    // Finish accepted actions before an edit or the Mac can change the same todos.
    fun retryLocalSave() {
        scope.launch {
            val local = replica ?: return@launch
            if (!state.value.isSaveBlocked) return@launch
            runCatching {
                if (local.needsRecovery) local.retryCheckpoint()
                replay(local)
            }.onSuccess {
                publishSave(local)
                watchRemovals()
                if (isActive) reconnect()
            }.onFailure {
                update { copy(problem = "Still unable to save. Check device storage and retry.") }
            }
        }
    }

    private fun publishSave(local: Replica) {
        update { copy(local = local.state, isSaveBlocked = false, isSynced = false, problem = null) }
        refreshSurfaces()
        if (state.value.event == HostEvent.REVOKED) return
        runCatching {
            work.enqueueUniqueWork(
                "changes",
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(connected).build(),
            )
        }.onFailure {
            update { copy(problem = "Saved locally. Reopen the app to retry sync.") }
        }
    }

    private suspend fun mutate(
        waitForRecovery: Boolean = false,
        action: Replica.() -> Unit,
    ): Boolean = withContext(io) {
        val local = replica ?: return@withContext false
        if (state.value.isSaveBlocked || local.needsRecovery) return@withContext false
        runCatching { local.action() }.fold(
            onSuccess = {
                if (state.value.local !== local.state) publishSave(local)
                true
            },
            onFailure = { saveFailed(local, it, waitForRecovery) },
        )
    }

    private suspend fun saveFailed(local: Replica, failure: Throwable, waitForRecovery: Boolean): Boolean {
        if (local.needsRecovery) {
            pauseForRecovery()
            // Resume only the submitting editor. Broadcasts must return promptly.
            if (waitForRecovery) {
                awaitRecovery()
                return replica === local
            }
        } else {
            val message = if (failure is java.io.IOException) {
                "Could not save locally. Check device storage and retry."
            } else {
                "Could not save. Confirm the todo and its list still exist."
            }
            update { copy(problem = message) }
        }
        return false
    }

    suspend fun reschedule() = withContext(io) { alerts.refresh(state.value) }

    // Keep acquisition and release in one dispatcher block. Cancellation
    // while returning from withContext cannot skip the non-suspending cleanup.
    suspend fun syncOnce(): Boolean = withContext(io) {
        val ready = state.first { it.isReady }
        if (!ready.isPaired || ready.isStopped || ready.isSaveBlocked) return@withContext true
        workers++
        try {
            if (session == null) reconnect()
            withTimeoutOrNull(WORK_TIMEOUT_MS) {
                state.first { it.isSynced || it.networkMode(active = true) != NetworkMode.SYNC }
                true
            } ?: false
        } finally {
            workers--
            if (!isActive) disconnect()
        }
    }
}

class SyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val isFinished = applicationContext.todos.syncOnce()
        return if (isFinished || PERIODIC in tags) Result.success() else Result.retry()
    }
}
