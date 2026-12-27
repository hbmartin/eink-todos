package me.haroldmartin.todos.sync

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.CancellationException

private fun syncDirectory(path: Path) = FileChannel.open(path).use { it.force(true) }

private const val SELECTOR_SIZE = 16L
private val cancelled = "cancelled".encodeToByteArray()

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
    private class UnreadableSelector(val file: Path, cause: IOException) : IOException(cause)
    private data class Choice(
        val active: Path?,
        val pending: Path?,
        val request: Path,
        val unreadableRecovery: Boolean = false,
    )

    // If local.recovery itself cannot be read it may still name a finished
    // copy. A separate request must leave that pointer available for retry.
    // Ordinary startup only needs access to known names, not a directory listing.
    private val repairs = original.resolveSibling("local.repairs")
    private val repairPrefix = "local.repair-"

    private fun repairRequest(): Path? {
        if (Files.notExists(repairs)) return null
        val request = Files.newDirectoryStream(repairs, "$repairPrefix*").use { entries ->
            val paths = entries.iterator()
            if (!paths.hasNext()) return@use null
            paths.next().also { check(!paths.hasNext()) }
        } ?: return null
        val target = repairTarget(request)
        if (hasCheckpoint(target)) return request
        // The filename identifies the only possible checkpoint. With no
        // checkpoint, a torn consent record must never authorize a download.
        return try {
            val saved = read(request) ?: return null
            if (saved != target) throw UnreadableSelector(request, IOException("Repair ID mismatch"))
            request
        } catch (_: UnreadableSelector) {
            archiveSelector(request)
            null
        }
    }

    private fun repairId(request: Path) = UUID.fromString(request.fileName.toString().removePrefix(repairPrefix))
    private fun repairTarget(request: Path): Path = copyPath(repairId(request))

    private fun read(file: Path): Path? {
        if (Files.notExists(file)) return null
        val result = try {
            DataInputStream(Files.newInputStream(file)).use { input ->
                val id = UUID(input.readLong(), input.readLong())
                val first = input.read()
                if (first == -1) return@use copyPath(id)
                // A partial cancellation must never count as consent.
                val tail = ByteArray(cancelled.size)
                tail[0] = first.toByte()
                input.readFully(tail, 1, tail.size - 1)
                if (file == selection || !tail.contentEquals(cancelled) || input.read() != -1) {
                    throw IOException("Unexpected selector length")
                }
                null
            }
        } catch (failure: IOException) {
            throw UnreadableSelector(file, failure)
        }
        if (result == null) bestEffort { Files.deleteIfExists(file) }
        return result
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
        // A readable download that has no checkpoint never replaced its
        // original. Without either selector we cannot infer that during repair.
        if (restoring != null) return Choice(active ?: pending?.let { original }, restoring, recovery)
        return Choice(active ?: original, pending, download)
    }

    private fun archiveSelector(file: Path) {
        val name = file.fileName.toString().substringBefore('-')
        val backup = file.resolveSibling("$name.unreadable-" + UUID.randomUUID())
        Files.move(file, backup, StandardCopyOption.ATOMIC_MOVE)
    }

    // Keep the recovery request in place until no old pointer can
    // reappear after a restart. Only move metadata, never a checkpoint.
    private fun retireSelectors(request: Path) {
        for (file in listOf(download, selection, recovery)) {
            if (file != request && !Files.notExists(file)) archiveSelector(file)
        }
        syncDirectory(selection.parent)
    }

    private fun promote(request: Path) {
        if (request != download) retireSelectors(request)
        if (request == download || request == recovery) {
            Files.move(request, selection, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } else {
            // A finished repair remains identifiable even if its marker's
            // contents became unreadable. Publish its ID before removing it.
            writeId(selection, repairId(request))
            Files.delete(request)
        }
        syncDirectory(request.parent)
    }

    private fun resolve(allowDownload: Boolean): Choice {
        val repair = repairRequest()
        val target = repair?.let(::repairTarget)
        if (repair != null && hasCheckpoint(target)) {
            promote(repair)
            return Choice(target, null, download)
        }
        var restoring: Path? = null
        return try {
            restoring = read(recovery)
            val prior = if (hasCheckpoint(restoring)) {
                promote(recovery)
                Choice(restoring, null, download)
            } else {
                selected(restoring)
            }
            if (repair == null) prior else Choice(prior.active, target, repair)
        } catch (failure: UnreadableSelector) {
            if (!allowDownload && restoring == null && repair == null) throw failure
            Choice(null, target ?: restoring, repair ?: recovery, failure.file == recovery)
        }
    }

    fun current(): Path = checkNotNull(resolve(false).active)

    // Only a failure opening the old checkpoint can be bypassed, and only
    // with download consent. A decode failure requires a separate restore.
    private fun tryOriginal(file: Path, open: (Path) -> Replica): Replica? = try {
        open(file)
    } catch (failure: Exception) {
        when (failure) {
            is InvalidCheckpointException, is InterruptedException, is InterruptedIOException,
            is CancellationException -> throw failure
            else -> null
        }
    } catch (_: OutOfMemoryError) {
        // An oversized document can fail to load even when a new copy fits.
        null
    }

    fun open(allowDownload: Boolean, open: (Path) -> Replica): Replica {
        val choice = resolve(allowDownload)
        val active = choice.active ?: return separateCopy(choice, open)
        if (!allowDownload && choice.pending == null) return open(active)
        val local = tryOriginal(active, open) ?: return separateCopy(choice, open)
        return preferOriginal(choice, local)
    }

    // Confirmation applies only to a checkpoint that still fails to decode.
    // Retire any earlier download durably before archiving the damaged file.
    fun restore(open: (Path) -> Replica): Replica {
        val choice = resolve(false)
        val active = checkNotNull(mergeSource(choice))
        val local = try {
            open(active)
        } catch (_: InvalidCheckpointException) {
            cancelDownloads(choice)
            val backup = active.resolveSibling("local.unreadable-" + UUID.randomUUID())
            Files.move(active, backup, StandardCopyOption.ATOMIC_MOVE)
            syncDirectory(active.parent)
            return open(active)
        }
        return preferOriginal(choice, local)
    }

    private fun cancelDownloads(choice: Choice) {
        // An unknown pointer must be preserved even when the user explicitly
        // restores an earlier copy. All other completed requests were promoted.
        if (choice.unreadableRecovery && !Files.notExists(recovery)) archiveSelector(recovery)
        repairRequest()?.let { Files.deleteIfExists(it) }
        if (!Files.notExists(repairs)) syncDirectory(repairs)
        Files.deleteIfExists(download)
        if (!choice.unreadableRecovery) Files.deleteIfExists(recovery)
        syncDirectory(selection.parent)
    }

    private fun preferOriginal(choice: Choice, local: Replica): Replica {
        if (choice.pending == null) return local
        // Keep the recovered document readable even on read-only storage.
        // All writes, including action replay and sync, share this barrier.
        val cancel = { cancelDownloads(choice) }
        local.beforeNextSave = cancel
        if (bestEffort(cancel)) {
            local.beforeNextSave = null
        } else {
            // A read-only directory can still contain writable request files.
            // Revoke their consent in place even if no further edit is made.
            bestEffort { revoke(choice.request) }
            if (choice.request != download) bestEffort { revoke(download) }
            if (choice.request != recovery && !choice.unreadableRecovery) bestEffort { revoke(recovery) }
        }
        return local
    }

    private fun revoke(request: Path) {
        if (Files.notExists(request)) return
        FileChannel.open(request, StandardOpenOption.WRITE).use { channel ->
            if (channel.size() != SELECTOR_SIZE) return
            channel.position(SELECTOR_SIZE)
            val bytes = ByteBuffer.wrap(cancelled)
            while (bytes.hasRemaining()) channel.write(bytes)
            channel.force(true)
        }
    }

    private inline fun bestEffort(action: () -> Unit): Boolean = try {
        action()
        true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun mergeSource(current: Choice): Path? {
        if (!current.unreadableRecovery) return current.active
        // Only at the first snapshot, after giving the recovery pointer
        // another chance, use a positively identified earlier copy.
        return selected(checkNotNull(current.pending)).active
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
            fun retry(merging: Boolean = false): Replica? {
                val active = choice.active ?: try {
                    val current = resolve(false)
                    if (merging) mergeSource(current) else current.active
                } catch (_: UnreadableSelector) {
                    null
                }
                return active?.let { tryOriginal(it, open) }
            }
            retry()?.let { recovered ->
                fresh.close()
                return preferOriginal(choice, recovered)
            }
            val request = if (choice.pending == null && choice.unreadableRecovery) {
                repairs.resolve("$repairPrefix$id")
            } else {
                choice.request
            }
            fresh.retryOriginal = {
                // The first checkpoint syncs the document directory. Persist
                // a marker in the repairs subdirectory separately, before it.
                if (request.parent == repairs) syncDirectory(repairs)
                retry(true) ?: retry(true)
            }
            if (choice.pending == null) prepareDownload(id, request)
            return fresh
        } catch (failure: Throwable) {
            fresh.close()
            throw failure
        }
    }

    private fun prepareDownload(id: UUID, request: Path) {
        // Checkpoint can fail *after* its rename. Only publish the request once
        // that barrier succeeds. Losing the request before the first checkpoint
        // merely asks for consent again.
        val staged = request.resolveSibling("local.staged")
        writeId(staged, id)
        check(Files.notExists(request))
        Files.move(staged, request, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun writeId(file: Path, id: UUID) {
        Checkpoint(file, syncDirectory).write { out ->
            out.writeLong(id.mostSignificantBits)
            out.writeLong(id.leastSignificantBits)
        }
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
