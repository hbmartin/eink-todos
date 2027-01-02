package me.haroldmartin.todos.sync

import com.fasterxml.jackson.dataformat.cbor.CBORFactory
import org.automerge.Document
import org.automerge.ObjectId
import org.automerge.ObjectType
import org.automerge.repo.Repo
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Date
import java.util.UUID
import kotlin.test.*

class ReplicaTest {
    private val work = UUID.randomUUID().toString()
    private val home = UUID.randomUUID().toString()

    @Test fun failedDownloadDirectorySyncKeepsTheLastSelectionAcrossRestarts() {
        val directory = Files.createTempDirectory("selection")
        val file = directory.resolve("local")
        val selector = directory.resolve("local.current")
        try {
            for (previous in listOf(null, UUID.randomUUID())) {
                if (previous != null) Checkpoint(selector).write {
                    it.writeLong(previous.mostSignificantBits)
                    it.writeLong(previous.leastSignificantBits)
                }
                val expected = previous?.let { directory.resolve("local.copy-$it") } ?: file
                Files.write(expected, byteArrayOf(7))
                val location = ReplicaLocation(file) {
                    if (it == directory) throw java.io.IOException("Directory sync after rename")
                }
                fun open(path: java.nio.file.Path): Replica {
                    if (path == expected) throw java.io.IOException("Can't read original")
                    return Replica(path)
                }
                val failure = assertFailsWith<java.io.IOException> { location.open(true, ::open) }
                assertEquals("Directory sync after rename", failure.message)
                assertEquals(expected, location.current())
                assertEquals(expected, ReplicaLocation(file).current())
                assertFailsWith<java.io.IOException> { ReplicaLocation(file).open(false, ::open) }
                assertContentEquals(byteArrayOf(7), Files.readAllBytes(expected))
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun persistentUnexpectedOpenFailureOnlyAllowsAConfirmedDownload() {
        val directory = Files.createTempDirectory("unexpected-open")
        val file = directory.resolve("local")
        val remote = seed()
        try {
            Files.write(file, byteArrayOf(1))
            fun open(path: java.nio.file.Path): Replica {
                if (path == file) throw IllegalStateException("Test decoder resource failure")
                return Replica(path)
            }
            assertFailsWith<IllegalStateException> { ReplicaLocation(file).open(false, ::open) }
            assertFailsWith<InvalidCheckpointException> { ReplicaLocation(file).open(true, ::Replica) }
            assertFailsWith<java.util.concurrent.CancellationException> {
                ReplicaLocation(file).open(true) {
                    if (it == file) throw java.util.concurrent.CancellationException()
                    Replica(it)
                }
            }
            assertTrue(Files.notExists(directory.resolve("local.download")))
            ReplicaLocation(file).open(true, ::open).use { assertFalse(it.state.initialized) }
            Repo.load().use { repo ->
                ReplicaLocation(file).open(false, ::open).use {
                    it.merge(remote, SyncStatus(repo.create().get().url))
                }
            }
            ReplicaLocation(file).open(false, ::open).use { assertTrue(it.state.initialized) }
            assertContentEquals(byteArrayOf(1), Files.readAllBytes(file))
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun failedRequestCleanupNeverHidesTheRecoveredCheckpoint() {
        val directory = Files.createTempDirectory("cancel")
        val file = directory.resolve("local")
        val remote = seed()
        try {
            Repo.load().use { repo ->
                Replica(file).use { local ->
                    local.merge(remote, SyncStatus(repo.create().get().url))
                    val item = TodoItem("", work, "Unsent")
                    local.save(local.edit(item), item)
                }
            }
            for (request in listOf("local.download", "local.recovery")) {
                val marker = directory.resolve(request)
                val active = if (request == "local.recovery") {
                    val id = UUID.randomUUID()
                    val path = Files.copy(file, directory.resolve("local.copy-$id"))
                    Checkpoint(directory.resolve("local.current")).write {
                        it.writeLong(id.mostSignificantBits)
                        it.writeLong(id.leastSignificantBits)
                    }
                    path
                } else file
                Checkpoint(marker).write { it.writeLong(1); it.writeLong(2) }
                val location = ReplicaLocation(file) { throw java.io.IOException("Failed directory sync") }
                location.open(false, ::Replica).use { local ->
                    assertEquals("Unsent", local.state.drafts.waiting.single().title)
                    assertEquals(1, local.state.pending)
                    val next = TodoItem("", work, "Wait until cancellation is durable")
                    val edit = local.edit(next)
                    repeat(2) {
                        assertFailsWith<java.io.IOException> { local.save(edit, next) }
                        assertEquals(1, local.state.pending)
                    }
                }
                assertEquals(active, ReplicaLocation(file).current())
                assertTrue(Files.notExists(marker))
            }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun restoreMustRetireBothEmptyRequestsBeforeArchivingCorruptBytes() {
        val directory = Files.createTempDirectory("retire")
        val file = directory.resolve("local")
        val id = UUID.randomUUID()
        val active = directory.resolve("local.copy-$id")
        val broken = byteArrayOf(1)
        try {
            Files.write(active, broken)
            Checkpoint(directory.resolve("local.current")).write {
                it.writeLong(id.mostSignificantBits)
                it.writeLong(id.leastSignificantBits)
            }
            val pending = listOf("local.download", "local.recovery").map(directory::resolve)
            fun request() = pending.forEach { path ->
                Checkpoint(path).write { it.writeLong(1); it.writeLong(2) }
            }
            request()
            val blocked = ReplicaLocation(file) { throw java.io.IOException("Failed cancellation barrier") }
            assertFailsWith<java.io.IOException> { blocked.restore(::Replica) }
            assertContentEquals(broken, Files.readAllBytes(active))
            request()
            ReplicaLocation(file).restore(::Replica).use { assertFalse(it.state.initialized) }
            assertTrue(pending.all { Files.notExists(it) })
            val backup = directory.toFile().listFiles()!!.single { it.name.startsWith("local.unreadable-") }
            assertContentEquals(broken, backup.readBytes())
            assertFailsWith<java.io.IOException> {
                ReplicaLocation(file).open(false) { path ->
                    if (path == active) throw java.io.IOException("Later failure needs new consent")
                    Replica(path)
                }
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun damagedSelectorsRequireConsentAndKeepAllEarlierCopiesAcrossInterruptions() {
        val directory = Files.createTempDirectory("selectors")
        val remote = seed()
        try {
            Repo.load().use { repo ->
                val status = SyncStatus(repo.create().get().url)
                for (name in listOf("local.current", "local.download", "local.recovery")) {
                    val folder = Files.createDirectory(directory.resolve(name))
                    val file = folder.resolve("local")
                    val previous = folder.resolve("local.copy-" + UUID.randomUUID())
                    for (path in listOf(file, previous)) Replica(path).use { it.merge(remote, status) }
                    val saved = listOf(file, previous).associateWith { Files.readAllBytes(it) }
                    val selector = folder.resolve(name)
                    // A truncated UUID cannot identify the target. Extra
                    // bytes on an empty request are covered as cancellation.
                    val broken = ByteArray(if (name == "local.current") 3 else 15)
                    Files.write(selector, broken)
                    fun location() = ReplicaLocation(file)
                    assertFailsWith<java.io.IOException> { location().open(false, ::Replica) }
                    val blocked = ReplicaLocation(file) { throw java.io.IOException("Interrupted staging") }
                    assertFailsWith<java.io.IOException> { blocked.open(true, ::Replica) }
                    assertFailsWith<java.io.IOException> { location().open(false, ::Replica) }
                    assertContentEquals(broken, Files.readAllBytes(selector))
                    location().open(true, ::Replica).use { assertFalse(it.state.initialized) }
                    location().open(false, ::Replica).use { fresh ->
                        assertFalse(fresh.state.initialized)
                        fresh.merge(remote, status)
                        val item = TodoItem("", work, "New edit")
                        fresh.save(fresh.edit(item), item)
                    }
                    if (name == "local.recovery") {
                        blocked.open(false, ::Replica).use {
                            assertEquals("New edit", it.state.drafts.waiting.single().title)
                        }
                    } else {
                        assertFailsWith<java.io.IOException> { blocked.open(false, ::Replica) }
                    }
                    repeat(2) {
                        location().open(false, ::Replica).use { local ->
                            assertEquals("New edit", local.state.drafts.waiting.single().title)
                        }
                    }
                    saved.forEach { (path, bytes) -> assertContentEquals(bytes, Files.readAllBytes(path)) }
                }
            }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun repairedEmptyDownloadRecoversTheOriginalAtFirstMergeAndRestart() {
        val directory = Files.createTempDirectory("repaired-download")
        val remote = seed()
        try {
            Repo.load().use { repo ->
                val status = SyncStatus(repo.create().get().url)
                for (restart in listOf(false, true)) {
                    val folder = Files.createDirectory(directory.resolve("case-$restart"))
                    val file = folder.resolve("local")
                    Replica(file).use { local ->
                        local.merge(remote, status)
                        val item = TodoItem("", work, "Offline $restart")
                        local.save(local.edit(item), item)
                    }
                    val marker = folder.resolve("local.download")
                    Files.write(marker, byteArrayOf(0))
                    val fresh = ReplicaLocation(file).open(true, ::Replica)
                    writeSelector(marker, UUID.randomUUID())
                    if (restart) fresh.close() else fresh.use { it.merge(remote, status) }
                    ReplicaLocation(file).open(false, ::Replica).use {
                        assertEquals("Offline $restart", it.state.drafts.waiting.single().title)
                        assertEquals(1, it.state.pending)
                    }
                }
            }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    private fun writeSelector(file: java.nio.file.Path, id: UUID) = Checkpoint(file).write {
        it.writeLong(id.mostSignificantBits)
        it.writeLong(id.leastSignificantBits)
    }

    private fun withRecovery(block: (java.nio.file.Path, Document, SyncStatus) -> Unit) {
        val directory = Files.createTempDirectory("recovery")
        val remote = seed()
        try {
            Repo.load().use { repo -> block(directory, remote, SyncStatus(repo.create().get().url)) }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    private fun Replica.addOfflineEdit() {
        val item = TodoItem("", work, "Offline")
        save(edit(item), item)
    }

    private fun Replica.seedOfflineEdit(remote: Document, status: SyncStatus) {
        merge(remote, status)
        addOfflineEdit()
    }

    @Test fun interruptedRecoveryRemovalKeepsEvidenceOfTheOriginal() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        Replica(file).use { it.seedOfflineEdit(remote, status) }
        val download = dir.resolve("local.download")
        val recovery = dir.resolve("local.recovery")
        writeSelector(download, UUID.randomUUID())
        writeSelector(recovery, UUID.randomUUID())
        val before = Files.readAllBytes(download)
        val previous = Files.readAllBytes(recovery)
        val interrupted = ReplicaLocation(file) { throw java.io.IOException("Interrupted removal") }
        interrupted.open(false, ::Replica).use { assertEquals(1, it.state.pending) }
        assertContentEquals(before + "cancelled".encodeToByteArray(), Files.readAllBytes(download))
        // Simulate the unsynced unlink being lost on restart.
        Files.write(recovery, previous)
        ReplicaLocation(file).open(false, ::Replica).use { assertEquals(1, it.state.pending) }
        assertTrue(Files.notExists(download) && Files.notExists(recovery))
    }

    @Test fun interruptedRepairRemovalRevokesTheRemainingRequests() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        Replica(file).use { it.seedOfflineEdit(remote, status) }
        val repairs = dir.resolve("local.repairs")
        val id = UUID.randomUUID()
        val repair = repairs.resolve("local.repair-$id")
        writeSelector(repair, id)
        val requests = listOf(dir.resolve("local.recovery"), dir.resolve("local.download"))
        requests.forEach { writeSelector(it, UUID.randomUUID()) }
        val originalRequests = requests.map(Files::readAllBytes)
        val interrupted = ReplicaLocation(file) {
            if (it == repairs) throw java.io.IOException("Interrupted repair removal")
        }
        interrupted.open(false, ::Replica).use { assertEquals(1, it.state.pending) }
        assertTrue(Files.notExists(repair))
        requests.zip(originalRequests).forEach { (request, original) ->
            assertContentEquals(original + "cancelled".encodeToByteArray(), Files.readAllBytes(request))
        }
        val failure = assertFailsWith<java.io.IOException> {
            ReplicaLocation(file).open(false) {
                assertEquals(file, it)
                throw java.io.IOException("Original needs fresh consent")
            }
        }
        assertEquals("Original needs fresh consent", failure.message)
    }

    @Test fun restartConfirmsRecoveryRemovalBeforeDeletingDownloadEvidence() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        Replica(file).use { it.seedOfflineEdit(remote, status) }
        val download = dir.resolve("local.download")
        val recovery = dir.resolve("local.recovery")
        val cancelled = "cancelled".encodeToByteArray()
        for (alreadyCancelled in listOf(false, true)) {
            writeSelector(download, UUID.randomUUID())
            writeSelector(recovery, UUID.randomUUID())
            val before = Files.readAllBytes(download)
            val previous = Files.readAllBytes(recovery)
            if (alreadyCancelled) download.toFile().appendBytes(cancelled)
            Files.delete(recovery) // The previous process stopped before syncing this unlink.
            var syncAttempts = 0
            val interrupted = ReplicaLocation(file) {
                assertEquals(dir, it)
                syncAttempts++
                assertTrue(Files.exists(download))
                throw java.io.IOException("Recovery removal still uncertain")
            }
            interrupted.open(false, ::Replica).use { assertEquals(1, it.state.pending) }
            assertEquals(1, syncAttempts)
            assertContentEquals(before + cancelled, Files.readAllBytes(download))
            Files.write(recovery, previous)
            ReplicaLocation(file).open(false, ::Replica).use { assertEquals(1, it.state.pending) }
            assertTrue(Files.notExists(download) && Files.notExists(recovery))
        }
    }

    @Test fun failedFinalCleanupSyncCannotReviveDownloadConsent() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        Replica(file).use { it.seedOfflineEdit(remote, status) }
        val download = dir.resolve("local.download")
        writeSelector(download, UUID.randomUUID())
        val before = Files.readAllBytes(download)
        val inode = Files.createLink(dir.resolve("original-download"), download)
        val interrupted = ReplicaLocation(file) {
            if (Files.notExists(download)) throw java.io.IOException("Interrupted download removal")
        }
        interrupted.open(false, ::Replica).use { assertEquals(1, it.state.pending) }
        assertTrue(Files.notExists(download))
        assertContentEquals(before + "cancelled".encodeToByteArray(), Files.readAllBytes(inode))
        // Simulate the name reappearing after the interrupted unlink.
        Files.createLink(download, inode)
        val failure = assertFailsWith<java.io.IOException> {
            ReplicaLocation(file).open(false) {
                assertEquals(file, it)
                throw java.io.IOException("Original needs fresh consent")
            }
        }
        assertEquals("Original needs fresh consent", failure.message)
    }

    @Test fun damagedEmptyRepairMarkersCannotBlockStartupOrAuthorizeDownload() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        Replica(file).use { it.seedOfflineEdit(remote, status) }
        val repairs = Files.createDirectory(dir.resolve("local.repairs"))
        val marker = repairs.resolve("local.repair-${UUID.randomUUID()}")
        val otherId = UUID.randomUUID()
        for (broken in listOf(byteArrayOf(1), ByteArray(17))) {
            Files.createDirectories(repairs)
            Files.write(marker, broken)
            ReplicaLocation(file).open(false, ::Replica).use { assertEquals(1, it.state.pending) }
            assertTrue(Files.notExists(marker))
        }
        writeSelector(marker, otherId)
        ReplicaLocation(file).open(false, ::Replica).use { assertEquals(1, it.state.pending) }
        val failure = assertFailsWith<java.io.IOException> {
            ReplicaLocation(file).open(false) {
                assertEquals(file, it)
                throw java.io.IOException("Original needs fresh consent")
            }
        }
        assertEquals("Original needs fresh consent", failure.message)
    }

    @Test fun unreadableEmptyRepairConsentMustBeRetiredBeforeSavingNewerEdits() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        Replica(file).use { it.seedOfflineEdit(remote, status) }
        val id = UUID.randomUUID()
        val marker = dir.resolve("local.repairs").resolve("local.repair-$id")
        // Model a marker whose read and unlink fail until storage recovers.
        val inaccessible = Files.createDirectories(marker).resolve("blocked")
        Files.write(inaccessible, byteArrayOf(1))
        ReplicaLocation(file).open(false, ::Replica).use { local ->
            assertEquals(1, local.state.pending)
            assertFailsWith<java.io.IOException> { local.addOfflineEdit() }
            assertEquals(1, local.state.pending)

            Files.delete(inaccessible)
            Files.delete(marker)
            writeSelector(marker, id)
            local.addOfflineEdit()
            assertEquals(2, local.state.pending)
            assertTrue(Files.notExists(marker))
        }
        val failure = assertFailsWith<java.io.IOException> {
            ReplicaLocation(file).open(false) {
                assertEquals(file, it)
                throw java.io.IOException("Original needs fresh consent")
            }
        }
        assertEquals("Original needs fresh consent", failure.message)
    }

    @Test fun damagedRepairMarkerAtFirstMergeCannotOrphanLaterEdits() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        Files.write(dir.resolve("local.recovery"), byteArrayOf(1))
        ReplicaLocation(file).open(true, ::Replica).use { fresh ->
            val marker = dir.resolve("local.repairs").toFile().listFiles()!!.single()
            marker.writeBytes(byteArrayOf(1))
            fresh.merge(remote, status)
            fresh.addOfflineEdit()
        }
        repeat(2) {
            ReplicaLocation(file).open(false, ::Replica).use {
                assertEquals("Offline", it.state.drafts.waiting.single().title)
            }
        }
        assertTrue(Files.notExists(dir.resolve("local.repairs")))
    }

    @Test fun missingRepairMarkerIsRecreatedBeforeSavingTheSnapshot() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        Files.write(dir.resolve("local.recovery"), byteArrayOf(1))
        ReplicaLocation(file).open(true, ::Replica).use { fresh ->
            val marker = dir.resolve("local.repairs").toFile().listFiles()!!.single()
            val before = marker.readBytes()
            Files.delete(marker.toPath())
            fresh.seedOfflineEdit(remote, status)
            assertContentEquals(before, marker.readBytes())
        }
        ReplicaLocation(file).open(false, ::Replica).use { assertEquals(1, it.state.pending) }
    }

    @Test fun restoreOfOlderDamageRetriesTheNewerRecoveryAtFirstMerge() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        val old = UUID.randomUUID()
        val newer = UUID.randomUUID()
        writeSelector(dir.resolve("local.current"), old)
        val damaged = dir.resolve("local.copy-$old")
        Files.write(damaged, byteArrayOf(0))
        Replica(dir.resolve("local.copy-$newer")).use { it.seedOfflineEdit(remote, status) }
        val pointer = dir.resolve("local.recovery")
        Files.write(pointer, byteArrayOf(1))
        ReplicaLocation(file).open(true, ::Replica).use { fresh ->
            assertFailsWith<InvalidCheckpointException> { fresh.merge(remote, status) }
        }
        ReplicaLocation(file).restore(::Replica).use { fresh ->
            assertTrue(Files.notExists(damaged))
            assertContentEquals(byteArrayOf(1), Files.readAllBytes(pointer))
            writeSelector(pointer, newer)
            fresh.merge(remote, status)
            assertEquals("Offline", fresh.state.drafts.waiting.single().title)
        }
        ReplicaLocation(file).open(false, ::Replica).use { assertEquals(1, it.state.pending) }
    }

    @Test fun tornCancellationOnlyRetiresEmptyRequests() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        Replica(file).use { it.seedOfflineEdit(remote, status) }
        for (name in listOf("local.download", "local.recovery")) {
            val marker = dir.resolve(name)
            for (length in 1.."cancelled".length) {
                writeSelector(marker, UUID.randomUUID())
                marker.toFile().appendText("cancelled".take(length))
                ReplicaLocation(file).open(false, ::Replica).use { assertEquals(1, it.state.pending) }
                assertTrue(Files.notExists(marker))
            }
            for (suffix in listOf(ByteArray(9), "canc".encodeToByteArray() + ByteArray(5))) {
                for (confirmed in listOf(false, true)) {
                    writeSelector(marker, UUID.randomUUID())
                    marker.toFile().appendBytes(suffix)
                    ReplicaLocation(file).open(confirmed, ::Replica).use {
                        assertEquals("Offline", it.state.drafts.waiting.single().title)
                    }
                    assertTrue(Files.notExists(marker))
                }
            }
            for (suffix in listOf(byteArrayOf(0, 1), "cancX".encodeToByteArray(), "cancelled!".encodeToByteArray())) {
                writeSelector(marker, UUID.randomUUID())
                marker.toFile().appendBytes(suffix)
                val broken = Files.readAllBytes(marker)
                assertFailsWith<java.io.IOException> { ReplicaLocation(file).open(false, ::Replica) }
                assertContentEquals(broken, Files.readAllBytes(marker))
            }
            val id = UUID.randomUUID()
            val unidentified = Files.copy(file, dir.resolve("local.copy-$id"))
            writeSelector(marker, UUID.randomUUID())
            marker.toFile().appendBytes(ByteArray(9))
            assertFailsWith<java.io.IOException> { ReplicaLocation(file).open(false, ::Replica) }
            assertTrue(Files.exists(marker))
            writeSelector(marker, id)
            marker.toFile().appendText("cancelled")
            assertFailsWith<java.io.IOException> { ReplicaLocation(file).open(false, ::Replica) }
            Files.delete(marker)
            Files.delete(unidentified)
        }
        val selection = dir.resolve("local.current")
        writeSelector(selection, UUID.randomUUID())
        selection.toFile().appendText("cancelled")
        assertFailsWith<java.io.IOException> { ReplicaLocation(file).open(false, ::Replica) }
        assertTrue(Files.exists(selection))
    }

    @Test fun confirmedDownloadPreservesAmbiguousRepairMarkers() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        Replica(file).use { it.seedOfflineEdit(remote, status) }
        val repairs = Files.createDirectory(dir.resolve("local.repairs"))
        repeat(2) {
            val id = UUID.randomUUID()
            writeSelector(repairs.resolve("local.repair-$id"), id)
        }
        assertFailsWith<java.io.IOException> { ReplicaLocation(file).open(false, ::Replica) }
        ReplicaLocation(file).open(true, ::Replica).use { assertEquals(1, it.state.pending) }
        val backup = dir.toFile().listFiles()!!.single { it.name.startsWith("local.repairs.unreadable-") }
        assertEquals(2, backup.listFiles()!!.size)
        ReplicaLocation(file).open(false, ::Replica).use { assertEquals(1, it.state.pending) }
    }

    @Test fun confirmedDownloadKeepsTheOnlyFinishedRepairAmongEmptyRequests() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        Replica(file).use { it.merge(remote, status) }
        val repairs = Files.createDirectory(dir.resolve("local.repairs"))
        val id = UUID.randomUUID()
        val finished = dir.resolve("local.copy-$id")
        Files.write(repairs.resolve("local.repair-$id"), byteArrayOf(0))
        Replica(finished).use { it.seedOfflineEdit(remote, status) }
        repeat(2) {
            val empty = UUID.randomUUID()
            writeSelector(repairs.resolve("local.repair-$empty"), empty)
        }
        ReplicaLocation(file).open(true, ::Replica).use { assertEquals(1, it.state.pending) }
        assertEquals(finished, ReplicaLocation(file).current())
        assertTrue(Files.notExists(repairs))
    }

    @Test fun confirmationCannotHideFinishedRepairsWhenTheirSelectionIsUncertain() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        Replica(file).use { it.merge(remote, status) }
        val repairs = Files.createDirectory(dir.resolve("local.repairs"))
        val ids = List(2) { UUID.randomUUID() }
        val markers = ids.map { id ->
            Replica(dir.resolve("local.copy-$id")).use { it.seedOfflineEdit(remote, status) }
            repairs.resolve("local.repair-$id").also { writeSelector(it, id) }
        }
        assertFailsWith<java.io.IOException> { ReplicaLocation(file).open(true, ::Replica) }
        assertTrue(markers.all(Files::exists))

        val unidentifiable = repairs.resolve("local.repair-damaged")
        Files.move(markers.last(), unidentifiable)
        assertFailsWith<java.io.IOException> { ReplicaLocation(file).open(true, ::Replica) }
        assertTrue(Files.exists(markers.first()) && Files.exists(unidentifiable))
    }

    @Test fun confirmedDownloadAccountsForSupersededCopiesWhenRepairsAreUnidentifiable() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        val old = UUID.randomUUID()
        val selected = UUID.randomUUID()
        val oldCopy = dir.resolve("local.copy-$old")
        val selectedCopy = dir.resolve("local.copy-$selected")
        Replica(oldCopy).use { it.merge(remote, status) }
        Replica(selectedCopy).use { it.seedOfflineEdit(remote, status) }
        writeSelector(dir.resolve("local.current"), old)
        writeSelector(dir.resolve("local.download"), selected)
        assertEquals(selectedCopy, ReplicaLocation(file).current())
        val repairs = Files.createDirectory(dir.resolve("local.repairs"))
        Files.write(repairs.resolve("local.repair-damaged"), byteArrayOf(1))
        assertFailsWith<java.io.IOException> { ReplicaLocation(file).open(false, ::Replica) }
        ReplicaLocation(file).open(true, ::Replica).use {
            assertEquals("Offline", it.state.drafts.waiting.single().title)
        }
        assertTrue(Files.notExists(repairs))
        assertTrue(Files.exists(oldCopy))
        assertEquals(selectedCopy, ReplicaLocation(file).current())
    }

    @Test fun confirmedDownloadCanClearAnInvalidRepairPathWithLegacySupersededCopies() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        val id = UUID.randomUUID()
        val selected = dir.resolve("local.copy-$id")
        val old = dir.resolve("local.copy-${UUID.randomUUID()}")
        Replica(selected).use { it.seedOfflineEdit(remote, status) }
        Replica(old).use { it.merge(remote, status) }
        writeSelector(dir.resolve("local.current"), id)
        val repairs = Files.write(dir.resolve("local.repairs"), byteArrayOf(1))
        ReplicaLocation(file).open(true, ::Replica).use {
            assertEquals("Offline", it.state.drafts.waiting.single().title)
        }
        assertTrue(Files.notExists(repairs) && Files.exists(old))
    }

    @Test fun repairMarkerContentsKeepItsSavedCopyReachableWhenTheNameIsDamaged() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        Replica(file).use { it.merge(remote, status) }
        val id = UUID.randomUUID()
        val finished = dir.resolve("local.copy-$id")
        Replica(finished).use { it.seedOfflineEdit(remote, status) }
        val marker = dir.resolve("local.repairs").resolve("local.repair-${UUID.randomUUID()}")
        writeSelector(marker, id)
        ReplicaLocation(file).open(false, ::Replica).use {
            assertEquals("Offline", it.state.drafts.waiting.single().title)
        }
        assertEquals(finished, ReplicaLocation(file).current())
    }

