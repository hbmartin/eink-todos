package me.haroldmartin.todos.sync

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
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
    private var missing = false
    private var linked = !Files.notExists(file)
    private val directory = file.toAbsolutePath().parent
    var uncertain = false
        private set
    var directoryPending = false
        private set
    val needsReview get() = records.damaged
    val actions get() = if (needsReview || uncertain) emptyList() else waiting.values.toList()
    val candidates get() = if (needsReview) waiting.values.toList() else emptyList()
    private val damagedDigest: ByteArray?

    init {
        if (linked) {
            records.read(file)
            if (!needsReview && records.missingUndoCommit) {
                FileChannel.open(file, WRITE).use {
                    val tail = ByteBuffer.allocate(COMMIT_BYTES).putInt(COMMIT).flip()
                    while (tail.hasRemaining()) it.write(tail, records.end - COMMIT_BYTES + tail.position())
                    flush(it)
                }
            }
        } else try {
            append(byteArrayOf())
        } catch (_: IOException) {
            // Try to link the empty file again when the first action arrives.
        }
        damagedDigest = if (needsReview) digest(file) else null
    }

    // A previous attempt may have stopped between replacing the queue and
    // syncing the containing directory. Verify it before trusting the new file.
    fun confirm(pairingSaved: Boolean = true) {
        if (!linked) append(byteArrayOf())
        FileChannel.open(file, READ).use(flush)
        try {
            syncDirectory(directory)
        } catch (failure: IOException) {
            // Only the directory barrier may be deferred. A marker is written
            // *after* installation and is never copied into a replacement.
            if (!pairingSaved || !records.hasProof || needsReview || uncertain) throw failure
            directoryPending = true
            return
        }
        directoryPending = false
        if (needsReview || uncertain) return
        if (waiting.isEmpty()) reset(confirmed = true)
        if (pairingSaved && !records.hasProof) tryRecordProof()
    }

    // Proof is only needed for a future directory failure. If storage is
    // full, a clean rollback leaves today's verified queue usable without it.
    private fun tryRecordProof() {
        val prefix = records.end == 0L
        try {
            append(confirmation(document, pairing))
        } catch (failure: IOException) {
            if (uncertain) throw failure
            return
        }
        records.hasProof = true
        if (prefix) records.proofPrefix = records.end
    }

    private fun requireHealthy() {
        if (needsReview || uncertain) throw IOException("Verify pending actions before continuing")
    }

    // During a directory failure, even a duplicate tap needs a surviving
    // record in the confirmed file. Never recreate it or trust a new queue.
    private fun verifyForAppend() {
        requireHealthy()
        if (!directoryPending) return
        val current = ActionRecords(document, pairing)
        try {
            current.read(file)
            if (current.damaged || !current.hasProof || current.end != records.end || current.waiting != waiting) {
                throw IOException("Journal changed while awaiting confirmation")
            }
        } catch (error: IOException) {
            missing = error is NoSuchFileException
            uncertain = true
            throw error
        }
    }

    fun record(todo: String, change: Change, deadline: Long? = null): PendingAction {
        verifyForAppend()
        if (directoryPending && change == Change.DELETE) throw IOException("Verify journal before a new swipe")
        val isDeletion = change == Change.DELETE
        require(todo.isNotEmpty() && isDeletion == (deadline != null))
        val latest = waiting.values.lastOrNull { it.todo == todo }
        if (latest?.change == change) return latest
        val action = PendingAction(UUID.randomUUID().toString(), document, pairing, todo, change, deadline)
        append(action.frame())
        waiting.accept(action)
        return action
    }

    /** A user cancellation carries its own identity, unlike bookkeeping after replay. */
    fun undo(swipe: PendingAction) {
        verifyForAppend()
        require(swipe.change == Change.DELETE && waiting[swipe.id] == swipe)
        append(swipe.undoFrame(), undo = true)
        remove(swipe.id)
    }

    /** Retire an action whose change has reached the checkpoint. */
    fun retire(id: String) {
        requireHealthy()
        if (directoryPending) throw IOException("Confirm journal directory before retirement")
        if (id !in waiting) return
        append(retirement(id))
        remove(id)
    }

    private fun remove(id: String) {
        waiting.remove(id)
        if (waiting.isEmpty() && !directoryPending) reset()
    }

    fun expired(now: Long): Set<String> =
        actions.filter { it.deadline != null && it.deadline <= now }.map { it.id }.toSet()

    /** Confirm even when no action is due. A visible rename may still be waiting for its directory sync. */
    fun replay(replica: Replica, expired: Set<String>) {
        requireHealthy()
        if (directoryPending) throw IOException("Confirm journal directory before replay")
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

    // Only an explicit Retry may rebuild a vanished file from the last known
    // queue. A failed write with unknown contents must go through normal review.
    // The replacement keeps deadlines and earns its own proof when reopened.
    fun restoreMissing(canceled: PendingAction?) {
        // Retry can be the first operation after a confirmed queue disappears.
        val canRestore = missing || (directoryPending && !uncertain && !needsReview)
        if (!canRestore || !Files.notExists(file)) return
        val remaining = waiting.values.filterNot { it == canceled }
        if (remaining.isEmpty()) return
        Checkpoint(file, syncDirectory).write(TEMP) { output ->
            remaining.forEach { output.write(it.frame()) }
        }
    }

    /** Only unpairing forgets accepted actions and the private recovery copies. */
    fun clear() {
        forget(file)
        waiting.clear()
        records.end = 0
        records.proofPrefix = 0
        records.hasProof = false
        linked = false
    }

    private fun reset(confirmed: Boolean = false) {
        // A marker appended to a legacy queue can follow live actions. Never
        // cut back to it and lose subsequent retirements. Rebuild when empty.
        val prefix = records.proofPrefix
        if (records.end == prefix || (records.hasProof && prefix == 0L && !confirmed)) return
        try {
            FileChannel.open(file, WRITE).use {
                it.truncate(prefix)
                records.end = prefix
                records.hasProof = prefix > 0
                flush(it)
            }
        } catch (failure: IOException) {
            if (confirmed) throw failure
            // All retirements have already been flushed. Compaction can wait.
        }
    }

    private fun append(record: ByteArray, undo: Boolean = false) {
        if (!linked) Files.createDirectories(directory)
        val end = records.end
        val channel = try {
            if (linked) FileChannel.open(file, WRITE) else FileChannel.open(file, CREATE, WRITE)
        } catch (error: NoSuchFileException) {
            missing = linked
            uncertain = linked
            throw error
        }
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
                    if (it.size() < end) throw IOException("Journal shortened before rollback")
                    // Keep the checked Undo body in place if the independent
                    // handle cannot flush. A restart can still honor that intent.
                    if (undo && it.size() > end) rollback(it)
                    it.truncate(end)
                    try {
                        rollback(it)
                        if (it.size() != end) throw IOException("Journal rollback incomplete")
                    } catch (error: IOException) {
                        if (undo) restoreUndo(end, record, error)
                        throw error
                    }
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

    // If truncation itself could not be confirmed, preserve the exact
    // cancellation for reopening. The repository also retains it in memory.
    private fun restoreUndo(end: Long, record: ByteArray, failure: IOException) {
        try {
            FileChannel.open(file, WRITE).use {
                if (it.size() != end) return
                val buffer = ByteBuffer.wrap(record)
                while (buffer.hasRemaining()) it.write(buffer, end + buffer.position())
                it.force(true)
            }
        } catch (error: IOException) {
            failure.addSuppressed(error)
        }
    }

    companion object {
        private const val ARCHIVE = "actions.archive-"
        private const val TEMP = "actions.recovery-"

        /** Read only. A new PIN exchange still has to return this same document before renewal. */
        fun recoveryDocument(file: Path, pairing: String): String? {
            val records = ActionRecords(null, pairing)
            records.read(file)
            return records.recoveryDocument
        }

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
            FileChannel.open(directory, READ).use { it.force(true) }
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
