package me.haroldmartin.todos.sync

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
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
    private class UnreadableSelector(val file: Path, cause: Exception) : IOException(cause)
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
    private val Choice.unpublishedRepair get() = request.takeIf { pending == null && it.parent == repairs }

    private fun repairMarkers() = try {
        Files.newDirectoryStream(repairs, "$repairPrefix*").use { it.associateWith(::repairTarget) }
    } catch (failure: Exception) {
        when (failure) {
            is IOException, is DirectoryIteratorException, is SecurityException,
            is IllegalArgumentException -> throw UnreadableSelector(repairs, failure)
            else -> throw failure
        }
    }

    private fun repairRequest(allowDownload: Boolean): Path? {
        if (Files.notExists(repairs)) return null
        val markers = try {
            repairMarkers()
        } catch (failure: UnreadableSelector) {
            if (!allowDownload || !allCopiesSelected()) throw failure
            archiveRepairs()
            return null
        }
        val finished = markers.filterValues(::hasCheckpoint)
        if (finished.size > 1) throw UnreadableSelector(repairs, IOException("Multiple finished repairs"))
        finished.keys.singleOrNull()?.let { return it }

        // The name identifies the target. A damaged marker for an absent
        // checkpoint grants no consent and does not override the selectors.
        val pending = markers.filter { (request, target) ->
            try {
                read(request) == target
            } catch (_: UnreadableSelector) {
                false
            }
        }
        if (pending.size <= 1) return pending.keys.singleOrNull()
        if (!allowDownload) throw UnreadableSelector(repairs, IOException("Multiple repair requests"))
        archiveRepairs()
        return null
    }

    // If we cannot identify the repair targets, keep the directory unless
    // every copy can already be reached through the current selector.
    private fun allCopiesSelected(): Boolean = Files.newDirectoryStream(selection.parent, "local.copy-*").use { entries ->
        val active by lazy { read(selection) }
        entries.all { it == active }
    }

    private fun archiveRepairs() {
        archiveSelector(repairs)
        syncDirectory(selection.parent)
    }

    private fun removeEmptyRepairs() {
        bestEffort {
            if (Files.isDirectory(repairs) && Files.deleteIfExists(repairs)) syncDirectory(selection.parent)
        }
    }

    private fun repairId(request: Path) = UUID.fromString(request.fileName.toString().removePrefix(repairPrefix))
    private fun repairTarget(request: Path): Path = copyPath(repairId(request))

    private data class Selector(val target: Path, val revoked: Boolean = false)

    private fun readSelector(file: Path): Selector? {
        if (Files.notExists(file)) return null
        return try {
            DataInputStream(Files.newInputStream(file)).use { input ->
                val id = UUID(input.readLong(), input.readLong())
                val target = copyPath(id)
                val first = input.read()
                if (first == -1) return@use Selector(target)
                if (file == selection || !Files.notExists(target) || !input.isCancellation(first)) {
                    throw IOException("Unexpected selector length")
                }
                Selector(target, revoked = true)
            }
        } catch (failure: IOException) {
            throw UnreadableSelector(file, failure)
        } catch (failure: SecurityException) {
            throw UnreadableSelector(file, failure)
        }
    }

    private fun DataInputStream.isCancellation(first: Int): Boolean {
        var byte = first
        for (expected in cancelled) {
            if (byte != expected.toInt()) return false
            byte = read()
            if (byte == -1) return true
        }
        return false
    }

    private fun read(file: Path, keepEvidence: Boolean = false): Path? {
        val selector = readSelector(file) ?: return null
        if (!selector.revoked || keepEvidence) return selector.target
        bestEffort {
            if (file == download) removeDownload() else Files.deleteIfExists(file)
        }
        return null
    }

    private fun hasCheckpoint(path: Path?): Boolean {
        if (path == null || Files.notExists(path)) return false
        // An indeterminate stat must never send us back to a stale document.
        check(Files.exists(path))
        return true
    }

    private fun selected(restoring: Path?): Choice {
        val pending = read(download, keepEvidence = restoring != null)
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
        val backup = file.resolveSibling("${file.fileName}.unreadable-" + UUID.randomUUID())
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
            for ((marker, target) in repairMarkers()) {
                if (marker == request) continue
                if (hasCheckpoint(target)) throw IOException("Multiple finished repairs")
                Files.deleteIfExists(marker)
            }
            syncDirectory(repairs)
            Files.delete(request)
        }
        syncDirectory(request.parent)
        if (request.parent == repairs) removeEmptyRepairs()
    }

    private fun resolve(allowDownload: Boolean): Choice {
        val repair = repairRequest(allowDownload)
        val target = repair?.let(::repairTarget)
        if (repair != null && hasCheckpoint(target)) {
            // Publishing local.current may require space we do not have.
            // The marker still identifies the saved copy until publication.
            val published = bestEffort { promote(repair) } || Files.notExists(repair)
            return Choice(target, null, if (published) download else repair)
        }
        return resolvePrior(allowDownload, repair)
    }

    private fun resolvePrior(allowDownload: Boolean, repair: Path?): Choice {
        val target = repair?.let(::repairTarget)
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
        if (choice.unpublishedRepair != null || (!allowDownload && choice.pending == null)) return open(active)
        val local = tryOriginal(active, open) ?: return separateCopy(choice, open)
        return preferOriginal(choice, local)
    }

    // Confirmation applies only to a checkpoint that still fails to decode.
    // Only cancel requests known to be older than the damaged file.
    fun restore(open: (Path) -> Replica): Replica {
        val choice = resolve(false)
        val active = checkNotNull(mergeSource(choice))
        val local = try {
            open(active)
        } catch (_: InvalidCheckpointException) {
            // A temporary publication failure must not strand the restored
            // document behind an old selector when its checkpoint is moved.
            choice.unpublishedRepair?.let(::promote)
            if (!choice.unreadableRecovery) cancelDownloads(choice)
            val backup = active.resolveSibling("local.unreadable-" + UUID.randomUUID())
            Files.move(active, backup, StandardCopyOption.ATOMIC_MOVE)
            syncDirectory(active.parent)
            if (choice.unreadableRecovery) return separateCopy(choice, open)
            return open(active)
        }
        if (choice.unreadableRecovery) {
            // This is the older fallback. A newer copy can still reappear
            // before the first snapshot, even if the fallback now opens.
            local.close()
            return separateCopy(choice, open)
        }
        return preferOriginal(choice, local)
    }

    private fun cancelDownloads(choice: Choice) {
        if (choice.request.parent == repairs && !Files.notExists(repairs)) {
            unlinkRequest(choice.request)
            syncDirectory(repairs)
            removeEmptyRepairs()
        }
        // Without local.current an empty download is the only evidence for
        // local while recovery is pending. Retire recovery durably first.
        unlinkRequest(recovery)
        removeDownload(revokeFirst = true)
        syncDirectory(selection.parent)
    }

    private fun removeDownload(revokeFirst: Boolean = false) {
        if (Files.notExists(download)) return
        // A previous process may have unlinked recovery without syncing.
        // This also protects deletion of an already revoked download.
        syncDirectory(selection.parent)
        if (revokeFirst) unlinkRequest(download) else Files.deleteIfExists(download)
    }

    private fun unlinkRequest(request: Path) {
        // The name can reappear after an unsynced unlink. Persist revocation
        // when the file is writable, even if the directory sync later fails.
        bestEffort { revoke(request) }
        Files.deleteIfExists(request)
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
            // Revocation leaves the UUID available as evidence while an
            // earlier unlink is still uncertain. Keep the save barrier.
            bestEffort {
                if (choice.request.parent == repairs) revoke(choice.request)
                if (choice.request != download) revoke(recovery)
                revoke(download)
            }
        }
        return local
    }

    private fun revoke(request: Path) {
        val selector = readSelector(request) ?: return
        if (hasCheckpoint(selector.target)) throw IOException("Cannot revoke a saved copy")
        val channel = try {
            FileChannel.open(request, StandardOpenOption.WRITE)
        } catch (_: NoSuchFileException) {
            // The unlink may still need a directory sync, but this file no
            // longer prevents revocation of the remaining requests.
            return
        }
        channel.use {
            if (!selector.revoked) {
                if (it.size() != SELECTOR_SIZE) throw IOException("Unexpected request length")
                it.position(SELECTOR_SIZE)
                val bytes = ByteBuffer.wrap(cancelled)
                while (bytes.hasRemaining()) it.write(bytes)
            }
            it.force(true)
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
            val request = if (choice.pending == null && choice.unreadableRecovery) {
                repairs.resolve("$repairPrefix$id")
            } else {
                choice.request
            }
            val repair = request.takeIf { it.parent == repairs }
            // Opening an empty replica requires almost no resources. Recheck the
            // real file independently, including when the Mac eventually replies.
            fun retry(merging: Boolean = false): Replica? {
                val active = choice.active ?: try {
                    // The open replica already owns this request. Look only
                    // at older selectors while deciding what to merge.
                    val current = resolvePrior(false, repair)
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
            fresh.retryOriginal = {
                // The first checkpoint syncs the document directory. Persist
                // a marker in the repairs subdirectory separately, before it.
                if (repair != null) {
                    if (!Files.exists(repair)) prepareDownload(repairId(repair), repair)
                    syncDirectory(repairs)
                }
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
