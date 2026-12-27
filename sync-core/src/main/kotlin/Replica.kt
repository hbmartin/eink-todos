package me.haroldmartin.todos.sync

import org.automerge.ChangeHash
import org.automerge.Document
import org.automerge.ObjectId
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.UTFDataFormatException
import java.nio.file.Files
import java.nio.file.Path
import java.time.DateTimeException

/** The stored bytes failed decoding. Only this failure permits archiving a checkpoint for restore. */
class InvalidCheckpointException internal constructor(cause: Exception) :
    IOException("Invalid local checkpoint", cause)

data class LocalState(
    val snapshot: Snapshot = Snapshot(),
    val drafts: Drafts = Drafts(emptyList(), emptyList()),
    val pending: Int = 0,
    val initialized: Boolean = false,
)

// Repo's storage queue is asynchronous. Commit a checkpoint with the local action
// count and draft journal before acknowledging a write to any Android surface.
// Call on one serial executor, including merge and close.
class Replica internal constructor(private val file: Path, private val checkpoint: Checkpoint) : AutoCloseable {
    constructor(file: Path) : this(file, Checkpoint(file))

    /** Device tests replace [syncDirectory] to interrupt a save after its file is in place. */
    constructor(file: Path, syncDirectory: (Path) -> Unit) : this(file, Checkpoint(file, syncDirectory))

    private var current: Document? = null
    internal var retryOriginal: (() -> Replica?)? = null
    internal var beforeNextSave: (() -> Unit)? = null
    private class Replacement(val heads: Set<ChangeHash>, val pending: Int, val drafts: Drafts)
    private var replacement: Replacement? = null
    val needsRecovery get() = checkpoint.needsRecovery
    var state = LocalState()
        private set

    init {
        // Only a confirmed absence may start a new local document.
        if (!Files.notExists(file)) load()
    }

    private fun load() {
        DataInputStream(Files.newInputStream(file).buffered()).use { input ->
            val (count, drafts, doc) = decodeCheckpoint {
                require(input.readInt() == 1)
                val count = input.readInt()
                require(count >= 0)
                val drafts = Drafts(input.items(), input.items())
                Triple(count, drafts, Document.load(input.readBytes()))
            }
            try {
                replacement?.let {
                    check(doc.heads.toSet() == it.heads && count == it.pending && drafts == it.drafts) {
                        "Local checkpoint does not match the interrupted save"
                    }
                }
                val next = LocalState(decodeCheckpoint { doc.snapshot() }, drafts, count, true)
                current?.free()
                current = doc
                state = next
            } finally {
                if (doc !== current) doc.free()
            }
        }
    }

    // After a successful rename, retry the directory barrier and reload the
    // visible checkpoint. Replaying the original command could duplicate an add.
    fun retryCheckpoint() {
        checkNotNull(replacement)
        checkpoint.confirmReplacement(::load)
        replacement = null
    }

    // The process can stop after a rename but before the directory sync. The next one then opens a
    // checkpoint that a power loss could still undo.
    fun confirm() {
        check(!needsRecovery)
        checkpoint.confirm()
    }

    fun edit(item: TodoItem) =
        if (item.id.isEmpty()) EditSession(item, null) else requireNotNull(open(item.id))

    /** Open a todo from its list or from Needs a list. Return null once it is gone from both. */
    fun open(id: String): EditSession? {
        state.drafts.orphaned.find { it.id == id }?.let { return EditSession(it, null) }
        val item = state.snapshot.items.find { it.id == id && isListed(it) } ?: return null
        return EditSession(item, checkNotNull(current))
    }

    /**
     * Continue an unsaved edit. Keep its original heads while the same row can still take it.
     * Otherwise return a session for the recovered draft, or the old one if the todo is gone.
     */
    fun resume(session: EditSession): EditSession {
        val id = session.initial.id
        val draft = state.drafts.orphaned.find { it.id == id }
        val isCurrent = when {
            id.isEmpty() -> true
            session.isNew -> draft == session.initial
            else -> draft == null && session.isCurrent(checkNotNull(current))
        }
        return if (isCurrent) session else open(id) ?: session
    }

