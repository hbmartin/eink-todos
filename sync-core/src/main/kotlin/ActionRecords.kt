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
private const val MAX_RECORD = 65_536
private const val FRAME_V2 = -2 // Old records start with a positive length.
private const val COMMIT = 0x454e4421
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

private fun frame(write: (DataOutputStream) -> Unit): ByteArray {
    val payload = ByteArrayOutputStream().also { write(DataOutputStream(it)) }.toByteArray()
    require(payload.size <= MAX_RECORD)
    return ByteBuffer.allocate(HEADER + payload.size + COMMIT_BYTES)
        .putInt(FRAME_V2).putInt(payload.size).putInt(payload.size.inv()).putInt(checksum(payload))
        .put(payload).putInt(COMMIT).array()
}

internal fun PendingAction.frame() = frame {
    it.writeInt(ACTION)
    listOf(id, document, pairing, todo, change.name).forEach(it::writeUTF)
    it.writeBoolean(deadline != null)
    deadline?.let(it::writeLong)
}

internal fun retirement(id: String) = frame { it.writeInt(RETIRED); it.writeUTF(id) }

/** Read the whole history before allowing any destructive action, including truncation. */
internal class ActionRecords(private val document: String, private val pairing: String) {
    val waiting = linkedMapOf<String, PendingAction>()
    var end = 0L
    var damaged = false
        private set

    fun read(file: Path) {
        val length = Files.size(file)
        DataInputStream(Files.newInputStream(file).buffered()).use { input ->
            while (end < length) {
                val left = length - end
                if (left < 4) return corrupt()
                val first = input.readInt()
                val modern = first == FRAME_V2
                if (left < (if (modern) HEADER else 8)) return corrupt()
                val size = if (modern) input.readInt() else first
                if (size !in 1..MAX_RECORD || (modern && input.readInt() != size.inv())) return corrupt()
                val sum = input.readInt()
                val width = size + if (modern) HEADER + COMMIT_BYTES else 8
                if (width > left) {
                    // Only the new format protects its length. Never assume that a
                    // damaged legacy length means there was no later Undo.
                    if (!modern) corrupt()
                    return
                }
                val payload = ByteArray(size).also(input::readFully)
                val committed = !modern || input.readInt() == COMMIT
                end += width
                if (!committed || checksum(payload) != sum) {
                    // The next boundary may still hold a valid cancellation. No
                    // recovered actions can run without a person's approval.
                    corrupt()
                    continue
                }
                try {
                    decode(DataInputStream(ByteArrayInputStream(payload)))
                } catch (_: IllegalArgumentException) {
                    corrupt()
                } catch (_: IOException) {
                    corrupt()
                }
            }
        }
    }

    private fun corrupt() { damaged = true }

    private fun decode(fields: DataInputStream) = with(fields) {
        val kind = readInt()
        val id = readUTF()
        require(id.isNotEmpty())
        if (kind == RETIRED) {
            require(available() == 0)
            waiting.remove(id)
        } else {
            require(kind == ACTION)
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
            if (action.document == document && action.pairing == pairing) waiting.accept(action)
        }
        Unit
    }
}