    @Test fun confirmedDownloadCanReplaceTheSelectedRepairAfterARepairDirectorySyncFailure() =
        withRecovery { dir, remote, status ->
            val file = dir.resolve("local")
            val id = UUID.randomUUID()
            val finished = dir.resolve("local.copy-$id")
            val repairs = dir.resolve("local.repairs")
            val selection = dir.resolve("local.current")
            Replica(finished).use { it.seedOfflineEdit(remote, status) }
            writeSelector(repairs.resolve("local.repair-$id"), id)
            writeSelector(selection, id)
            var readable = false
            fun open(path: java.nio.file.Path): Replica {
                if (path == finished && !readable) throw java.io.IOException("Selected repair temporarily unavailable")
                return Replica(path)
            }
            fun location() = ReplicaLocation(file) {
                if (it == repairs) throw java.io.IOException("Could not sync repairs")
            }
            location().open(true, ::open).use { assertFalse(it.state.initialized) }
            assertTrue(Files.notExists(repairs))
            location().open(false, ::open).use { fresh ->
                assertFalse(fresh.state.initialized)
                readable = true
                fresh.merge(remote, status)
                assertEquals("Offline", fresh.state.drafts.waiting.single().title)
            }
            assertNotEquals(finished, location().current())
            location().open(false, ::open).use { assertEquals(1, it.state.pending) }
        }

