package me.haroldmartin.todos.sync

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.UUID

enum class Change { DELETE, COMPLETE, REOPEN }

/** A change that the app has accepted but not saved. A deletion waits for its Undo [deadline]. */
data class PendingAction(
    val id: String,
    val document: String,
    val pairing: String,
    val todo: String,
    val change: Change,
    val deadline: Long? = null,
)

// Use on the same serial executor as Replica. Ordinary appends must work while
// the document directory cannot be synced, so keep one linked file.
class ActionJournal(
    private val file: Path,
    private val document: String,
    private val pairing: String,
    private val rollback: (FileChannel) -> Unit = { it.force(true) },
    private val syncDirectory: (Path) -> Unit = { FileChannel.open(it, READ).use { dir -> dir.force(true) } },
    private val flush: (FileChannel) -> Unit = { it.force(true) },
) {
    private val records = ActionRecords(document, pairing)
    private val waiting get() = records.waiting
    private var linked = !Files.notExists(file)
    private val directory = file.toAbsolutePath().parent
    var uncertain = false
        private set
    val needsReview get() = records.damaged
    val actions get() = if (needsReview || uncertain) emptyList() else waiting.values.toList()
    val candidates get() = if (needsReview) waiting.values.toList() else emptyList()
    private val damagedDigest: ByteArray?

    init {
        if (linked) {
            records.read(file)
            if (!needsReview && waiting.isEmpty()) reset()
        } else try {
            append(byteArrayOf())
        } catch (_: IOException) {
            // Try to link the empty file again when the first action arrives.
        }
        damagedDigest = if (needsReview) digest(file) else null
    }

    // A previous attempt may have stopped between replacing the queue and
    // syncing the containing directory. Verify it before trusting the new file.
    fun confirm() {
        if (linked) {
            FileChannel.open(file, READ).use { it.force(true) }
            syncDirectory(directory)
        }
    }

    private fun requireHealthy() {
        if (needsReview || uncertain) throw IOException("Verify pending actions before continuing")
    }

    fun record(todo: String, change: Change, deadline: Long? = null): PendingAction {
        requireHealthy()
        val isDeletion = change == Change.DELETE
        require(todo.isNotEmpty() && isDeletion == (deadline != null))
        val latest = waiting.values.lastOrNull { it.todo == todo }
        if (latest?.change == change) return latest
        val action = PendingAction(UUID.randomUUID().toString(), document, pairing, todo, change, deadline)
        append(action.frame())
        waiting.accept(action)
        return action
    }

    /** Forget an action after Undo or once its change is durable. */
    fun retire(id: String) {
        requireHealthy()
        if (id !in waiting) return
        append(retirement(id))
        waiting.remove(id)
        if (waiting.isEmpty()) reset()
    }

    fun expired(now: Long): Set<String> =
        actions.filter { it.deadline != null && it.deadline <= now }.map { it.id }.toSet()

    /** Confirm even when no action is due. A visible rename may still be waiting for its directory sync. */
    fun replay(replica: Replica, expired: Set<String>) {
        requireHealthy()
        if (!replica.state.initialized) return
        replica.confirm()
        for (action in actions) {
            if (action.deadline != null && action.id !in expired) continue
            replica.apply(action)
            retire(action.id)
        }
    }

    // An approved deletion is a fresh, explicit choice. It does not wait for the old timer.
    // This recovery step is the sole exception to writing in place. Before replacement the
    // original still requires review. Afterwards only approved actions are visible.
    fun recover(approved: Set<String>) {
        val original = checkNotNull(damagedDigest)
        val selected = candidates.filter { it.id in approved }
        require(selected.size == approved.size && selected.distinctBy { it.todo }.size == selected.size)
        check(original.contentEquals(digest(file))) { "Journal changed during review" }
        val archive = file.resolveSibling(ARCHIVE + pairing + "-" + original.joinToString("") { "%02x".format(it) })
        if (Files.notExists(archive)) {
            Checkpoint(archive, syncDirectory).write(TEMP) { output ->
                Files.newInputStream(file).use { it.copyTo(output) }
            }
        }
        check(original.contentEquals(digest(archive))) { "Could not verify archived journal" }
        syncDirectory(directory)
        val approvedActions = selected.map { if (it.change == Change.DELETE) it.copy(deadline = 0L) else it }
        // Never use this instance again if the replacement may have happened.
        uncertain = true
        Checkpoint(file, syncDirectory).write(TEMP) { output ->
            approvedActions.forEach { output.write(it.frame()) }
        }
        val verify = ActionRecords(document, pairing).apply { read(file) }
        check(!verify.damaged && verify.waiting.values.toList() == approvedActions)
    }

    /** Only unpairing forgets accepted actions and the private recovery copies. */
    fun clear() {
        waiting.clear()
        reset()
        forget(file)
    }

    private fun reset() {
        if (records.end == 0L) return
        try {
            FileChannel.open(file, WRITE).use {
                it.truncate(0)
                records.end = 0
                flush(it)
            }
        } catch (_: IOException) {
            // All retirements have already been flushed. Compaction can wait.
        }
    }

    private fun append(record: ByteArray) {
        if (!linked) Files.createDirectories(directory)
        val end = records.end
        val channel = FileChannel.open(file, CREATE, WRITE)
        try {
            channel.use {
                if (it.size() < end) {
                    uncertain = true
                    throw IOException("Journal shortened while open")
                }
                it.truncate(end)
                val buffer = ByteBuffer.wrap(record)
                // The commit marker can only reach disk after the payload is durable.
                if (record.isNotEmpty()) {
                    buffer.limit(record.size - COMMIT_BYTES)
                    while (buffer.hasRemaining()) it.write(buffer, end + buffer.position())
                    flush(it)
                    buffer.limit(record.size)
                    while (buffer.hasRemaining()) it.write(buffer, end + buffer.position())
                }
                flush(it)
                if (!linked) syncDirectory(directory)
            }
        } catch (failure: IOException) {
            // Interrupting force can close the original channel. Clear the interrupt
            // only while restoring the last durable boundary on an independent handle.
            val interrupted = Thread.interrupted()
            try {
                FileChannel.open(file, WRITE).use {
                    it.truncate(end)
                    rollback(it)
                    if (it.size() != end) throw IOException("Journal rollback incomplete")
                }
            } catch (error: IOException) {
                uncertain = true
                failure.addSuppressed(error)
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
            throw failure
        }
        linked = true
        records.end += record.size
    }

    companion object {
        private const val ARCHIVE = "actions.archive-"
        private const val TEMP = "actions.recovery-"

        /** Can also run on startup after an interrupted unpair. No document files are touched. */
        fun forget(file: Path) {
            Files.deleteIfExists(file)
            val directory = file.toAbsolutePath().parent
            Files.newDirectoryStream(directory).use { files ->
                for (entry in files) {
                    val name = entry.fileName.toString()
                    if (name.startsWith(ARCHIVE) || name.startsWith(TEMP)) Files.deleteIfExists(entry)
                }
            }
        }

        private fun digest(path: Path): ByteArray {
            val sum = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path).use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    sum.update(buffer, 0, count)
                }
            }
            return sum.digest()
        }
    }
}
