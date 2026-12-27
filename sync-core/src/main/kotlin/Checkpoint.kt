package me.haroldmartin.todos.sync

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption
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
        val obsoleteRepairs: List<Path>? = null,
        val unpublishedRepair: UUID? = null,
    )

    // If local.recovery itself cannot be read it may still name a finished
    // copy. A separate request must leave that pointer available for retry.
    // Ordinary startup only needs access to known names, not a directory listing.
    private val repairs = original.resolveSibling("local.repairs")
    private val repairPrefix = "local.repair-"
    private data class RepairMarker(val file: Path, val finished: UUID?, val pending: Boolean, val identifiable: Boolean)

    private fun repairMarkers() = try {
        Files.newDirectoryStream(repairs, "$repairPrefix*").use { it.toList() }
    } catch (failure: Exception) {
        when (failure) {
            is IOException, is DirectoryIteratorException, is SecurityException -> throw UnreadableSelector(repairs, failure)
            else -> throw failure
        }
    }

    private fun scanRepairs(allowDownload: Boolean): List<RepairMarker>? {
        if (Files.notExists(repairs)) return null
        val files = try {
            repairMarkers()
        } catch (failure: UnreadableSelector) {
            // A regular file at this path cannot contain any repair markers.
            if (!allowDownload || (!Files.isRegularFile(repairs, LinkOption.NOFOLLOW_LINKS) && !allCopiesAccountedFor())) {
                throw failure
            }
            archiveRepairs()
            return null
        }
        val markers = files.map(::inspectRepair)
        val finished = markers.mapNotNull { it.finished }.distinct()
        if (finished.size > 1) throw UnreadableSelector(repairs, IOException("Multiple finished repairs"))
        if (markers.any { !it.identifiable }) {
            if (!allowDownload || !allCopiesAccountedFor()) {
                throw UnreadableSelector(repairs, IOException("Cannot identify all repair markers"))
            }
            archiveRepairs()
            return null
        }
        if (finished.isNotEmpty() || markers.count { it.pending } <= 1) return markers
        if (!allowDownload) throw UnreadableSelector(repairs, IOException("Multiple repair requests"))
        archiveRepairs()
        return null
    }

    private fun inspectRepair(file: Path): RepairMarker {
        val named = try {
            repairId(file)
        } catch (_: IllegalArgumentException) {
            null
        }
        val namedCopy = named?.takeIf { hasCheckpoint(copyPath(it)) }
        val readable = readMarkerId(file) { failure ->
            if (namedCopy == null && !allCopiesAccountedFor()) throw UnreadableSelector(file, failure)
        }
        val storedCopy = readable?.id?.takeIf { hasCheckpoint(copyPath(it)) }
        if (namedCopy != null && storedCopy != null && namedCopy != storedCopy) {
            throw UnreadableSelector(file, IOException("Repair marker identifies two finished copies"))
        }
        if (namedCopy == null && storedCopy != null && !readable.exact) {
            throw UnreadableSelector(file, IOException("Damaged marker may identify a finished copy"))
        }
        val exact = readable?.takeIf { it.exact }?.id
        val intactRequest = named != null && named == exact && namedCopy == null
        return RepairMarker(file, namedCopy ?: storedCopy, intactRequest, named != null || exact != null)
    }

    private data class MarkerId(val id: UUID, val exact: Boolean)

    private fun readMarkerId(file: Path, onUnreadable: (Exception) -> Unit = {}): MarkerId? = try {
        DataInputStream(Files.newInputStream(file)).use { MarkerId(readId(it), it.read() == -1) }
    } catch (failure: InterruptedIOException) {
        throw failure
    } catch (failure: Exception) {
        when (failure) {
            is EOFException, is NoSuchFileException -> null
            is IOException, is SecurityException -> {
                onUnreadable(failure)
                null
            }
            else -> throw failure
        }
    }

    private fun readId(input: DataInputStream) = UUID(input.readLong(), input.readLong())

    private fun readExactId(file: Path) = readMarkerId(file)?.takeIf { it.exact }?.id

    // Archived selectors identify copies already retired by a newer selection.
    // An unexplained checkpoint can still belong to a damaged repair marker.
    private fun allCopiesAccountedFor(): Boolean {
        val active = readExactId(selection)?.let(::copyPath)
        val others = Files.newDirectoryStream(selection.parent, "local.copy-*").use { entries ->
            entries.filter { it != active }.toSet()
        }
        if (others.isEmpty()) return true
        if (active == null) return false
        val prefixes = listOf(selection, download, recovery).map { "${it.fileName}.unreadable-" }
        val retired = Files.newDirectoryStream(selection.parent, "local.*.unreadable-*").use { entries ->
            entries.filter { entry -> prefixes.any { entry.fileName.toString().startsWith(it) } }
                .mapNotNull { readExactId(it)?.let(::copyPath) }.toSet()
        }
        return retired.containsAll(others)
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
                val id = readId(input)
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
        var zeroFilled = false
        for (expected in cancelled) {
            if (byte == 0) zeroFilled = true
            if (byte != (if (zeroFilled) 0 else expected.toInt())) return false
            byte = read()
            // A power loss can persist the appended length before the data.
            // Accept zero fill only when no saved copy could be hidden by it.
            if (byte == -1) return !zeroFilled || allCopiesAccountedFor()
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
        Files.move(file, archivePath(file), StandardCopyOption.ATOMIC_MOVE)
    }

    private fun archivePath(file: Path) = file.resolveSibling("${file.fileName}.unreadable-" + UUID.randomUUID())

    // Keep the recovery request in place until no old pointer can
    // reappear after a restart. Only move metadata, never a checkpoint.
    private fun retireSelectors(except: Path? = null) {
        for (file in listOf(download, selection, recovery)) {
            if (file != except && !Files.notExists(file)) archiveSelector(file)
        }
        syncDirectory(selection.parent)
    }

    private fun promote(request: Path) {
        if (request == download) {
            // Leave evidence of the superseded selection without moving the
            // current pointer until the replacement is ready.
            bestEffort {
                readExactId(selection)?.let { writeId(archivePath(selection), it) }
            }
        } else {
            retireSelectors(request)
        }
        Files.move(request, selection, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        syncDirectory(request.parent)
    }

    private fun promoteRepair(id: UUID) {
        val selected = readExactId(selection)
        if (selected == id) {
            syncDirectory(selection.parent)
        } else {
            // The marker stays reachable until the new selection is durable.
            retireSelectors()
            writeId(selection, id)
        }
        // Retire the directory as a unit. A failure syncing its contents
        // cannot keep the completed marker ahead of future downloads.
        archiveRepairs()
    }

    private fun resolve(allowDownload: Boolean): Choice {
        val markers = scanRepairs(allowDownload)
        val finished = markers.orEmpty().firstNotNullOfOrNull { it.finished }
        if (finished != null) {
            if (!bestEffort { promoteRepair(finished) } && !Files.notExists(repairs)) {
                return Choice(copyPath(finished), null, download, unpublishedRepair = finished)
            }
            return resolvePrior(allowDownload, null)
        }
        val request = markers?.singleOrNull { it.pending }?.file
        return resolvePrior(allowDownload, request).copy(obsoleteRepairs = markers?.mapNotNull {
            it.file.takeIf { file -> file != request }
        })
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
        if (choice.unpublishedRepair != null) return open(active)
        if (!allowDownload && choice.pending == null) return preferOriginal(choice, open(active))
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
            choice.unpublishedRepair?.let(::promoteRepair)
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
        val repair = choice.request.takeIf { it.parent == repairs }
        if (repair != null || choice.obsoleteRepairs != null) {
            cleanRepairs(choice.obsoleteRepairs.orEmpty() + listOfNotNull(repair))
        }
        // Without local.current an empty download is the only evidence for
        // local while recovery is pending. Retire recovery durably first.
        unlinkRequest(recovery)
        removeDownload(revokeFirst = true)
        syncDirectory(selection.parent)
    }

    private fun cleanRepairs(markers: List<Path>) {
        if (Files.notExists(repairs)) return
        markers.forEach(::unlinkRequest)
        // Even an apparently empty directory can have an unsynced unlink.
        syncDirectory(repairs)
        removeEmptyRepairs()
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
        if (choice.pending == null && choice.obsoleteRepairs == null) return local
        // Keep the recovered document readable even on read-only storage.
        // All writes, including action replay and sync, share this barrier.
        val cancel = { cancelDownloads(choice) }
        local.beforeNextSave = cancel
        if (bestEffort(cancel)) {
            local.beforeNextSave = null
        } else {
            // Revocation leaves the UUID available as evidence while an
            // earlier unlink is still uncertain. Keep the save barrier.
            choice.obsoleteRepairs.orEmpty().forEach { marker -> bestEffort { revoke(marker) } }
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
                // Retire requests that may become readable again before the
                // new checkpoint becomes authoritative.
                if (repair == null || !choice.obsoleteRepairs.isNullOrEmpty()) {
                    choice.obsoleteRepairs?.let(::cleanRepairs)
                }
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