    @Test fun fullDiskDuringPublicationCanStillOpenTheFinishedRepair() = withRecovery { dir, remote, status ->
        val file = dir.resolve("local")
        Files.write(dir.resolve("local.recovery"), byteArrayOf(1))
        ReplicaLocation(file).open(true, ::Replica).use { it.seedOfflineEdit(remote, status) }
        val full = ReplicaLocation(file) { if (it == dir.parent) throw java.io.IOException("Disk full") }
        full.open(false, ::Replica).use {
            val draft = it.state.drafts.waiting.single()
            assertEquals("Offline", draft.title)
            it.complete(draft.id, true)
        }
        assertTrue(Files.notExists(dir.resolve("local.current")))
        assertTrue(Files.exists(dir.resolve("local.repairs")))
        ReplicaLocation(file).open(false, ::Replica).use {
            assertTrue(it.state.drafts.waiting.single().completed)
            assertEquals(2, it.state.pending)
        }
        assertTrue(Files.exists(dir.resolve("local.current")))
        assertTrue(Files.notExists(dir.resolve("local.repairs")))
    }

    @Test fun unreadableRecoveryPreservesTheSelectionUntilTheNewSnapshotHasSaved() {
        val directory = Files.createTempDirectory("preserve-current")
        val file = directory.resolve("local")
        val remote = seed()
        try {
            Repo.load().use { repo ->
                val status = SyncStatus(repo.create().get().url)
                val id = UUID.randomUUID()
                val chosen = directory.resolve("local.copy-$id")
                Replica(chosen).use { local ->
                    local.merge(remote, status)
                    val item = TodoItem("", work, "Keep selected edit")
                    local.save(local.edit(item), item)
                }
                val selection = directory.resolve("local.current")
                writeSelector(selection, id)
                val before = Files.readAllBytes(selection)
                val broken = directory.resolve("local.recovery")
                Files.write(broken, byteArrayOf(1))
                ReplicaLocation(file).open(true, ::Replica).use {
                    assertContentEquals(before, Files.readAllBytes(selection))
                    assertContentEquals(byteArrayOf(1), Files.readAllBytes(broken))
                }
                val blocked = ReplicaLocation(file) {
                    if (it == directory.resolve("local.repairs")) throw java.io.IOException("Unsynced repair")
                }
                blocked.open(false, ::Replica).use { pending ->
                    assertFailsWith<java.io.IOException> { pending.merge(remote, status) }
                    assertFalse(pending.state.initialized)
                }
                assertContentEquals(before, Files.readAllBytes(selection))
                ReplicaLocation(file).open(false, ::Replica).use {
                    it.merge(remote, status)
                    assertEquals("Keep selected edit", it.state.drafts.waiting.single().title)
                }
                // The filename still identifies the finished repair if its
                // contents are damaged before promotion.
                val repair = directory.resolve("local.repairs").toFile().listFiles()!!.single {
                    it.name.startsWith("local.repair-")
                }
                repair.writeBytes(byteArrayOf(0))
                val interrupted = ReplicaLocation(file) { throw java.io.IOException("Interrupted promotion") }
                interrupted.open(false, ::Replica).use { assertEquals(1, it.state.pending) }
                assertTrue(repair.exists())
                ReplicaLocation(file).open(false, ::Replica).use { assertEquals(1, it.state.pending) }
                assertFalse(repair.exists())
                val preserved = directory.toFile().listFiles()!!.single { it.name.startsWith("local.recovery.unreadable-") }
                assertContentEquals(byteArrayOf(1), preserved.readBytes())
            }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun repairedFinishedRecoveryWinsOverTheOlderSelectedCheckpoint() {
        val directory = Files.createTempDirectory("finished-recovery")
        val file = directory.resolve("local")
        val remote = seed()
        try {
            Repo.load().use { repo ->
                val status = SyncStatus(repo.create().get().url)
                val old = UUID.randomUUID()
                val newer = UUID.randomUUID()
                writeSelector(directory.resolve("local.current"), old)
                for (id in listOf(old, newer)) {
                    Replica(directory.resolve("local.copy-$id")).use { local ->
                        local.merge(remote, status)
                        val item = TodoItem("", work, id.toString())
                        local.save(local.edit(item), item)
                    }
                }
                val marker = directory.resolve("local.recovery")
                Files.write(marker, byteArrayOf(1))
                ReplicaLocation(file).open(true, ::Replica).use {
                    assertContentEquals(byteArrayOf(1), Files.readAllBytes(marker))
                    writeSelector(marker, newer)
                    it.merge(remote, status)
                    assertEquals(newer.toString(), it.state.drafts.waiting.single().title)
                }
                ReplicaLocation(file).open(false, ::Replica).use {
                    assertEquals(newer.toString(), it.state.drafts.waiting.single().title)
                    assertEquals(1, it.state.pending)
                }
            }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun repairedSelectorRecoversUnsentEditsBeforeTheFirstMacSnapshot() {
        val directory = Files.createTempDirectory("selector-retry")
        val file = directory.resolve("local")
        val id = UUID.randomUUID()
        val selector = directory.resolve("local.current")
        val remote = seed()
        try {
            Repo.load().use { repo ->
                val status = SyncStatus(repo.create().get().url)
                Replica(directory.resolve("local.copy-$id")).use { previous ->
                    previous.merge(remote, status)
                    val item = TodoItem("", work, "Recovered")
                    previous.save(previous.edit(item), item)
                }
                Files.write(selector, byteArrayOf(1))
                ReplicaLocation(file).open(true, ::Replica).use { fresh ->
                    Checkpoint(selector).write {
                        it.writeLong(id.mostSignificantBits)
                        it.writeLong(id.leastSignificantBits)
                    }
                    fresh.merge(remote, status)
                }
                ReplicaLocation(file).open(false, ::Replica).use {
                    assertEquals("Recovered", it.state.drafts.waiting.single().title)
                    assertEquals(1, it.state.pending)
                }
            }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun firstDownloadMergesRecoveredDraftsAndKeepsLaterEditsOnTheSelectedCopy() {
        val directory = Files.createTempDirectory("download")
        val file = directory.resolve("local")
        val previous = UUID.randomUUID()
        val active = directory.resolve("local.copy-$previous")
        val remote = seed()
        try {
            Checkpoint(directory.resolve("local.current")).write {
                it.writeLong(previous.mostSignificantBits)
                it.writeLong(previous.leastSignificantBits)
            }
            Repo.load().use { repo ->
                val status = SyncStatus(repo.create().get().url)
                val draft = Replica(active).use { local ->
                    local.merge(remote, status)
                    val item = TodoItem("", work, "Unsent", notes = "Still here")
                    local.save(local.edit(item), item)
                    local.state.drafts.waiting.single()
                }
                val bytes = Files.readAllBytes(active)
                var unavailable = true
                val location = ReplicaLocation(file)
                val pending = location.open(true) { path ->
                    if (path == active && unavailable) throw java.io.IOException("Temporary storage failure")
                    Replica(path)
                }
                pending.use { local ->
                    assertFalse(local.state.initialized)
                    assertEquals(active, location.current())
                    unavailable = false
                    local.merge(remote, status)
                    assertEquals(1, local.state.pending)
                    assertEquals(draft, local.state.drafts.waiting.single())
                    local.complete(draft.id, true)
                }
                repeat(2) {
                    val selected = ReplicaLocation(file).current()
                    assertNotEquals(active, selected)
                    Replica(selected).use { local ->
                        assertEquals(2, local.state.pending)
                        assertTrue(local.state.drafts.waiting.single().completed)
                    }
                }
                assertContentEquals(bytes, Files.readAllBytes(active))
            }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun restoreRequiresMalformedCheckpointBytes() {
        val directory = Files.createTempDirectory("decode")
        val file = directory.resolve("local")
        try {
            val failure = assertFailsWith<java.io.IOException> { Replica(directory) }
            assertFalse(failure is InvalidCheckpointException)
            for (bytes in listOf(
                byteArrayOf(1),
                java.nio.ByteBuffer.allocate(12).putInt(1).putInt(0).putInt(Int.MAX_VALUE).array(),
                java.nio.ByteBuffer.allocate(20).putInt(1).putInt(0).putInt(0).putInt(0).putInt(1234).array(),
            )) {
                Files.write(file, bytes)
                assertFailsWith<InvalidCheckpointException> { Replica(file) }
                assertContentEquals(bytes, Files.readAllBytes(file))
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun renewalRestoresTheLiveCheckpointWithoutCreatingAnEdit() {
        val directory = Files.createTempDirectory("renew")
        val file = directory.resolve("local")
        val remote = seed()
        try {
            Repo.load().use { repo ->
                Replica(file).use { local ->
                    local.saveForPairing()
                    assertTrue(Files.notExists(file))
                    local.merge(remote, SyncStatus(repo.create().get().url))
                    val draft = TodoItem("", work, "Unsent", notes = "Keep these notes")
                    local.save(local.edit(draft), draft)
                    val before = local.state
                    Files.delete(file)
                    local.saveForPairing()
                    assertSame(before, local.state)
                    Replica(file).use { assertEquals(before, it.state) }
                    val item = before.drafts.waiting.single()
                    local.complete(item.id, true)
                    assertEquals(2, local.state.pending)
                    assertTrue(local.state.snapshot.items.single { it.id == item.id }.completed)
                }
            }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun legacyZoneDeadlinesAndDateEdits() {
        val phone = ZoneId.of("America/Los_Angeles")
        for (zone in listOf("UTC", "GMT", "Etc/UTC", "UT")) {
            val due = DueDate.parse("2026-03-08T02:30[$zone]")
            assertEquals(java.time.Instant.parse("2026-03-08T02:30:00Z").toEpochMilli(), due.deadline(phone))
        }
        for (id in listOf("+02:00", "UTC+02:00", "GMT+0200", "SystemV/EST5")) {
            val offset = DueDate.parse("2026-07-01T09:00[$id]")
            assertNull(offset.zone)
            assertEquals(DueDate.parse("2026-07-01T09:00").deadline(phone), offset.deadline(phone))
            assertEquals("2026-07-01T09:00", offset.encode())
            assertEquals("2026-07-02T09:00", offset.copy(date = offset.date.plusDays(1)).encode())
        }
        assertEquals("2026-07-01T09:00[Etc/GMT-2]", normalizeDue("2026-07-01T09:00[Etc/GMT-2]"))
        val eastern = DueDate.parse("2026-07-01T09:00[US/Eastern]")
        assertEquals("2026-07-01T09:00[US/Eastern]", eastern.encode())
        assertEquals(java.time.Instant.parse("2026-07-01T13:00:00Z").toEpochMilli(), eastern.deadline(phone))
        val utc = DueDate.parse("2026-03-08T02:30[UTC]")
        assertEquals("2026-03-09T02:30[Etc/UTC]", utc.copy(date = utc.date.plusDays(1)).encode())
        assertNull(DueDate.parse("2026-03-08T02:30[Invalid/Zone]").zone)
    }

    @Test fun legacyWallTimeCannotSilenceFutureUtcAlarm() {
        val tokyo = ZoneId.of("Asia/Tokyo")
        val now = java.time.Instant.parse("2026-07-01T01:00:00Z").toEpochMilli()
        val deadline = java.time.Instant.parse("2026-07-01T09:00:00Z").toEpochMilli()
        val floating = TodoItem("call", work, "Call", due = DueDate.parse("2026-07-01T09:00"))
        val history = schedule(listOf(floating), now, emptySet(), tokyo).delivered
        for (zone in listOf("UTC", "GMT")) {
            val item = floating.copy(due = DueDate.parse("2026-07-01T09:00[$zone]"))
            val upgraded = schedule(listOf(item), now, history, tokyo)
            assertEquals(deadline, upgraded.next)
            assertTrue(upgraded.delivered.isEmpty())
            val fired = schedule(listOf(item), deadline, upgraded.delivered, tokyo)
            assertEquals(listOf(item), fired.missed)
            assertNull(schedule(listOf(item), now, fired.delivered, tokyo).next)
            assertTrue(schedule(listOf(item), deadline, fired.delivered, tokyo).missed.isEmpty())
        }
    }

    @Test fun migrateLegacyAlarmHistoryOnce() {
        val now = java.time.Instant.parse("2026-03-09T00:00:00Z").toEpochMilli()
        for (zone in listOf("UTC", "GMT")) {
            val due = DueDate.parse("2026-03-08T02:30[$zone]")
            val item = TodoItem("call", work, "Call", due = due)
            val migrated = schedule(listOf(item), now, setOf("call/2026-03-08T02:30"))
            assertTrue(migrated.missed.isEmpty())
            assertEquals(setOf("call/2026-03-08T02:30[Etc/UTC]"), migrated.delivered)
            assertTrue(schedule(listOf(item), now, migrated.delivered).missed.isEmpty())
            assertEquals(listOf(item), schedule(listOf(item), now, setOf("call/2026-03-08T02:29")).missed)
        }
    }

    @Test fun confirmedRemoteDeletionRetiresWaitingDraft() {
        val item = TodoItem("pending", work, "Call bank")
        val drafts = Drafts(listOf(item), emptyList())
        val deleted = Snapshot(lists = listOf(TodoList(work, "Work")))
        assertEquals(drafts, drafts.reconcile(deleted.copy(invalidRows = 1), true))
        assertEquals(drafts, drafts.reconcile(deleted, false))
        val retired = drafts.reconcile(deleted, true)
        assertTrue(retired.waiting.isEmpty())
        assertTrue(retired.reconcile(Snapshot(), true).orphaned.isEmpty())
        assertEquals(listOf(item), drafts.reconcile(Snapshot(), true).orphaned)
    }

    @Test fun listColorsAreOptionalAndSurviveEdits() {
        val doc = seed()
        try {
            val row = doc.map(doc.map(ObjectId.ROOT, "lists"), work)
            val ext = doc.map(row, "ext")
            val key = "apple.reminders.color"
            fun color(): ListColor? {
                val snapshot = doc.snapshot()
                assertEquals(0, snapshot.invalidRows)
                assertNull(snapshot.lists.single { it.id == home }.color)
                return snapshot.lists.single { it.id == work }.color
            }
            assertNull(color())
            for (preset in ListColor.entries) {
                doc.startTransaction().use { tx ->
                    tx.set(ext, key, preset.token)
                    tx.commit()
                }
                assertEquals(preset, color())
            }
            doc.startTransaction().use { tx ->
                tx.set(ext, key, "future-color")
                tx.commit()
            }
            doc.applyCommand(listOf("add", work, "Keep extensions"))
            assertNull(color())
            assertEquals("future-color", (doc.get(ext, key).get() as org.automerge.AmValue.Str).value)
            doc.startTransaction().use { tx ->
                tx.set(ext, key, 42)
                tx.commit()
            }
            assertNull(color())
        } finally {
            doc.free()
        }
    }

    private fun seed() = Document().also { doc ->
        doc.startTransaction().use { tx ->
            tx.set(ObjectId.ROOT, "schemaVersion", 1)
            val lists = tx.set(ObjectId.ROOT, "lists", ObjectType.MAP)
            for (id in listOf(work, home)) {
                val row = tx.set(lists, id, ObjectType.MAP)
                tx.set(row, "name", if (id == work) "Work" else "Home")
                tx.set(row, "createdAt", Date())
                tx.set(row, "ext", ObjectType.MAP)
            }
            tx.set(ObjectId.ROOT, "todos", ObjectType.MAP)
            tx.commit()
        }
    }

    @Test fun checkpointBeforeCloseAndUnlinkRecovery() {
        val directory = Files.createTempDirectory("replica")
        val path = directory.resolve("phone")
        val remote = seed()
        try {
            Repo.load().use { repo ->
                val status = SyncStatus(repo.create().get().url)
                val value = TodoItem("", work, "Send invoice", "𝄞", priority = Priority.HIGH)
                Replica(path).use { local ->
                    local.merge(remote, status)
                    local.save(local.edit(value), value)
                    val item = local.state.snapshot.items.single()
                    local.complete(item.id, true)
                    local.complete(item.id, true)
                    assertEquals(2, local.state.pending)
                    Replica(path).use { restored ->
                        assertEquals(local.state, restored.state)
                        remote.startTransaction().use { tx ->
                            tx.delete(tx.map(ObjectId.ROOT, "lists"), work)
                            tx.commit()
                        }
                        restored.merge(remote, status)
                        val draft = restored.state.drafts.orphaned.single()
                        assertEquals(item.copy(completed = true), draft)
                        restored.save(restored.edit(draft), draft.copy(listId = home))
                        assertTrue(restored.state.drafts.orphaned.isEmpty())
                        restored.merge(remote, status)
                        restored.merge(remote, status)
                        val saved = remote.snapshot().items.single()
                        assertEquals(home, saved.listId)
                        assertTrue(saved.completed)
                        assertEquals("𝄞", saved.notes)
                        assertEquals(Priority.HIGH, saved.priority)
                    }
                }
            }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun recoverOnlyUndeliveredAppAndWidgetAdditions() {
        val directory = Files.createTempDirectory("offline")
        val path = directory.resolve("phone")
        val remote = seed()
        val previous = remote.applyCommand(listOf("add", work, "Previously delivered"))
        val due = DueDate.parse("2027-03-14T13:00[America/Phoenix]")
        try {
            Repo.load().use { repo ->
                val status = SyncStatus(repo.create().get().url)
                Replica(path).use { phone ->
                    phone.merge(remote, status)
                    for (title in listOf("From app", "From widget")) {
                        val todo = TodoItem("", work, title, due = due)
                        phone.save(phone.edit(todo), todo)
                    }
                    assertEquals(2, phone.state.pending)
                }
                remote.startTransaction().use { tx ->
                    tx.delete(tx.map(ObjectId.ROOT, "lists"), work)
                    tx.delete(tx.map(ObjectId.ROOT, "todos"), previous)
                    tx.commit()
                }
                Replica(path).use { phone ->
                    phone.merge(remote, status)
                    assertTrue(remote.snapshot().items.isEmpty())
                }
                Replica(path).use { phone ->
                    val drafts = phone.state.drafts.orphaned
                    assertEquals(setOf("From app", "From widget"), drafts.map { it.title }.toSet())
                    for (draft in drafts) {
                        val edit = phone.edit(draft)
                        val moved = draft.copy(listId = home)
                        phone.save(edit, moved)
                        assertFails { phone.save(edit, moved) }
                    }
                    repeat(3) { phone.merge(remote, status) }
                    assertEquals(2, remote.snapshot().items.size)
                    assertTrue(remote.snapshot().items.all { it.listId == home && it.due == due })
                    assertTrue(phone.state.drafts.orphaned.isEmpty())
                }
            }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun movedToRemovedListKeepsMergedFieldsAcrossCleanup() {
        val directory = Files.createTempDirectory("moved")
        val path = directory.resolve("local")
        val remote = seed()
        try {
            Repo.load().use { repo ->
                val status = SyncStatus(repo.create().get().url)
                val moved = Replica(path).use { phone ->
                    phone.merge(remote, status)
                    val item = TodoItem("", work, "Original", "notes", priority = Priority.HIGH)
                    phone.save(phone.edit(item), item)
                    phone.merge(remote, status)
                    val id = remote.snapshot().items.single().id
                    remote.applyCommand(listOf("move", id, home))
                    remote.applyCommand(listOf("edit", id, "Updated"))
                    remote.applyCommand(listOf("complete", id))
                    val latest = remote.snapshot().items.single()
                    val waiting = phone.state.drafts
                    assertTrue(waiting.reconcile(remote.snapshot(), true).orphaned.isEmpty())
                    remote.startTransaction().use { tx ->
                        tx.delete(tx.map(ObjectId.ROOT, "lists"), home)
                        tx.commit()
                    }
                    assertEquals(latest, waiting.reconcile(remote.snapshot(), true).orphaned.single())
                    phone.merge(remote, status)
                    assertTrue(remote.snapshot().items.isEmpty())
                    latest
                }
                Replica(path).use { phone ->
                    repeat(2) { phone.merge(remote, status) }
                    assertEquals(moved, phone.state.drafts.orphaned.single())
                    assertTrue(phone.state.drafts.waiting.isEmpty())
                    val editor = phone.edit(moved)
                    phone.save(editor, moved.copy(listId = work))
                    assertFails { phone.save(editor, moved.copy(listId = work)) }
                    repeat(2) { phone.merge(remote, status) }
                    val saved = remote.snapshot().items.single()
                    assertEquals(moved.copy(id = saved.id, listId = work), saved)
                }
            }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun idempotentCompletionAndReopen() {
        val document = seed()
        try {
            val id = document.applyCommand(listOf("add", work, "One"))
            document.applyCommand(listOf("complete", id))
            val heads = document.heads.toList()
            document.applyCommand(listOf("complete", id))
            assertEquals(heads, document.heads.toList())
            document.applyCommand(listOf("reopen", id))
            document.applyCommand(listOf("move", id, home))
            val item = document.snapshot().items.single()
            assertEquals(home, item.listId)
            assertFalse(item.completed)
            assertFails { document.applyCommand(listOf("move", id, "bad")) }
            document.startTransaction().use { tx ->
                tx.set(tx.map(ObjectId.ROOT, "todos"), "invalid", "bad")
                tx.commit()
            }
            assertEquals(listOf(item), document.snapshot().items)
            assertEquals(1, document.snapshot().invalidRows)
            assertEquals(listOf("$id\t$home\tfalse\tOne"), document.items())
        } finally { document.free() }
    }

    @Test fun alertHistoryAndTimeZones() {
        val date = LocalDate.of(2026, 3, 8)
        val utc = ZoneId.of("UTC")
        val first = DueDate(date, LocalTime.of(9, 0), "America/Phoenix")
        val second = DueDate(date, LocalTime.of(9, 0))
        val now = first.deadline(utc)!!
        val items = listOf(first, second, DueDate(date), first, first).mapIndexed { i, d ->
            TodoItem(i.toString(), work, "Item", due = d, completed = i == 4)
        }
        assertEquals(now - 7 * 3600000, second.deadline(utc))
        assertEquals(now, schedule(items, now - 1, emptySet(), utc).next)
        assertEquals(0, schedule(items, now, null, utc).missed.size)
        val late = schedule(items, now, emptySet(), utc)
        assertEquals(3, late.missed.size)
        assertTrue(schedule(items, now, late.delivered, utc).missed.isEmpty())
        assertEquals(1, schedule(items.take(1), now, emptySet(), utc).missed.size)
    }

    @Test fun macFeatureNegotiation() {
        assertEquals(HostEvent.UPDATE_MAC, upgradeResult(101, null, null, true))
        assertEquals(HostEvent.UPDATE_MAC, upgradeResult(101, "reminders-v1", null, true))
        assertEquals(HostEvent.UPDATE_MAC, upgradeResult(101, "revocation-v1", null, true))
        assertEquals(HostEvent.CONNECTED, upgradeResult(101, FEATURES, null, true))
        assertEquals(HostEvent.REJECTED, upgradeResult(403, null, null, true))
        assertEquals(HostEvent.REVOKED, upgradeResult(403, null, "1", true))
        assertEquals(HostEvent.OFFLINE, upgradeResult(0, null, null, true))
        assertEquals(47321, endpoint("my-mac").port)
        assertEquals(47322, endpoint("my-mac:47322").port)
        assertFails { endpoint("ws://my-mac") }
        fun message(state: String): ByteArray {
            val buffer = ByteArrayOutputStream()
            CBORFactory().createGenerator(buffer).use {
                it.writeStartObject()
                it.writeStringField("type", "todos-bridge-v1")
                it.writeStringField("documentId", "doc")
                it.writeStringField("state", state)
                it.writeEndObject()
            }
            return buffer.toByteArray()
        }
        assertEquals(HostEvent.ATTENTION, bridgeMessage(message("attention"), "automerge:doc"))
        assertEquals(HostEvent.HEALTHY, bridgeMessage(message("healthy"), "automerge:doc"))
        assertFails { bridgeMessage(message("healthy"), "automerge:other") }
        assertFails { readHeads(byteArrayOf(0x42, 2, 1)) }
    }

    @Test fun utcDeadlineIsIndependentOfDeviceZone() {
        val tokyo = ZoneId.of("Asia/Tokyo")
        for (alias in listOf("UTC", "GMT", "Etc/UTC")) {
            val due = DueDate.parse("2027-03-14T13:00[$alias]")
            assertEquals("2027-03-14T13:00[Etc/UTC]", due.encode())
            assertEquals(java.time.Instant.parse("2027-03-14T13:00:00Z").toEpochMilli(), due.deadline(tokyo))
        }
    }

    @Test fun failedCheckpointDoesNotPublishAndReopenRecoversWholeFile() {
        val directory = Files.createTempDirectory("durability")
        val file = directory.resolve("document/local")
        val remote = seed()
        val flushed = mutableListOf<java.nio.file.Path>()
        var fail = false
        val checkpoint = Checkpoint(file) {
            flushed.add(it)
            if (fail) throw java.io.IOException("flush")
        }
        try {
            Repo.load().use { repo ->
                Replica(file, checkpoint).use { local ->
                    val status = SyncStatus(repo.create().get().url)
                    local.merge(remote, status)
                    assertEquals(listOf(directory, file.parent), flushed)
                    val baseline = local.state
                    assertFailsWith<java.io.IOException> {
                        checkpoint.write { it.writeInt(9); throw java.io.IOException("encode") }
                    }
                    Replica(file).use { assertEquals(baseline, it.state) }
                    val item = TodoItem("", work, "Offline")
                    fail = true
                    assertFailsWith<java.io.IOException> { local.save(local.edit(item), item) }
                    assertEquals(baseline, local.state)
                    assertFailsWith<IllegalStateException> { local.save(local.edit(item), item) }
                    assertTrue(local.needsRecovery)
                    assertFailsWith<IllegalStateException> { local.merge(remote, status) }
                    assertFailsWith<java.io.IOException> { local.retryCheckpoint() }
                    fail = false
                    val visible = Files.readAllBytes(file)
                    // An older checkpoint can have the same heads but different pending metadata.
                    val wrong = visible.clone()
                    java.nio.ByteBuffer.wrap(wrong).putInt(4, 0)
                    Files.write(file, wrong)
                    assertFailsWith<IllegalStateException> { local.retryCheckpoint() }
                    assertTrue(local.needsRecovery)
                    assertEquals(baseline, local.state)
                    Files.write(file, visible)
                    local.retryCheckpoint()
                    assertFalse(local.needsRecovery)
                    assertEquals("Offline", local.state.snapshot.items.single().title)
                    assertFailsWith<IllegalStateException> { local.retryCheckpoint() }
                }
                Replica(file).use {
                    assertEquals(1, it.state.pending)
                    assertEquals("Offline", it.state.drafts.waiting.single().title)
                }
            }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun transientDirectoryFailureRecoversMutationAndChangedMergeOnce() {
        val directory = Files.createTempDirectory("retry")
        val path = directory.resolve("local")
        val remote = seed()
        var failOnce = false
        val checkpoint = Checkpoint(path) {
            if (failOnce) {
                failOnce = false
                throw java.io.IOException("transient")
            }
        }
        try {
            Repo.load().use { repo ->
                val status = SyncStatus(repo.create().get().url)
                Replica(path, checkpoint).use { local ->
                    local.merge(remote, status)
                    val item = TodoItem("", work, "Only once")
                    failOnce = true
                    local.save(local.edit(item), item)
                    val saved = local.state.snapshot.items.single()
                    assertEquals(1, local.state.pending)
                    local.complete(saved.id, true)
                    remote.applyCommand(listOf("add", home, "From Mac"))
                    failOnce = true
                    local.merge(remote, status)
                    assertFalse(failOnce)
                    assertEquals(2, local.state.snapshot.items.size)
                    assertTrue(local.state.drafts.waiting.single().completed)
                    assertEquals(2, local.state.pending)
                    local.delete(saved.id)
                    assertEquals("From Mac", local.state.snapshot.items.single().title)
                    Replica(path).use { assertEquals(local.state, it.state) }
                }
            }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun confirmedAfterRepairWithZeroPendingEdits() {
        val directory = Files.createTempDirectory("repair")
        val file = directory.resolve("local")
        val remote = seed()
        try {
            Repo.load().use { repo ->
                val url = repo.create().get().url
                val status = SyncStatus(url)
                fun confirm() {
                    val buffer = ByteArrayOutputStream()
                    CBORFactory().createGenerator(buffer).use { cbor ->
                        cbor.writeStartObject()
                        cbor.writeStringField("type", "sync")
                        cbor.writeStringField("documentId", url.toString().removePrefix("automerge:"))
                        cbor.writeBinaryField("data", remote.heads.fold(byteArrayOf(0x42, remote.heads.size.toByte())) {
                            bytes, hash -> bytes + hash.bytes
                        })
                        cbor.writeEndObject()
                    }
                    status.receive(buffer.toByteArray())
                }
                Replica(file).use { local ->
                    local.merge(remote, status)
                    val item = TodoItem("", work, "Keep")
                    local.save(local.edit(item), item)
                    remote.startTransaction().use {
                        it.set(it.map(ObjectId.ROOT, "todos"), "invalid", 0)
                        it.commit()
                    }
                    local.merge(remote, status)
                    confirm()
                    assertTrue(local.merge(remote, status))
                    assertEquals(0, local.state.pending)
                    assertEquals(1, local.state.drafts.waiting.size)
                    remote.startTransaction().use {
                        it.delete(it.map(ObjectId.ROOT, "todos"), "invalid")
                        it.commit()
                    }
                    assertFalse(local.merge(remote, status))
                    confirm()
                    assertTrue(local.merge(remote, status))
                    assertTrue(local.state.drafts.waiting.isEmpty())
                    val delivered = local.state
                    local.merge(remote, status)
                    assertSame(delivered, local.state)
                }
                Replica(file).use { assertTrue(it.state.drafts.waiting.isEmpty()) }
            }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun onlyAnExactIncomingHeadSetConfirmsDelivery() {
        val first = seed()
        val second = seed()
        try {
            Repo.load().use { repo ->
                val url = repo.create().get().url
                val status = SyncStatus(url)
                val heads = first.heads + second.heads
                fun receive(type: String, id: String, hashes: Array<org.automerge.ChangeHash>) {
                    val buffer = ByteArrayOutputStream()
                    CBORFactory().createGenerator(buffer).use { cbor ->
                        cbor.writeStartObject()
                        cbor.writeStringField("type", type)
                        cbor.writeStringField("documentId", id)
                        cbor.writeBinaryField("data", hashes.fold(byteArrayOf(0x43, hashes.size.toByte())) {
                            bytes, hash -> bytes + hash.bytes
                        })
                        cbor.writeEndObject()
                    }
                    status.receive(buffer.toByteArray())
                }
                val id = url.toString().removePrefix("automerge:")
                assertFalse(status.synced(heads))
                receive("sync", "other", heads)
                receive("peer", id, heads)
                assertFalse(status.synced(heads))
                receive("request", id, first.heads)
                assertFalse(status.synced(heads))
                receive("sync", id, heads.reversedArray())
                assertTrue(status.synced(heads))
                assertFalse(status.synced(first.heads))
                receive("sync", id, second.heads)
                assertFalse(status.synced(heads))
            }
        } finally {
            first.free()
            second.free()
        }
    }
}
