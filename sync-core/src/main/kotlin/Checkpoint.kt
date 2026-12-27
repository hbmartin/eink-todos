package me.haroldmartin.todos.sync

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * An explicit fresh download can use a different file without moving the old one.
 * The choice belongs to the document and survives an unpair and a process restart.
 */
class ReplicaLocation(private val original: Path) {
    private val selection = original.resolveSibling("local.current")

    fun current(): Path {
        if (Files.notExists(selection)) return original
        val id = DataInputStream(Files.newInputStream(selection)).use { input ->
            UUID(input.readLong(), input.readLong()).also { check(input.read() == -1) }
        }
        return copyPath(id)
    }

    fun separateCopy(open: (Path) -> Replica): Replica {
        val id = UUID.randomUUID()
        val path = copyPath(id)
        check(Files.notExists(path))
        val fresh = open(path)
        try {
            check(!fresh.state.initialized)
            Checkpoint(selection).write { out ->
                out.writeLong(id.mostSignificantBits)
                out.writeLong(id.leastSignificantBits)
            }
            return fresh
        } catch (failure: Throwable) {
            fresh.close()
            throw failure
        }
    }

    private fun copyPath(id: UUID) = original.resolveSibling("local.copy-$id")
}

// File fsync protects the bytes. The directory fsync protects the new name.
// The first write also has to persist the document directory, even when Repo
// created it immediately before this checkpoint.
internal class Checkpoint(
    private val file: Path,
    private val syncDirectory: (Path) -> Unit = { FileChannel.open(it).use { channel -> channel.force(true) } },
) {
    private val directory = file.toAbsolutePath().parent
    private var uncertain = false

    fun confirm() = syncDirectory(directory)

    fun confirmReplacement(reopen: () -> Unit) {
        check(uncertain)
        syncDirectory(directory)
        reopen()
        uncertain = false
    }

    val needsRecovery get() = uncertain

    fun write(prefix: String = "state", encode: (DataOutputStream) -> Unit) {
        check(!uncertain) { "Reopen the document after a failed directory sync" }
        if (!Files.exists(file)) {
            Files.createDirectories(directory)
            directory.parent?.let(syncDirectory)
        }
        val tmp = Files.createTempFile(directory, prefix, ".tmp")
        try {
            FileOutputStream(tmp.toFile()).use { stream ->
                val out = DataOutputStream(stream.buffered())
                encode(out)
                out.flush()
                stream.fd.sync()
            }
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            // A failed flush after rename leaves the new file visible. Never
            // overwrite it from an older in-memory branch in this process.
            uncertain = true
            confirmReplacement { }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}