    private fun isListed(item: TodoItem) = state.snapshot.lists.any { it.id == item.listId }

    fun save(session: EditSession, value: TodoItem) {
        val oldId = value.id
        change { doc ->
            val reassigning = state.drafts.orphaned.any { it.id == oldId }
            if (session.isNew && oldId.isNotEmpty()) require(reassigning)
            if (reassigning) {
                require(session.isNew && state.snapshot.invalidRows == 0)
                val todos = doc.map(ObjectId.ROOT, "todos")
                if (doc.get(todos, oldId).isPresent) {
                    val row = doc.map(todos, oldId)
                    val list = (doc.get(row, "listId").get() as org.automerge.AmValue.Str).value
                    require(state.snapshot.lists.none { it.id == list }) { "This item already has a list" }
                    doc.applyCommand(listOf("delete", oldId))
                }
            }
            val id = session.apply(doc, value)
            val drafts = state.drafts
            val created = oldId.isEmpty() || reassigning
            val item = doc.snapshot().items.single { it.id == id }
            drafts.copy(
                waiting = if (created) drafts.waiting + item else drafts.waiting.map { if (it.id == id) item else it },
                orphaned = drafts.orphaned.filterNot { it.id == oldId },
            )
        }
    }

    fun complete(id: String, done: Boolean) {
        if (state.snapshot.items.none { it.id == id && it.completed != done }) return
        change { doc ->
            doc.applyCommand(listOf(if (done) "complete" else "reopen", id))
            state.drafts.copy(waiting = state.drafts.waiting.map {
                if (it.id == id) it.copy(completed = done) else it
            })
        }
    }

    // A list can disappear before the Undo time of a swipe ends. Discard the recovered draft too.
    fun delete(id: String) = change { doc ->
        if (state.snapshot.items.any { it.id == id }) doc.applyCommand(listOf("delete", id))
        val drafts = state.drafts
        Drafts(drafts.waiting.filterNot { it.id == id }, drafts.orphaned.filterNot { it.id == id })
    }

    /** Apply an accepted action. A missing or already changed todo needs nothing, so repeats are harmless. */
    fun apply(action: PendingAction) {
        if (action.change == Change.DELETE) return delete(action.todo)
        val item = state.snapshot.items.find { it.id == action.todo } ?: return
        if (isListed(item)) complete(item.id, action.change == Change.COMPLETE)
    }

    private fun change(block: (Document) -> Drafts) {
        check(!needsRecovery)
        val branch = checkNotNull(current).fork()
        try {
            val drafts = block(branch)
            val isEdited = !branch.heads.contentEquals(current!!.heads)
            if (isEdited || drafts != state.drafts) commit(branch, drafts, state.pending + if (isEdited) 1 else 0)
        } finally {
            if (branch !== current) branch.free()
        }
    }

    // Called within DocHandle.withDocument. Never retain the borrowed handle.
    fun merge(remote: Document, status: SyncStatus): Boolean {
        check(!needsRecovery)
        val recovered = if (current == null) retryOriginal?.invoke() else null
        return recovered.use { merge(remote, status, it ?: this) }
    }

