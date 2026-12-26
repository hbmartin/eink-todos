package me.haroldmartin.todos.sync

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import java.util.zip.CRC32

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

private const val ACTION = 1
private const val RETIRED = 2
private const val MAX_RECORD = 65_536

// Actions for one document and pairing. The app has to accept them while the checkpoint waits for a
// directory sync, so append to one existing file and flush it in place instead of replacing it.
// Call on the same serial executor as Replica.
class ActionJournal(
    private val file: Path,
    private val document: String,
    private val pairing: String,
    private val flush: (FileChannel) -> Unit = { it.force(true) },
) {
    private val waiting = linkedMapOf<String, PendingAction>()
    private var end = 0L

    // A new file needs one directory sync before its records can survive a power loss.
    private var isLinked = Files.exists(file)
    val actions get() = waiting.values.toList()

    init {
        // Create the file while storage works. If that fails, record() tries again.
        if (isLinked) load() else try {
            append(byteArrayOf())
        } catch (_: IOException) {
            // The journal is still empty.
        }
        if (waiting.isEmpty()) reset()
    }

    private fun load() {
        DataInputStream(Files.newInputStream(file).buffered()).use { input ->
            while (true) {
                // An incomplete record was never accepted. The next one replaces it.
                val payload = input.record() ?: break
                end += Int.SIZE_BYTES * 2 + payload.size
                DataInputStream(ByteArrayInputStream(payload)).use { fields ->
                    if (fields.readInt() == RETIRED) {
                        waiting.remove(fields.readUTF())
                    } else {
                        val action = fields.action()
                        if (action.document == document && action.pairing == pairing) waiting[action.id] = action
                    }
                }
            }
        }
    }

    /** Accept a change. After an IOException nothing is recorded. A repeated request returns the first one. */
    fun record(todo: String, change: Change, deadline: Long? = null): PendingAction {
        val isDeletion = change == Change.DELETE
        val latest = waiting.values.lastOrNull { it.todo == todo && (it.change == Change.DELETE) == isDeletion }
        if (latest?.change == change) return latest
        val action = PendingAction(UUID.randomUUID().toString(), document, pairing, todo, change, deadline)
        append(encode { it.writeInt(ACTION); it.action(action) })
        waiting[action.id] = action
        return action
    }

    /** Forget an action after Undo or once its change is saved. After an IOException it stays accepted. */
    fun retire(id: String) {
        if (id !in waiting) return
        append(encode { it.writeInt(RETIRED); it.writeUTF(id) })
        waiting.remove(id)
        if (waiting.isEmpty()) reset()
    }

    /** The deletions whose Undo time ended while no process was timing them. */
    fun expired(now: Long): Set<String> =
        actions.filter { it.deadline != null && it.deadline <= now }.map { it.id }.toSet()

    /**
     * Apply each action whose Undo time is over, in the order received. Retire it only after the
     * replica has saved it, so a failure at any point keeps the action for the next attempt.
     *
     * The caller names the [expired] deletions. The clock can change while a process times them, so
     * one deadline says nothing about another.
     */
    fun replay(replica: Replica, expired: Set<String>) {
        val due = actions.filter { it.deadline == null || it.id in expired }
        if (due.isEmpty() || !replica.state.initialized) return
        // An action can already be in the visible checkpoint. Make that durable before retiring it.
        replica.confirm()
        for (action in due) {
            replica.apply(action)
            retire(action.id)
        }
    }

    /** Unpairing forgets every action. A new pairing also has a new ID, in case this write fails. */
    fun clear() {
        waiting.clear()
        reset()
    }

    // No accepted action is left, so it does not matter which version of the file survives a crash.
    private fun reset() {
        if (end == 0L) return
        try {
            FileChannel.open(file, WRITE).use {
                it.truncate(0)
                end = 0
                flush(it)
            }
        } catch (_: IOException) {
            // The next record goes after the retired ones.
        }
    }

    private fun append(record: ByteArray) {
        val directory = file.toAbsolutePath().parent
        if (!isLinked) Files.createDirectories(directory)
        FileChannel.open(file, CREATE, WRITE).use { channel ->
            try {
                channel.truncate(end)
                val buffer = ByteBuffer.wrap(record)
                while (buffer.hasRemaining()) channel.write(buffer, end + buffer.position())
                flush(channel)
                if (!isLinked) FileChannel.open(directory, READ).use(flush)
                isLinked = true
            } catch (failure: IOException) {
                // The caller reports this change as rejected, so a restart must not find it.
                try {
                    channel.truncate(end)
                } catch (error: IOException) {
                    failure.addSuppressed(error)
                }
                throw failure
            }
        }
        end += record.size
    }
}

private fun encode(write: (DataOutputStream) -> Unit): ByteArray {
    val payload = ByteArrayOutputStream().also { write(DataOutputStream(it)) }.toByteArray()
    val sum = CRC32().apply { update(payload) }.value.toInt()
    return ByteBuffer.allocate(Int.SIZE_BYTES * 2 + payload.size).putInt(payload.size).putInt(sum).put(payload).array()
}

private fun DataInputStream.record(): ByteArray? = try {
    val size = readInt()
    val sum = readInt()
    if (size !in 1..MAX_RECORD) null
    else ByteArray(size).also { readFully(it) }.takeIf { CRC32().apply { update(it) }.value.toInt() == sum }
} catch (_: EOFException) {
    null
}

private fun DataOutputStream.action(action: PendingAction) {
    listOf(action.id, action.document, action.pairing, action.todo, action.change.name).forEach(::writeUTF)
    writeBoolean(action.deadline != null)
    action.deadline?.let(::writeLong)
}

private fun DataInputStream.action() = PendingAction(
    readUTF(), readUTF(), readUTF(), readUTF(), Change.valueOf(readUTF()), if (readBoolean()) readLong() else null,
)
