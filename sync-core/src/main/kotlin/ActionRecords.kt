package me.haroldmartin.todos.sync

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32

private const val ACTION = 1
private const val RETIRED = 2
private const val UNDO = 3
private const val CONFIRMED = 4
private const val MAX_RECORD = 65_536
private const val FRAME_V2 = -2 // Old records start with a positive length.
private const val UNDO_FRAME = -3 // A torn cancellation must never look like an ordinary failed append.
internal const val COMMIT = 0x454e4421
private const val HEADER = 16
internal const val COMMIT_BYTES = 4

// A completion after a swipe cancels that swipe as part of the same record. This
// also honors the last recorded intent when reading an older, blocked queue.
internal fun MutableMap<String, PendingAction>.accept(action: PendingAction) {
    if (action.change != Change.DELETE) {
        values.removeAll { it.todo == action.todo && it.change == Change.DELETE }
    }
    put(action.id, action)
}

private fun checksum(payload: ByteArray) = CRC32().apply { update(payload) }.value.toInt()

private fun frame(tag: Int = FRAME_V2, write: (DataOutputStream) -> Unit): ByteArray {
    val payload = ByteArrayOutputStream().also { write(DataOutputStream(it)) }.toByteArray()
    require(payload.size <= MAX_RECORD)
    return ByteBuffer.allocate(HEADER + payload.size + COMMIT_BYTES)
        .putInt(tag).putInt(payload.size).putInt(payload.size.inv()).putInt(checksum(payload))
        .put(payload).putInt(COMMIT).array()
}

internal fun PendingAction.frame() = frame {
    it.writeInt(ACTION)
    listOf(id, document, pairing, todo, change.name).forEach(it::writeUTF)
    it.writeBoolean(deadline != null)
    deadline?.let(it::writeLong)
}

internal fun retirement(id: String) = frame { it.writeInt(RETIRED); it.writeUTF(id) }

internal fun PendingAction.undoFrame() = frame(UNDO_FRAME) {
    it.writeInt(UNDO)
    listOf(id, document, pairing, todo).forEach(it::writeUTF)
}

internal fun confirmation(document: String, pairing: String) = frame {
    it.writeInt(CONFIRMED)
    it.writeUTF(document)
    it.writeUTF(pairing)
}

/** Read the whole history before allowing any destructive action, including truncation. */
internal class ActionRecords(private val document: String?, private val pairing: String) {
    val waiting = linkedMapOf<String, PendingAction>()
    private val ownerDocuments = mutableSetOf<String>()
    val recoveryDocument get() = if (damaged) null else ownerDocuments.singleOrNull()?.takeIf { it.isNotEmpty() }
    var end = 0L
    var damaged = false
        private set
    var hasProof = false
    var proofPrefix = 0L
    var missingUndoCommit = false
        private set

    fun read(file: Path) {
        val length = Files.size(file)
        DataInputStream(Files.newInputStream(file).buffered()).use { input ->
            while (end < length) {
                val left = length - end
                if (left < 4) return corrupt()
                val first = input.readInt()
                val undo = first == UNDO_FRAME
                val modern = first == FRAME_V2 || undo
                if (left < (if (modern) HEADER else 8)) return corrupt()
                val size = if (modern) input.readInt() else first
                if (size !in 1..MAX_RECORD || (modern && input.readInt() != size.inv())) return corrupt()
                val sum = input.readInt()
                val width = size + if (modern) HEADER + COMMIT_BYTES else 8
                if (width > left && (!undo || width - left > COMMIT_BYTES)) {
                    // A legacy length is unprotected. An incomplete Undo might
                    // cancel any swipe. Neither is safe to ignore.
                    if (!modern || undo) corrupt()
                    return
                }
                val payload = ByteArray(size).also(input::readFully)
                val missing = width > left
                val committed = !modern || missing || input.readInt() == COMMIT
                val start = end
                end += width
                if (!committed) corrupt()
                if (checksum(payload) != sum) {
                    corrupt()
                    continue
                }
                // A damaged marker requires review, but a checked Undo still
                // identifies the swipe to exclude from the choices.
                if (!committed && !undo) continue
                try {
                    decode(DataInputStream(ByteArrayInputStream(payload)), undo, modern, start)
                    // Only an intact, checked Undo body can reach here without a
                    // commit. Seal it before allowing any subsequent append.
                    missingUndoCommit = missing
                } catch (_: IllegalArgumentException) {
                    corrupt()
                } catch (_: IOException) {
                    corrupt()
                }
            }
        }
    }

    private fun corrupt() { damaged = true }

    private fun decode(fields: DataInputStream, undo: Boolean, modern: Boolean, start: Long) = with(fields) {
        val kind = readInt()
        val id = readUTF()
        require(id.isNotEmpty() && (kind == UNDO) == undo)
        when (kind) {
            RETIRED -> {
                require(available() == 0)
                waiting.remove(id)
            }
            UNDO -> {
                val doc = readUTF()
                val owner = readUTF()
                val todo = readUTF()
                require(available() == 0 && todo.isNotEmpty())
                if (doc == document && owner == pairing) {
                    val swipe = waiting[id]
                    require(swipe == null || (swipe.todo == todo && swipe.change == Change.DELETE))
                    waiting.remove(id)
                }
            }
            CONFIRMED -> {
                val owner = readUTF()
                require(modern && available() == 0 && owner.isNotEmpty())
                if (owner == pairing) ownerDocuments.add(id)
                if (id == document && owner == pairing) {
                    hasProof = true
                    if (start == 0L) proofPrefix = end
                }
            }
            ACTION -> {
                val action = PendingAction(
                    id, readUTF(), readUTF(), readUTF(), Change.valueOf(readUTF()),
                    when (readUnsignedByte()) {
                        0 -> null
                        1 -> readLong()
                        else -> throw IOException("Invalid action deadline")
                    },
                )
                require(available() == 0 && action.todo.isNotEmpty())
                require((action.change == Change.DELETE) == (action.deadline != null))
                if (action.pairing == pairing) ownerDocuments.add(action.document)
                if (action.document == document && action.pairing == pairing) waiting.accept(action)
            }
            else -> throw IOException("Unknown journal record")
        }
        Unit
    }
}