    // If the old checkpoint became readable while waiting for the Mac, carry
    // its unsent changes and draft journal into the first downloaded checkpoint.
    private fun merge(remote: Document, status: SyncStatus, source: Replica): Boolean {
        val local = source.current
        var drafts = source.state.drafts
        val changed = local == null || !local.heads.contentEquals(remote.heads)
        if (changed && local != null) {
            remote.merge(local)
            // A concurrent add can outlive its parent. Only remove our journaled
            // unacknowledged rows, inside the same serialized handle operation.
            val snapshot = remote.snapshot()
            // Carry the latest list and fields across removal of the merged row.
            drafts = drafts.reconcile(snapshot, false)
            if (snapshot.invalidRows == 0) {
                drafts.orphaned.filter { draft -> snapshot.items.any { it.id == draft.id } }.forEach {
                    remote.applyCommand(listOf("delete", it.id))
                }
            }
        }
        val synced = status.synced(remote.heads)
        val needsConfirmation = synced && (source.state.pending > 0 ||
            (drafts.waiting.isNotEmpty() && drafts.reconcile(source.state.snapshot, true) != drafts))
        if (current == null || changed || needsConfirmation) {
            val branch = remote.fork()
            try {
                commit(branch, drafts, if (synced) 0 else source.state.pending, synced)
            } finally {
                if (branch !== current) branch.free()
            }
        }
        return synced
    }

    private fun commit(doc: Document, drafts: Drafts, pending: Int, confirmed: Boolean = false) {
        val snapshot = doc.snapshot()
        val next = LocalState(snapshot, drafts.reconcile(snapshot, confirmed), pending, true)
        persist(doc, next)
    }

    /** The live replica remains authoritative during renewal, even if its file has disappeared. */
    fun saveForPairing() {
        check(!needsRecovery)
        current?.let { persist(it, state) }
    }

    private fun persist(doc: Document, next: LocalState) {
        // A failed cancellation may leave old consent visible on disk. Never
        // commit newer changes until a restart can no longer reuse it.
        beforeNextSave?.invoke()
        beforeNextSave = null
        try {
            checkpoint.write { output ->
                output.writeInt(1)
                output.writeInt(next.pending)
                output.items(next.drafts.waiting)
                output.items(next.drafts.orphaned)
                output.write(doc.save())
            }
        } catch (failure: Exception) {
            if (!needsRecovery) throw failure
            // Journal dates use canonical spellings even when the shared
            // document still has a legacy alias such as UTC.
            fun canonical(item: TodoItem) = item.copy(due = item.due?.let { DueDate.parse(it.encode()) })
            val journal = Drafts(next.drafts.waiting.map(::canonical), next.drafts.orphaned.map(::canonical))
            replacement = Replacement(doc.heads.toSet(), next.pending, journal)
            return retryCheckpoint()
        }
        if (doc !== current) current?.free()
        current = doc
        state = next
    }

    override fun close() {
        current?.free()
        current = null
    }
}

private inline fun <T> decodeCheckpoint(decode: () -> T): T = try {
    decode()
} catch (failure: Exception) {
    // Automerge's native decoder reports malformed bytes with a package-private exception.
    when (failure) {
        is EOFException, is UTFDataFormatException, is IllegalArgumentException, is DateTimeException,
        is ClassCastException, is NoSuchElementException, is IndexOutOfBoundsException -> Unit
        else -> if (failure.javaClass.name != "org.automerge.AutomergeException") throw failure
    }
    throw InvalidCheckpointException(failure)
}

private fun DataOutputStream.items(values: List<TodoItem>) {
    writeInt(values.size)
    values.forEach { item ->
        writeUTF(item.id)
        writeUTF(item.listId)
        listOf(item.title, item.notes).forEach { value ->
            val bytes = value.encodeToByteArray()
            writeInt(bytes.size)
            write(bytes)
        }
        writeBoolean(item.completed)
        writeUTF(item.due?.encode().orEmpty())
        writeInt(item.priority.ordinal)
    }
}

// This input is a buffered regular file. Reject impossible counts before allocating from them.
private fun DataInputStream.sizeField() = readInt().also { require(it in 0..available()) }

private fun DataInputStream.items() = List(sizeField()) {
    fun text() = ByteArray(sizeField()).also { readFully(it) }.decodeToString()
    TodoItem(readUTF(), readUTF(), text(), text(), readBoolean(),
        readUTF().takeIf { it.isNotEmpty() }?.let(DueDate::parse), Priority.entries[readInt()])
}
