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

    // A damaged selector can hide a newer checkpoint than either of the
    // remaining paths. Keep both selectors intact until recovery has saved data.
    private val recovery = original.resolveSibling("local.recovery")
    private class UnreadableSelector(cause: IOException) : IOException(cause)
    private data class Choice(val active: Path?, val pending: Path?, val request: Path)

    private fun read(file: Path): Path? {
        if (Files.notExists(file)) return null
        return try {
            DataInputStream(Files.newInputStream(file)).use { input ->
                val id = UUID(input.readLong(), input.readLong())
                if (input.read() != -1) throw IOException("Unexpected selector length")
                copyPath(id)
            }
        } catch (failure: IOException) {
            throw UnreadableSelector(failure)
        }
    }

    private fun hasCheckpoint(path: Path?): Boolean {
        if (path == null || Files.notExists(path)) return false
        // An indeterminate stat must never send us back to a stale document.
        check(Files.exists(path))
        return true
    }

    private fun selected(restoring: Path?): Choice {
        val pending = read(download)
        if (hasCheckpoint(pending)) {
            promote(download)
            return Choice(pending, restoring, if (restoring == null) download else recovery)
        }
        val active = read(selection)
        // Absence is normal for a first install. While repairing a selector,
        // absence cannot identify the original as the latest checkpoint.
        if (restoring != null) return Choice(active, restoring, recovery)
        return Choice(active ?: original, pending, download)
    }

    // Keep the recovery request in place until neither old pointer can
    // reappear after a restart. Only move metadata, never a checkpoint.
    private fun retireSelectors() {
        for (file in listOf(download, selection)) {
            if (!Files.notExists(file)) {
                val backup = file.resolveSibling(file.fileName.toString() + ".unreadable-" + UUID.randomUUID())
                Files.move(file, backup, StandardCopyOption.ATOMIC_MOVE)
            }
        }
        syncDirectory(selection.parent)
    }

    private fun promote(request: Path) {
        if (request == recovery) retireSelectors()
        Files.move(request, selection, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        syncDirectory(selection.parent)
    }

    private fun resolve(allowDownload: Boolean): Choice {
        var restoring: Path? = null
        return try {
            restoring = read(recovery)
            if (hasCheckpoint(restoring)) {
                promote(recovery)
                Choice(restoring, null, download)
            } else {
                selected(restoring)
            }
        } catch (failure: UnreadableSelector) {
            if (!allowDownload && restoring == null) throw failure
            Choice(null, restoring, recovery)
        }
    }

    fun current(): Path = checkNotNull(resolve(false).active)

    fun open(allowDownload: Boolean, open: (Path) -> Replica): Replica {
        val choice = resolve(allowDownload)
        val active = choice.active ?: return separateCopy(choice, open)
        val local = try {
            open(active)
        } catch (failure: IOException) {
            if (failure is InvalidCheckpointException || (!allowDownload && choice.pending == null)) throw failure
            return separateCopy(choice, open)
        }
        if (choice.pending != null) cancelDownload(choice.request, local)
        return local
    }

    private fun cancelDownload(request: Path, local: Replica) {
        try {
            Files.delete(request)
            syncDirectory(request.parent)
        } catch (failure: Throwable) {
            local.close()
            throw failure
        }
    }

    private fun separateCopy(choice: Choice, open: (Path) -> Replica): Replica {
        val id = UUID.randomUUID()
        val path = choice.pending ?: copyPath(id)
        check(Files.notExists(path))
        val fresh = open(path)
        try {
            check(!fresh.state.initialized)
            // Opening an empty replica requires almost no resources. Recheck the
            // real file independently, including when the Mac eventually replies.
            fun retry(): Replica? {
                val active = choice.active ?: try {
                    resolve(false).active
                } catch (_: UnreadableSelector) {
                    null
                }
                return try {
                    active?.let(open)
                } catch (failure: IOException) {
                    if (failure is InvalidCheckpointException) throw failure
                    null
                }
            }
            retry()?.let { recovered ->
                fresh.close()
                if (choice.pending != null) cancelDownload(choice.request, recovered)
                return recovered
            }
            fresh.retryOriginal = ::retry
            if (choice.pending == null) prepareDownload(id, choice.request)
            return fresh
        } catch (failure: Throwable) {
            fresh.close()
            throw failure
        }
    }

    private fun prepareDownload(id: UUID, request: Path) {
        // Checkpoint can fail *after* its rename. Only publish the request once
        // that barrier succeeds. Losing the request before the first checkpoint
        // merely asks for consent again. Saving that checkpoint syncs both names.
        val staged = original.resolveSibling("local.staged")
        Checkpoint(staged, syncDirectory).write { out ->
            out.writeLong(id.mostSignificantBits)
            out.writeLong(id.leastSignificantBits)
        }
        // If the recovery request itself was damaged, replacing it must not
        // expose an older selector as a successful retry on the next start.
        if (request == recovery && !Files.notExists(recovery)) retireSelectors()
        Files.move(staged, request, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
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
