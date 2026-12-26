package me.haroldmartin.einktodos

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
    internal val repository by lazy { TodoRepository(this) }

    override fun onCreate() {
        super.onCreate()
        ProcessLifecycleOwner.get().lifecycle.addObserver(repository)
    }
}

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
    val removing: List<TodoItem> = emptyList(),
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

// Only the serial dispatcher mutates this process-wide owner of the native document.
@Suppress("AvoidVarsExceptWithDelegate", "TooManyFunctions")
internal class TodoRepository(
    private val app: Application,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : DefaultLifecycleObserver {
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
    private var session: NetworkSession? = null
    private var generation = 0L
    private var isForeground = false

    @Suppress("AvoidMutableCollections")
    private val removals = mutableMapOf<String, kotlinx.coroutines.Job>()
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
        val local = Replica(path(pair, "local"))
        disconnect()
        replica?.close()
        pairing = pair
        replica = local
        update {
            copy(
                isPaired = true,
                pairingRevision = pairingRevision + 1,
                local = local.state,
                vpn = preferences.getString("vpn", "").orEmpty(),
                event = if (preferences.getBoolean(REVOKED, false)) HostEvent.REVOKED else HostEvent.OFFLINE,
                hasWarning = preferences.getBoolean("warning", false),
                // The new replica reopened the visible checkpoint, so nothing awaits recovery.
                isSaveBlocked = false,
                problem = null,
            )
        }
        if (state.value.event == HostEvent.REVOKED) {
            cancelSyncWork()
        } else {
            val periodic = PeriodicWorkRequestBuilder<SyncWorker>(PERIOD_MINUTES, TimeUnit.MINUTES)
                .addTag(PERIODIC)
                .setConstraints(connected)
                .build()
            work.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, periodic)
        }
        if (local.state.initialized) refreshSurfaces()
        if (isActive) reconnect()
    }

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
                preferences.edit { remove(REVOKED).remove("last") }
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
            removals.values.forEach { it.cancel() }
            removals.clear()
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

    suspend fun save(editor: EditSession, value: TodoItem) = mutate(waitForRecovery = true) { save(editor, value) }

    // Widget and notification taps must return promptly, so finish them after recovery.
    suspend fun complete(id: String, done: Boolean): Boolean = withContext(io) {
        if (state.value.isSaveBlocked) {
            scope.launch {
                awaitRecovery()
                mutate { complete(id, done) }
            }
            false
        } else {
            mutate { complete(id, done) }
        }
    }

    fun remove(todo: TodoItem) {
        scope.launch {
            if (todo.id in removals) return@launch
            update { copy(removing = removing + todo) }
            removals[todo.id] = scope.launch {
                delay(UNDO_MS)
                awaitRecovery()
                if (state.value.items.any { it.id == todo.id }) mutate { delete(todo.id) }
                finishRemoval(todo.id)
            }
        }
    }

    private fun finishRemoval(id: String) {
        removals.remove(id)
        update { copy(removing = removing.filterNot { it.id == id }) }
    }

    fun undo(id: String) {
        scope.launch {
            removals[id]?.cancel()
            finishRemoval(id)
        }
    }

    private suspend fun awaitRecovery() {
        state.first { !it.isSaveBlocked }
    }

    private fun pauseForRecovery() {
        disconnect()
        update { copy(isSaveBlocked = true, problem = null) }
    }

    fun retryLocalSave() {
        scope.launch {
            val local = replica ?: return@launch
            if (!local.needsRecovery) return@launch
            runCatching { local.retryCheckpoint() }.onSuccess {
                publishSave(local)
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
        if (local.needsRecovery) return@withContext false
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
