package me.haroldmartin.einktodos

import android.content.Context
import androidx.core.content.edit
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.haroldmartin.todos.sync.ActionJournal
import me.haroldmartin.todos.sync.Pairing
import me.haroldmartin.todos.sync.Replica
import me.haroldmartin.todos.sync.SyncStatus
import me.haroldmartin.todos.sync.TodoItem
import me.haroldmartin.todos.sync.applyCommand
import me.haroldmartin.todos.sync.map
import org.automerge.Document
import org.automerge.ObjectId
import org.automerge.ObjectType
import org.automerge.repo.Repo
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import java.io.IOException
import java.nio.channels.FileChannel
import java.util.Date
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** Runs a repository until its process "dies". Nothing that is still queued or delayed runs after that. */
private class Process : CoroutineDispatcher() {
    private val worker = Executors.newSingleThreadExecutor()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        try {
            worker.execute(block)
        } catch (_: RejectedExecutionException) {
            // This process is gone.
        }
    }

    fun kill() {
        worker.shutdownNow()
        assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS))
    }
}

/**
 * The isolated app with a pairing, two lists and no reachable Mac. The pairing is marked as revoked,
 * so nothing dials. Local edits work as usual.
 */
internal class Sandbox : AutoCloseable {
    val target: Context = InstrumentationRegistry.getInstrumentation().targetContext
    val work = UUID.randomUUID().toString()
    val home = UUID.randomUUID().toString()
    val mac: Document
    private val repo: Repo
    private val status: SyncStatus
    private val pairing: Pairing
    private var process: Process? = null
    private var replica: Replica? = null

    @Volatile var now = 1_000_000L
    @Volatile var isCheckpointBroken = false
    @Volatile var checkpointChecksLeft = Int.MAX_VALUE
    @Volatile var isJournalBroken = false
    @Volatile var isAppendFull = false
    @Volatile var isRollbackBroken = false
    @Volatile var isJournalDirectoryBroken = false
    @Volatile var isJournalUnavailable = false
    @Volatile var isKeyDeletionBlocked = false
    @Volatile var openFailure: Throwable? = null
    @Volatile var nextOriginalFailure: Throwable? = null
    @Volatile var isOriginalUnreadable = false
    @Volatile var isOtherMac = false
    @Volatile var pinAttempts = 0
    @Volatile var keyDeletionAttempts = 0
    val repository get() = target.todos
    val state get() = repository.state.value
    val actions get() = target.noBackupFilesDir.resolve("actions")
    val directory get() = target.noBackupFilesDir.resolve(pairing.document.toString().removePrefix("automerge:"))
    private val app get() = target.applicationContext as TodosApplication

    init {
        // These tests replace the pairing and its document.
        assumeTrue("Install with -PisolatedDeviceTest", target.packageName.endsWith(".sandbox"))
        mac = Document()
        repo = Repo.load()
        val url = repo.create().get().url
        status = SyncStatus(url)
        pairing = pairing(url.toString())
        mac.startTransaction().use { tx ->
            tx.set(ObjectId.ROOT, "schemaVersion", 1)
            val lists = tx.set(ObjectId.ROOT, "lists", ObjectType.MAP)
            for ((id, name) in mapOf(work to "Work", home to "Home")) {
                val row = tx.set(lists, id, ObjectType.MAP)
                tx.set(row, "name", name)
                tx.set(row, "createdAt", Date())
                tx.set(row, "ext", ObjectType.MAP)
            }
            tx.set(ObjectId.ROOT, "todos", ObjectType.MAP)
            tx.commit()
        }
    }

    private fun pairing(document: String) = Pairing(
        "todos-sync://pair?document=$document&fingerprint=${"a".repeat(64)}&secret=${"b".repeat(64)}",
    )

    fun add(title: String, list: String = work): TodoItem =
        TodoItem(mac.applyCommand(listOf("add", list, title)), list, title)

    /** Write what an earlier run of the app left on the device. */
    fun install(revoked: Boolean = true) {
        PairStore(target).write(pairing)
        target.getSharedPreferences("sync", Context.MODE_PRIVATE).edit(commit = true) { putBoolean("revoked", revoked) }
        Replica(directory.resolve("local").toPath()).use { it.merge(mac, status) }
    }

    fun otherDocument() = PairStore(target).write(pairing(repo.create().get().url.toString()))

