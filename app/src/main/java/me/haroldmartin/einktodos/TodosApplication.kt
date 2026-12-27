package me.haroldmartin.einktodos

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
import java.io.IOException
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
    private val main by lazy { TodoRepository(this) }

    /** Device tests use a repository whose storage and clock they control. */
    @Suppress("AvoidVarsExceptWithDelegate")
    internal var testRepository: TodoRepository? = null
    internal val repository get() = testRepository ?: main

    override fun onCreate() {
        super.onCreate()
        ProcessLifecycleOwner.get().lifecycle.addObserver(repository)
        val network = getSystemService(ConnectivityManager::class.java)
        network.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = repository.onNetworkAvailable()
        })
    }
}

/** A swiped todo. Its row stays hidden after the Undo time, until the deletion is saved. */
internal data class Removal(val todo: TodoItem, val actionId: String, val isUndoable: Boolean)

internal data class ScreenState(
    val isReady: Boolean = false,
    val startupBlock: StartupBlock? = null,
    val recoveryDocument: String? = null,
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
    val hasRenewalTarget get() = startupBlock == StartupBlock.READ && recoveryDocument != null
    val isPairingAllowed get() = isReady && (startupBlock == null || hasRenewalTarget) && !isSaveBlocked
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
    hasRenewalTarget -> NetworkMode.DISCOVER
    isPaired && startupBlock != null -> NetworkMode.OFF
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

private fun WorkManager.schedulePeriodicSync() {
    val periodic = PeriodicWorkRequestBuilder<SyncWorker>(PERIOD_MINUTES, TimeUnit.MINUTES)
        .addTag(PERIODIC)
        .setConstraints(connected)
        .build()
    enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, periodic)
}

private fun WorkManager.cancelSyncWork() {
    cancelUniqueWork(PERIODIC)
    cancelUniqueWork("changes")
}

private const val FP_LENGTH = 12

