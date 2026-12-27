package me.haroldmartin.todos.sync

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

private fun syncDirectory(path: Path) = FileChannel.open(path).use { it.force(true) }

/** A download is provisional until it has a checkpoint of its own. */
class ReplicaLocation(
    private val original: Path,
    private val syncDirectory: (Path) -> Unit = ::syncDirectory,
) {
    private val selection = original.resolveSibling("local.current")
    private val download = original.resolveSibling("local.download")

    private fun read(file: Path): Path? {
        if (Files.notExists(file)) return null
        val id = DataInputStream(Files.newInputStream(file)).use { input ->
            UUID(input.readLong(), input.readLong()).also { check(input.read() == -1) }
        }
        return copyPath(id)
    }

    fun current(): Path {
        val candidate = read(download)
        if (candidate != null && !Files.notExists(candidate)) {
            // A completed download wins, including edits saved before process death.
            // An indeterminate stat must never send us back to a stale document.
            check(Files.exists(candidate))
            Files.move(download, selection, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            syncDirectory(selection.parent)
            return candidate
        }
        return read(selection) ?: original
    }

    fun open(allowDownload: Boolean, open: (Path) -> Replica): Replica {
        val active = current()
        val pending = read(download)
        val local = try {
            open(active)
        } catch (failure: IOException) {
            if (failure is InvalidCheckpointException || (!allowDownload && pending == null)) throw failure
            return separateCopy(active, pending, open)
        }
        if (pending != null) cancelDownload(local)
        return local
    }

    private fun cancelDownload(local: Replica) {
        try {
            Files.delete(download)
            syncDirectory(download.parent)
        } catch (failure: Throwable) {
            local.close()
            throw failure
        }
    }

    private fun separateCopy(active: Path, pending: Path?, open: (Path) -> Replica): Replica {
        val id = UUID.randomUUID()
        val path = pending ?: copyPath(id)
        check(Files.notExists(path))
        val fresh = open(path)
        try {
            check(!fresh.state.initialized)
            // Opening an empty replica requires almost no resources. Recheck the
            // real file independently, including when the Mac eventually replies.
            fun retry(): Replica? = try {
                open(active)
            } catch (failure: IOException) {
                if (failure is InvalidCheckpointException) throw failure
                null
            }
            retry()?.let { recovered ->
                fresh.close()
                if (pending != null) cancelDownload(recovered)
                return recovered
            }
            fresh.retryOriginal = ::retry
            if (pending == null) prepareDownload(id)
            return fresh
        } catch (failure: Throwable) {
            fresh.close()
            throw failure
        }
    }

    private fun prepareDownload(id: UUID) {
        // Checkpoint can fail *after* its rename. Only publish the request once
        // that barrier succeeds. Losing the request before the first checkpoint
        // merely asks for consent again. Saving that checkpoint syncs both names.
        val staged = original.resolveSibling("local.staged")
        Checkpoint(staged, syncDirectory).write { out ->
            out.writeLong(id.mostSignificantBits)
            out.writeLong(id.leastSignificantBits)
        }
        Files.move(staged, download, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun copyPath(id: UUID) = original.resolveSibling("local.copy-$id")
}

// File fsync protects the bytes. The directory fsync protects the new name.
// The first write also has to persist the document directory, even when Repo
// created it immediately before this checkpoint.
internal class Checkpoint(
    private val file: Path,
    private val syncDirectory: (Path) -> Unit = ::syncDirectory,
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
