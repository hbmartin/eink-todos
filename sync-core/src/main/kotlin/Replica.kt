package me.haroldmartin.todos.sync

import org.automerge.Document
import org.automerge.ObjectId
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

data class LocalState(
    val snapshot: Snapshot = Snapshot(),
    val drafts: Drafts = Drafts(emptyList(), emptyList()),
    val pending: Int = 0,
    val initialized: Boolean = false,
)

// Repo's storage queue is asynchronous. Commit a checkpoint with the local action
// count and draft journal before acknowledging a write to any Android surface.
// Call on one serial executor, including merge and close.
class Replica(private val file: Path) : AutoCloseable {
    private var current: Document? = null
    var state = LocalState()
        private set

    init {
        if (Files.exists(file)) {
            DataInputStream(Files.newInputStream(file).buffered()).use { input ->
                require(input.readInt() == 1)
                val count = input.readInt()
                val drafts = Drafts(input.items(), input.items())
                val doc = Document.load(input.readBytes())
                state = LocalState(doc.snapshot(), drafts, count, true)
                current = doc
            }
        }
    }

    fun edit(item: TodoItem): EditSession {
        val isDraft = state.drafts.orphaned.any { it.id == item.id }
        val existing = state.snapshot.items.firstOrNull { it.id == item.id }
        return if (isDraft || item.id.isEmpty()) EditSession(item, null)
        else EditSession(requireNotNull(existing), checkNotNull(current))
    }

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

    fun delete(id: String) = change { doc ->
        doc.applyCommand(listOf("delete", id))
        state.drafts.copy(waiting = state.drafts.waiting.filterNot { it.id == id })
    }

    private fun change(block: (Document) -> Drafts) {
        val branch = checkNotNull(current).fork()
        try {
            val drafts = block(branch)
            if (!branch.heads.contentEquals(current!!.heads)) commit(branch, drafts, state.pending + 1)
        } finally {
            if (branch !== current) branch.free()
        }
    }

    // Called within DocHandle.withDocument. Never retain the borrowed handle.
    fun merge(remote: Document, status: SyncStatus): Boolean {
        val local = current
        val changed = local == null || !local.heads.contentEquals(remote.heads)
        if (changed && local != null) {
            remote.merge(local)
            // A concurrent add can outlive its parent. Only remove our journaled
            // unacknowledged rows, inside the same serialized handle operation.
            val snapshot = remote.snapshot()
            val recovery = state.drafts.reconcile(snapshot, false).orphaned
            if (snapshot.invalidRows == 0) {
                recovery.filter { draft -> snapshot.items.any { it.id == draft.id } }.forEach {
                    remote.applyCommand(listOf("delete", it.id))
                }
            }
        }
        val synced = status.synced(remote.heads)
        if (changed || (synced && state.pending > 0)) {
            val branch = remote.fork()
            try {
                commit(branch, state.drafts, if (synced) 0 else state.pending, synced)
            } finally {
                if (branch !== current) branch.free()
            }
        }
        return synced
    }

    private fun commit(doc: Document, drafts: Drafts, pending: Int, confirmed: Boolean = false) {
        val snapshot = doc.snapshot()
        val next = LocalState(snapshot, drafts.reconcile(snapshot, confirmed), pending, true)
        Files.createDirectories(file.parent)
        val tmp = Files.createTempFile(file.parent, "state", ".tmp")
        try {
            FileOutputStream(tmp.toFile()).use { stream ->
                val output = DataOutputStream(stream.buffered())
                output.writeInt(1)
                output.writeInt(pending)
                output.items(next.drafts.waiting)
                output.items(next.drafts.orphaned)
                output.write(doc.save())
                output.flush()
                stream.fd.sync()
            }
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
        current?.free()
        current = doc
        state = next
    }

    override fun close() {
        current?.free()
        current = null
    }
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

private fun DataInputStream.items() = List(readInt()) {
    fun text() = ByteArray(readInt()).also { readFully(it) }.decodeToString()
    TodoItem(readUTF(), readUTF(), text(), text(), readBoolean(),
        readUTF().takeIf { it.isNotEmpty() }?.let(DueDate::parse), Priority.entries[readInt()])
}