    fun start(): TodoRepository {
        kill()
        val process = Process().also { this.process = it }
        val storage = Storage(
            now = { now },
            enroll = { _, _ ->
                pinAttempts++
                if (isOtherMac) pairing(repo.create().get().url.toString()) else pairing
            },
            pairStore = { context ->
                PairStore(context) { keys, alias ->
                    keyDeletionAttempts++
                    if (isKeyDeletionBlocked) throw java.security.KeyStoreException("Test key deletion failure")
                    keys.deleteEntry(alias)
                }
            },
            replica = { file ->
                openFailure?.let { throw it }
                if (file == directory.resolve("local").toPath()) {
                    nextOriginalFailure?.let {
                        nextOriginalFailure = null
                        throw it
                    }
                }
                if (isOriginalUnreadable && file == directory.resolve("local").toPath()) {
                    throw IOException("Test persistent checkpoint read failure")
                }
                Replica(file) { directory ->
                    if (isCheckpointBroken || checkpointChecksLeft-- <= 0) throw IOException("Test directory sync failure")
                    FileChannel.open(directory).use { it.force(true) }
                }.also { replica = it }
            },
            journal = { file, pair, id ->
                if (isJournalUnavailable) throw IOException("Test journal open failure")
                ActionJournal(
                    file, pair.document.toString(), id,
                    rollback = {
                        if (isRollbackBroken) throw IOException("Test rollback failure")
                        it.force(true)
                    },
                    syncDirectory = {
                        if (isJournalDirectoryBroken) throw IOException("Test journal directory sync failure")
                        FileChannel.open(it).use { dir -> dir.force(true) }
                    },
                ) {
                    if (isAppendFull && it.size() > 0) throw IOException("No space left on device")
                    if (isJournalBroken) throw IOException("Test journal failure")
                    it.force(true)
                }
            },
        )
        val repository = TodoRepository(app, process, storage)
        app.testRepository = repository
        await { it.isReady }
        return repository
    }

    /** Stop as if Android ended the process, at any point in its work. */
    fun kill() {
        process?.kill()
        process = null
        app.testRepository = null
    }

    // A failed cleanup can leave the state unchanged. Wait for the serial
    // worker to finish before removing the test obstruction.
    fun awaitStorage() = runBlocking { withContext(checkNotNull(process)) { Unit } }

    fun pair() {
        assertTrue(target.networkAllowed())
        repository.pair("test.invalid", "012345")
        awaitStorage()
    }

    fun loseKey() {
        check(target.packageName.endsWith(".sandbox"))
        java.security.KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            check(containsAlias("todos-sync"))
            deleteEntry("todos-sync")
            check(!containsAlias("todos-sync"))
        }
    }

    fun await(predicate: (ScreenState) -> Boolean): ScreenState = runBlocking {
        try {
            withTimeout(30_000) { repository.state.first(predicate) }
        } catch (failure: kotlinx.coroutines.TimeoutCancellationException) {
            val last = state
            throw AssertionError(
                "Last items ${last.items.map { it.title to it.completed }}, removing=${last.removing}, " +
                    "blocked=${last.isSaveBlocked}, pending=${last.local.pending}, problem=${last.problem}",
                failure,
            )
        }
    }

    /** Save a new todo while the directory sync fails. The editor waits for recovery, so do not wait for it. */
    fun interruptSave(title: String) {
        val interrupted = repository
        isCheckpointBroken = true
        CoroutineScope(Dispatchers.Default).launch {
            val item = TodoItem("", work, title)
            interrupted.save(checkNotNull(interrupted.edit(item)), item)
        }
        await { it.isSaveBlocked }
    }

    /** Merge with the Mac as a connected session does, then publish the result. */
    fun sync() = runBlocking {
        withContext(checkNotNull(process)) {
            val local = checkNotNull(replica)
            repository.afterExchange(local, local.merge(mac, status))
            // A first download can also open the previous checkpoint to merge its edits.
            replica = local
        }
    }

    fun removeWork() {
        mac.startTransaction().use {
            it.delete(it.map(ObjectId.ROOT, "lists"), work)
            it.commit()
        }
        sync()
    }

    /** Remove everything that install() and the repository wrote. */
    fun reset() {
        kill()
        Alerts(target).clear()
        PairStore(target).run {
            removeCredential()
            clearKey()
        }
        target.getSharedPreferences("sync", Context.MODE_PRIVATE).edit(commit = true) { clear() }
        ActionJournal.forget(actions.toPath())
        directory.deleteRecursively()
    }

    override fun close() {
        reset()
        repo.close()
        mac.free()
    }
}
