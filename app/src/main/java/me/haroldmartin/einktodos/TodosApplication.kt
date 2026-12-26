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
import me.haroldmartin.todos.sync.PendingAction
import me.haroldmartin.todos.sync.Replica
import me.haroldmartin.todos.sync.TodoItem
import me.haroldmartin.todos.sync.endpoint
import me.haroldmartin.todos.sync.pairWithPin
import java.io.IOException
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
internal data class Removal(val todo: TodoItem, val actionId: String, val isUndoable: Boolean)

internal data class ScreenState(
    val isReady: Boolean = false,
    val startupBlock: StartupBlock? = null,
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
    val pause: SavePause? = null,
    val review: ActionReview? = null,
    val message: String? = null,
    val failures: Map<ActionKey, String> = emptyMap(),
    val removing: List<Removal> = emptyList(),
) {
    val isSaveBlocked get() = pause != null
    val problem get() = (listOfNotNull(message) + failures.values).distinct().joinToString("\n").ifEmpty { null }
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
    private var uncertainUndo: PendingAction? = null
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
            restorePairing()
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
        mutable.value = state.value.block().withCurrentFailures()
    }

    // Detekt treats java.nio.file.Path as a mutable collection because it is Iterable.
    @Suppress("AvoidMutableCollections")
    private fun path(pair: Pairing, name: String) =
        app.noBackupFilesDir.resolve(pair.document.toString().removePrefix("automerge:")).resolve(name).toPath()

    @Suppress("AvoidMutableCollections") // java.nio.file.Path
    private fun journalPath() = app.noBackupFilesDir.resolve("actions").toPath()

    // A read failure is never evidence of an unpaired device.
    private fun restorePairing(fresh: Boolean = false): Boolean = runCatching {
        val saved = store.read()
        if (saved == null) {
            cleanUnpaired(fresh)
        } else {
            open(saved)
            false
        }
    }.getOrElse {
        update { copy(startupBlock = StartupBlock.READ) }
        false
    }

    @Suppress("AvoidMutableCollections") // java.nio.file.Path
    @SuppressLint("UseKtx") // Check the result of commit.
    private fun cleanUnpaired(fresh: Boolean = false): Boolean {
        val isCleaned = runCatching {
            store.clearKey()
            ActionJournal.forget(journalPath())
            val reset = preferences.edit().clear()
            if (fresh) reset.putString(PAIRING_ID, UUID.randomUUID().toString())
            check(reset.commit())
        }.isSuccess
        update { copy(startupBlock = if (isCleaned) null else StartupBlock.CLEANUP) }
        return isCleaned
    }

    fun retryStartup() {
        scope.launch {
            when (state.value.startupBlock) {
                StartupBlock.CLEANUP -> cleanUnpaired()
                StartupBlock.READ -> restorePairing()
                null -> Unit
            }
        }
    }

    @Suppress("AvoidMutableCollections") // java.nio.file.Path
    private fun loadActions(): ActionJournal {
        journal = null
        val loaded = storage.journal(journalPath(), checkNotNull(pairing), pairingId())
        loaded.confirm(pairingSaved = isPairingIdSaved())
        // A failed rollback can leave only the old swipe visible on disk.
        // Resolve that exact swipe before timers, replay or another tap.
        if (!loaded.needsReview) {
            uncertainUndo?.let { if (it in loaded.actions) loaded.undo(it) }
            uncertainUndo = null
        }
        journal = loaded
        expired.addAll(loaded.expired(storage.now()) - removals.keys)
        return loaded
    }

    @Suppress("AvoidMutableCollections") // java.nio.file.Path
    private fun open(pair: Pairing) {
        val local = storage.replica(path(pair, "local"))
        disconnect()
        replica?.close()
        pairing = pair
        replica = local
        val opened = local.state
        val isSettled = runCatching { loadActions().replay(local, expired) }.isSuccess
        watchRemovals {
            copy(
                isPaired = true,
                startupBlock = null,
                pairingRevision = pairingRevision + 1,
                local = local.state,
                vpn = preferences.getString("vpn", "").orEmpty(),
                event = if (preferences.getBoolean(REVOKED, false)) HostEvent.REVOKED else HostEvent.OFFLINE,
                hasWarning = preferences.getBoolean("warning", false),
                pause = if (isSettled) null else pauseReason(),
                review = null,
                failures = emptyMap(),
                message = null,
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
        }.onFailure { update { copy(message = "Could not start sync. Retry in Settings.") } }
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
                update { copy(event = event, isSynced = false, isFresh = false, message = null) }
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
            val isCurrent = isSent && state.value.event == HostEvent.CONNECTED
            if (hasChanged) {
                watchRemovals { copy(local = local.state, isSynced = isCurrent) }
                refreshSurfaces()
            } else {
                update { copy(isSynced = isCurrent) }
            }
        }.onFailure {
            if (local.needsRecovery) {
                pauseForRecovery()
            } else {
                disconnect()
                update { copy(message = "Could not sync. Your saved edits are on this device.") }
            }
        }
    }

    private fun refreshSurfaces() {
        runCatching { alerts.refresh(state.value) }.onFailure {
            update { copy(message = "Could not schedule alerts. Check notification permissions.") }
        }
        refreshWidgets()
    }

    private fun refreshWidgets() {
        scope.launch {
            try {
                TodosWidget().updateAll(app)
            } catch (_: java.io.IOException) {
                update { copy(message = "Widget update failed. Open the app to retry.") }
            }
        }
    }

    fun pair(address: String, pin: String) {
        scope.launch {
            val current = state.value
            if (!current.isReady || current.startupBlock != null || current.isPairing) return@launch
            if (!app.networkAllowed()) return@launch
            // Check the local files before sending a one-use PIN. A revoked
            // pairing still owns its edits, journal and pairing ID.
            if (pairing == null && !restorePairing(fresh = true)) return@launch
            update { copy(isPairing = true, message = null) }
            runCatching {
                val pair = Pairing(pairWithPin(address.trim(), Build.MODEL, pin))
                require(pairing == null || pairing?.document == pair.document)
                store.write(pair)
                preferences.edit {
                    remove(REVOKED).remove("last")
                }
                open(pair)
            }.onFailure {
                update { copy(message = "Pairing failed. Check the Mac address and request a fresh PIN.") }
            }
            update { copy(isPairing = false) }
        }
    }

    fun unpair() {
        scope.launch {
            // A failed removal leaves the credential, live session and both sync jobs intact.
            runCatching { store.removeCredential() }.onFailure {
                update { copy(message = "Could not unpair. Check device storage and try again.") }
                return@launch
            }
            disconnect()
            cancelSyncWork()
            journal = null
            uncertainUndo = null
            watchRemovals()
            alerts.clear()
            replica?.close()
            replica = null
            pairing = null
            // An interrupted unpair also runs this cleanup on unpaired startup.
            cleanUnpaired()
            mutable.value = ScreenState(
                isReady = true,
                startupBlock = state.value.startupBlock,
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
                update { copy(message = "Enter a hostname or host:port.") }
                return@launch
            }
            preferences.edit { putString("vpn", value) }
            update { copy(vpn = value, message = null) }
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

    private fun swipe(id: String) = journal?.run { actions.find { it.todo == id && it.change == Change.DELETE } }

    override suspend fun save(editor: EditSession, value: TodoItem): SaveResult = withContext(io) {
        if (state.value.isSaveBlocked) return@withContext SaveResult.FAILED
        val pending = swipe(value.id)
        if (pending != null) {
            // Once the user sees the prompt, the last saved version must survive even process death.
            return@withContext if (cancel(pending)) SaveResult.CHOOSE else SaveResult.FAILED
        }
        if (mutate(waitForRecovery = true) { save(editor, value) }) SaveResult.SAVED else SaveResult.FAILED
    }

    suspend fun confirmDelete(editor: EditSession, revision: Int): Boolean = withContext(io) {
        val id = editor.initial.id
        if (revision != state.value.pairingRevision || swipe(id) != null) return@withContext false
        mutate(waitForRecovery = true) {
            require(open(id) != null && resume(editor) === editor)
            delete(id)
        }
    }

    // A completion supersedes the matching swipe in one journal record. A repeated completion
    // can still cancel a later swipe, even if the todo has already been completed.
    suspend fun complete(id: String, done: Boolean): Boolean = withContext(io) {
        val pending = swipe(id)
        val key = ActionKey(id, if (done) Operation.COMPLETE else Operation.REOPEN)
        if (pending != null && pending.id in expired) return@withContext false
        if (state.value.isSaveBlocked || pending != null) {
            queueCompletion(key, done)
        } else {
            val isDone = mutate(key = key) { complete(id, done) }
            if (isDone) clearFailure(key)
            isDone
        }
    }

    private fun queueCompletion(key: ActionKey, done: Boolean): Boolean {
        val error = "Could not record the change. Check device storage and tap the todo again."
        val isAccepted = accept(key, error) {
            record(key.todo, if (done) Change.COMPLETE else Change.REOPEN)
        }
        if (isAccepted && !state.value.isSaveBlocked) settle()
        return isAccepted
    }

    fun remove(todo: TodoItem) {
        val deadline = storage.now() + UNDO_MS
        scope.launch {
            val error = "Could not remove “${todo.title}”. Check device storage and swipe again."
            accept(ActionKey(todo.id, Operation.REMOVE), error) { record(todo.id, Change.DELETE, deadline) }
        }
    }

    fun undo(removal: Removal) {
        scope.launch {
            val pending = swipe(removal.todo.id)
            if (pending?.id == removal.actionId) cancel(pending)
        }
    }

    private fun cancel(action: PendingAction): Boolean {
        if (action.id in expired) return false
        val key = ActionKey(action.todo, Operation.UNDO)
        val isSaved = accept(key, "Could not undo. Check device storage and tap Undo again.") { undo(action) }
        if (!isSaved && journal?.uncertain == true) uncertainUndo = action
        return isSaved
    }

    private fun clearFailure(key: ActionKey) {
        if (key in state.value.failures) update { copy(failures = failures - key) }
    }

    private fun accept(key: ActionKey, problem: String, change: ActionJournal.() -> Unit): Boolean {
        val actions = journal
        if (actions == null || state.value.pause == SavePause.JOURNAL) return false
        return runCatching {
            if (!isPairingIdSaved()) throw IOException("Could not save the pairing ID")
            actions.change()
        }.onSuccess {
            clearFailure(key)
            watchRemovals()
        }.onFailure {
            if (actions.uncertain || actions.needsReview) {
                pauseForRecovery()
            } else {
                update { copy(failures = failures + (key to problem)) }
            }
        }.isSuccess
    }

    // Offer Undo for the time that each swipe has left, including after a restart.
    private fun watchRemovals(transform: ScreenState.() -> ScreenState = { this }) {
        val swipes = journal?.actions.orEmpty().filter { it.change == Change.DELETE }
        val ids = swipes.map { it.id }.toSet()
        (removals.keys - ids).forEach { removals.remove(it)?.cancel() }
        expired.retainAll(ids)
        for (swipe in swipes.filter { it.id !in removals }) {
            val left = (swipe.deadline ?: 0) - storage.now()
            removals[swipe.id] = scope.launch {
                delay(left.coerceIn(0, UNDO_MS))
                if (swipe.id in removals) {
                    expired.add(swipe.id)
                    settle()
                }
            }
        }
        val local = replica?.state ?: LocalState()
        val todos = (local.drafts.orphaned + local.snapshot.items).associateBy { it.id }
        val rows = swipes.mapNotNull { swipe ->
            todos[swipe.todo]?.let { Removal(it, swipe.id, swipe.id !in expired) }
        }
        update { transform().copy(removing = rows) }
    }

    private fun settle() {
        val local = replica ?: return
        val before = local.state
        if (state.value.isSaveBlocked) {
            watchRemovals()
        } else {
            runCatching { replay(local) }
                .onSuccess { if (local.state !== before) publishSave(local) else watchRemovals() }
                .onFailure { pauseForRecovery() }
        }
    }

    private fun replay(local: Replica) {
        checkNotNull(journal).replay(local, expired)
    }

    private suspend fun awaitRecovery() {
        state.first { !it.isSaveBlocked }
    }

    private fun pauseReason(): SavePause {
        val actions = journal
        return when {
            actions == null || actions.uncertain || actions.needsReview -> SavePause.JOURNAL
            actions.directoryPending -> SavePause.DIRECTORY
            else -> SavePause.CHECKPOINT
        }
    }

    private fun pauseForRecovery() {
        disconnect()
        watchRemovals { copy(pause = pauseReason(), message = null) }
        refreshWidgets()
    }

    fun retryLocalSave() {
        scope.launch {
            val local = replica ?: return@launch
            if (state.value.isSaveBlocked && state.value.review == null) recover(local)
        }
    }

    fun closeReview(review: ActionReview) {
        scope.launch {
            if (state.value.review === review) {
                update { copy(review = null) }
                refreshWidgets()
            }
        }
    }

    fun finishReview(review: ActionReview, selected: Set<String>) {
        scope.launch {
            val local = replica ?: return@launch
            if (state.value.review !== review || !review.accepts(selected)) return@launch
            update { copy(review = null) }
            recover(local, selected)
        }
    }

    private fun retryActions(selected: Set<String>?): ActionJournal {
        if (state.value.pause == SavePause.CHECKPOINT) return checkNotNull(journal)
        if (selected == null) {
            journal?.restoreMissing(uncertainUndo)
        } else {
            checkNotNull(journal).recover(selected)
        }
        return loadActions()
    }

    private fun recover(local: Replica, selected: Set<String>? = null) {
        runCatching {
            val actions = retryActions(selected)
            if (local.needsRecovery) local.retryCheckpoint()
            if (actions.needsReview) {
                if (local.state.initialized) local.confirm()
                val review = ActionReview(local.state, actions.candidates.filterNot { it == uncertainUndo })
                watchRemovals { copy(local = local.state, review = review, message = null) }
                refreshWidgets()
                return
            }
            replay(local)
        }.onSuccess {
            publishSave(local)
            if (isActive) reconnect()
        }.onFailure {
            watchRemovals {
                copy(
                    pause = pauseReason(),
                    review = null,
                    message = "Still unable to save. Check device storage and retry.",
                )
            }
            refreshWidgets()
        }
    }

    private fun publishSave(local: Replica) {
        watchRemovals { copy(local = local.state, pause = null, review = null, isSynced = false, message = null) }
        refreshSurfaces()
        if (state.value.event == HostEvent.REVOKED) return
        runCatching {
            work.enqueueUniqueWork(
                "changes",
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(connected).build(),
            )
        }.onFailure {
            update { copy(message = "Saved locally. Reopen the app to retry sync.") }
        }
    }

    private suspend fun mutate(
        waitForRecovery: Boolean = false,
        key: ActionKey? = null,
        action: Replica.() -> Unit,
    ): Boolean = withContext(io) {
        val local = replica ?: return@withContext false
        if (state.value.isSaveBlocked || local.needsRecovery) return@withContext false
        runCatching { local.action() }.fold(
            onSuccess = {
                if (state.value.local !== local.state) publishSave(local)
                true
            },
            onFailure = {
                saveFailed(local = local, failure = it, waitForRecovery = waitForRecovery, key = key)
            },
        )
    }

    private suspend fun saveFailed(
        local: Replica,
        failure: Throwable,
        waitForRecovery: Boolean,
        key: ActionKey?,
    ): Boolean {
        if (local.needsRecovery) {
            pauseForRecovery()
            // Resume only the submitting editor. Broadcasts must return promptly.
            if (waitForRecovery) {
                awaitRecovery()
                return replica === local
            }
        } else {
            val error = if (failure is IOException) {
                "Could not save locally. Check device storage and retry."
            } else {
                "Could not save. Confirm the todo and its list still exist."
            }
            update {
                if (key == null) copy(message = error) else copy(failures = failures + (key to error))
            }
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