// Only the serial dispatcher mutates this process-wide owner of the native document.
@Suppress("AvoidVarsExceptWithDelegate", "TooManyFunctions")
internal class TodoRepository(
    private val app: Application,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val storage: Storage = Storage(),
) : DefaultLifecycleObserver, TodoStore {
    private val io = dispatcher.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val files = LocalFiles(app, storage)
    private val preferences = files.preferences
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
        scope.launch {
            while (true) {
                delay(POLL_MS)
                if (isActive) session?.let { live -> exchange { live.pump(this) } }
            }
        }
    }

    private fun update(block: ScreenState.() -> ScreenState) {
        mutable.value = state.value.block().withCurrentFailures()
    }

    // A read failure is never evidence of an unpaired device.
    private fun restorePairing(fresh: Boolean = false, recovery: StartupBlock? = null): Boolean = runCatching {
        val saved = files.store.read()
        if (saved == null) {
            cleanUnpaired(fresh)
        } else {
            open(saved, recovery)
            false
        }
    }.getOrElse {
        val document = files.recoveryDocument()
        update { copy(startupBlock = StartupBlock.READ, recoveryDocument = document) }
        if (isForeground && state.value.hasRenewalTarget) reconnect()
        false
    }

    private fun cleanUnpaired(fresh: Boolean = false): Boolean {
        val isCleaned = runCatching { files.cleanUnpaired(fresh) }.isSuccess
        update { copy(startupBlock = if (isCleaned) null else StartupBlock.CLEANUP, recoveryDocument = null) }
        return isCleaned
    }

    fun retryStartup() {
        scope.launch {
            when (state.value.startupBlock) {
                StartupBlock.CLEANUP -> cleanUnpaired()
                StartupBlock.READ, StartupBlock.DOCUMENT, StartupBlock.STORAGE -> restorePairing()
                null -> Unit
            }
        }
    }

    fun restoreFromMac(block: StartupBlock = StartupBlock.DOCUMENT) {
        scope.launch {
            if (state.value.startupBlock == block) restorePairing(recovery = block)
        }
    }

    private fun loadActions(): ActionJournal {
        journal = null
        val loaded = files.loadJournal(checkNotNull(pairing))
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

    private fun open(pair: Pairing, recovery: StartupBlock? = null) {
        val confirmed = recovery?.takeIf { state.value.recoveryDocument == pair.document.toString() }
        val local = runCatching { files.open(pair, confirmed) }.getOrElse { failure ->
            update { blockOpen(pair, failure, retrying = recovery != null) }
            return
        }
        activate(pair, local)
    }

    private fun activate(pair: Pairing, local: Replica) {
        disconnect()
        val isRenewal = replica === local
        if (!isRenewal) replica?.close()
        pairing = pair
        replica = local
        val opened = local.state
        val isSettled = isRenewal || replayOnOpen(local)
        watchRemovals {
            copy(
                isPaired = true,
                startupBlock = null,
                recoveryDocument = null,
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
        if (state.value.event == HostEvent.REVOKED) work.cancelSyncWork() else work.schedulePeriodicSync()
        when {
            isSettled && local.state !== opened -> publishSave(local)
            local.state.initialized -> refreshSurfaces()
        }
        if (isActive) reconnect()
    }

    private fun replayOnOpen(local: Replica): Boolean {
        // Confirm ownership even before the first snapshot so a previous
        // document's actions cannot survive a switch. Wait for actual targets
        // before showing review, starting timers or blocking sync for replay.
        val verified = runCatching {
            if (local.state.initialized) {
                loadActions().replay(local, expired)
            } else {
                files.loadJournal(checkNotNull(pairing))
            }
        }
        return verified.isSuccess || !local.state.initialized
    }

    fun onNetworkAvailable() {
        scope.launch { if (isActive) reconnect() }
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
        val path = files.path(pair, "repo")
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
                if (event == HostEvent.REVOKED) work.cancelSyncWork()
            }
        }
    }

    // The production session and isolated test Mac both run on the serial dispatcher.
    internal fun exchange(pump: Replica.() -> Boolean) {
        val local = replica ?: return
        val pair = pairing
        if (pair == null || state.value.startupBlock != null) return
        runCatching {
            afterExchange(local, local.pump())
        }.onFailure { failure ->
            if (local.needsRecovery) {
                pauseForRecovery()
            } else {
                disconnect()
                update {
                    if (!local.state.initialized && failure.isInvalidCheckpoint()) {
                        blockOpen(pair, failure)
                    } else {
                        copy(message = "Could not sync. Your saved edits are on this device.")
                    }
                }
            }
        }
    }

    private fun afterExchange(local: Replica, isSent: Boolean) {
        val received = local.state
        if (!state.value.local.initialized && received.initialized) {
            if (!replayOnOpen(local)) return pauseForRecovery()
            // The Mac confirmed only the incoming heads, before replay.
            if (local.state !== received) return publishSave(local)
        }
        val hasChanged = state.value.local !== local.state
        val isCurrent = isSent && state.value.event == HostEvent.CONNECTED
        if (hasChanged) {
            watchRemovals { copy(local = local.state, isSynced = isCurrent) }
            refreshSurfaces()
        } else {
            update { copy(isSynced = isCurrent) }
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
            val ready = preparePairing() ?: return@launch
            update { copy(isPairing = true, message = null) }
            runCatching {
                val pair = files.enroll(address, pin, ready)
                val live = replica
                if (live == null) open(pair) else activate(pair, live)
            }.onFailure {
                update { copy(message = "Pairing failed. Check the Mac address and request a fresh PIN.") }
            }
            update { copy(isPairing = false) }
        }
    }

    // Check local storage before spending a one-use PIN. Renewal keeps the open document and journal.
    private fun preparePairing(): PairingCheck.Ready? {
        val current = state.value
        val isAllowed = current.isPairingAllowed && !current.isPairing && app.networkAllowed()
        val isRenewal = pairing != null || current.hasRenewalTarget
        if (!isAllowed || (!isRenewal && !restorePairing(fresh = true))) return null
        val expected = pairing?.document?.toString() ?: current.recoveryDocument
        val result = files.checkPairing(replica, expected)
        if (result is PairingCheck.Blocked) {
            if (replica?.needsRecovery == true) pauseForRecovery()
            update { copy(message = result.message) }
        }
        return result as? PairingCheck.Ready
    }

    fun unpair() {
        scope.launch {
            // A failed removal leaves the credential, live session and both sync jobs intact.
            runCatching { files.store.removeCredential() }.onFailure {
                update { copy(message = "Could not unpair. Check device storage and try again.") }
                return@launch
            }
            disconnect()
            work.cancelSyncWork()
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
        when {
            !state.value.local.initialized || pending?.id in expired -> false
            state.value.isSaveBlocked || pending != null -> queueCompletion(key, pending)
            else -> mutate(key = key) { complete(id, done) }.also { if (it) clearFailure(key) }
        }
    }

    private fun queueCompletion(key: ActionKey, pending: PendingAction?): Boolean {
        val error = "Could not record the change. Check device storage and tap the todo again."
        val isAccepted = accept(key, error, pending) {
            record(key.todo, if (key.operation == Operation.COMPLETE) Change.COMPLETE else Change.REOPEN)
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
        return accept(key, "Could not undo. Check device storage and tap Undo again.", action) { undo(action) }
    }

    private fun clearFailure(key: ActionKey) {
        if (key in state.value.failures) update { copy(failures = failures - key) }
    }

    private fun accept(
        key: ActionKey,
        problem: String,
        cancels: PendingAction? = null,
        change: ActionJournal.() -> Unit,
    ): Boolean {
        val actions = journal
        if (actions == null || state.value.pause == SavePause.JOURNAL) return false
        return runCatching {
            if (!files.isPairingIdSaved()) throw IOException("Could not save the pairing ID")
            actions.change()
        }.onSuccess {
            clearFailure(key)
            watchRemovals()
        }.onFailure {
            if (actions.uncertain || actions.needsReview) {
                // Completion and reopening also express an intent to keep this
                // exact swipe's todo, even if the tap could not be recorded.
                if (actions.uncertain) uncertainUndo = cancels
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
        watchRemovals { copy(local = replica?.state ?: local, pause = pauseReason(), message = null) }
        refreshSurfaces()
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
