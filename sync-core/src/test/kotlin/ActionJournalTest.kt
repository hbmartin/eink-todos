package me.haroldmartin.todos.sync

import org.automerge.AmValue
import org.automerge.Document
import org.automerge.ObjectId
import org.automerge.ObjectType
import org.automerge.repo.Repo
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.zip.CRC32
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.Date
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ActionJournalTest {
    private val directory = Files.createTempDirectory("actions")
    private val file = directory.resolve("actions")
    private val local = directory.resolve("local")
    private val work = UUID.randomUUID().toString()
    private val remote = Document()
    private val repo = Repo.load()
    private val status = SyncStatus(repo.create().get().url)
    private var now = 1_000_000L
    private var isJournalBroken = false
    private var isCheckpointBroken = false

    init {
        remote.startTransaction().use { tx ->
            tx.set(ObjectId.ROOT, "schemaVersion", 1)
            val row = tx.set(tx.set(ObjectId.ROOT, "lists", ObjectType.MAP), work, ObjectType.MAP)
            tx.set(row, "name", "Work")
            tx.set(row, "createdAt", Date())
            tx.set(row, "ext", ObjectType.MAP)
            tx.set(ObjectId.ROOT, "todos", ObjectType.MAP)
            tx.commit()
        }
    }

    @AfterTest fun clean() {
        repo.close()
        remote.free()
        directory.toFile().deleteRecursively()
    }

    private fun journal(document: String = "doc", pairing: String = "first") =
        ActionJournal(file, document, pairing) { if (isJournalBroken) throw IOException("full") else it.force(true) }

    // The rename succeeds and the directory sync fails, as in an interrupted save.
    private fun replica() = Replica(local) { if (isCheckpointBroken) throw IOException("flush") }

    // What a new process does with the actions that it finds.
    private fun ActionJournal.replay(phone: Replica, now: Long) = replay(phone, expired(now))

    private fun add(title: String) = remote.applyCommand(listOf("add", work, title))
    private fun Replica.titles() = state.snapshot.items.map { it.title }

    @Test fun eachSwipeKeepsItsOwnDeadlineAcrossRestart() {
        val milk = add("Milk")
        val eggs = add("Eggs")
        val tea = add("Tea")
        replica().use { phone ->
            phone.merge(remote, status)
            val actions = journal()
            actions.record(milk, Change.DELETE, now + 6_000)
            now += 2_000
            actions.record(eggs, Change.DELETE, now + 6_000)
            val undone = actions.record(tea, Change.DELETE, now + 6_000)
            actions.undo(undone)
            actions.replay(phone, now)
            assertEquals(listOf("Eggs", "Milk", "Tea"), phone.titles())
        }
        // Two seconds into the first Undo time, the process stops.
        replica().use { phone ->
            val actions = journal()
            assertEquals(listOf(milk to 1_006_000L, eggs to 1_008_000L), actions.actions.map { it.todo to it.deadline })
            now = 1_006_000
            actions.replay(phone, now)
            assertEquals(listOf("Eggs", "Tea"), phone.titles())
            assertEquals(listOf(eggs), actions.actions.map { it.todo })
        }
        // The second time ends while nothing is running.
        now = 9_000_000
        replica().use { phone ->
            val actions = journal()
            actions.replay(phone, now)
            assertEquals(listOf("Tea"), phone.titles())
            assertEquals(2, phone.state.pending)
            assertTrue(actions.actions.isEmpty())
            actions.confirm()
            repeat(2) {
                val reopened = journal()
                reopened.confirm()
                reopened.replay(phone, now)
                assertTrue(reopened.actions.isEmpty())
                assertEquals(2, phone.state.pending)
            }
        }
    }

    @Test fun timerEndsOnlyItsOwnDeletion() {
        val milk = add("Milk")
        val eggs = add("Eggs")
        val tea = add("Tea")
        replica().use { phone ->
            phone.merge(remote, status)
            val actions = journal()
            val first = actions.record(milk, Change.DELETE, now + 6_000)
            // The clock goes back a minute between the swipes, so the later one has the earlier deadline.
            actions.record(eggs, Change.DELETE, now - 54_000)
            actions.record(tea, Change.COMPLETE)
            actions.replay(phone, setOf(first.id))
            assertEquals(listOf("Eggs", "Tea"), phone.titles())
            assertEquals(listOf(eggs), actions.actions.map { it.todo })
            assertEquals(2, phone.state.pending)
        }
    }

    @Test fun failedWriteLeavesTheEarlierActionsInPlace() {
        val actions = journal()
        val kept = actions.record("milk", Change.DELETE, now)
        isJournalBroken = true
        assertFailsWith<IOException> { actions.record("eggs", Change.COMPLETE) }
        assertFailsWith<IOException> { actions.retire(kept.id) }
        // The rejected changes must not appear after a restart either.
        assertEquals(listOf(kept), actions.actions)
        assertEquals(listOf(kept), journal().actions)
        isJournalBroken = false
        val later = actions.record("eggs", Change.COMPLETE)
        assertEquals(listOf(kept, later), journal().actions)
        actions.retire(kept.id)
        assertEquals(listOf(later), journal().actions)
    }

    @Test fun journalCreatedWhileStorageFailsIsWrittenLater() {
        isJournalBroken = true
        val actions = journal()
        assertFailsWith<IOException> { actions.record("milk", Change.DELETE, now) }
        isJournalBroken = false
        val action = actions.record("milk", Change.DELETE, now)
        assertEquals(listOf(action), journal().actions)
    }

    @Test fun tornRecordIsReplacedByTheNextOne() {
        val first = journal().record("milk", Change.DELETE, now)
        val size = Files.size(file)
        journal().record("eggs", Change.COMPLETE)
        Files.newByteChannel(file, StandardOpenOption.WRITE).use { it.truncate(size + 20) }
        val actions = journal()
        assertEquals(listOf(first), actions.actions)
        val next = actions.record("tea", Change.REOPEN)
        assertEquals(listOf(first, next), journal().actions)
    }

    @Test fun retryAppliesQueuedActionsOnceAfterTheInterruptedSave() {
        val milk = add("Milk")
        val eggs = add("Eggs")
        for (restart in listOf(false, true)) {
            val actions = journal()
            val phone = replica()
            phone.merge(remote, status)
            isCheckpointBroken = true
            assertFailsWith<IOException> {
                val item = TodoItem("", work, "Saved $restart")
                phone.save(phone.edit(item), item)
            }
            // The journal still accepts changes. A repeated tap adds nothing.
            val target = if (restart) eggs else milk
            val done = actions.record(target, Change.COMPLETE)
            assertEquals(done, actions.record(target, Change.COMPLETE))
            actions.record(target, Change.DELETE, now + 6_000)
            repeat(2) {
                assertFailsWith<IOException> { phone.retryCheckpoint() }
                assertFailsWith<IllegalStateException> { actions.replay(phone, now) }
            }
            assertEquals(2, actions.actions.size)
            isCheckpointBroken = false
            val open = if (restart) phone.close().let { replica() } else phone.apply { retryCheckpoint() }
            val current = if (restart) journal() else actions
            open.use {
                repeat(3) { current.replay(open, now) }
                assertTrue(open.state.snapshot.items.single { it.id == target }.completed)
                assertEquals(1, open.titles().count { it == "Saved $restart" })
                val pending = open.state.pending
                repeat(3) { current.replay(open, now + 6_000) }
                assertTrue(open.state.snapshot.items.none { it.id == target })
                assertEquals(pending + 1, open.state.pending)
                assertTrue(current.actions.isEmpty())
                open.merge(remote, status)
            }
        }
    }

    @Test fun crashBetweenTheDocumentAndTheJournalChangesNothingTwice() {
        val milk = add("Milk")
        val eggs = add("Eggs")
        fun Replica.completedAt(): Date {
            merge(remote, status)
            val row = remote.map(remote.map(ObjectId.ROOT, "todos"), milk)
            return (remote.get(row, "completedAt").get() as AmValue.Timestamp).value
        }
        replica().use { phone ->
            phone.merge(remote, status)
            val actions = journal()
            actions.record(milk, Change.COMPLETE)
            isJournalBroken = true
            assertFailsWith<IOException> { actions.replay(phone, now) }
            assertEquals(1, phone.state.pending)
        }
        isJournalBroken = false
        Thread.sleep(5)
        val before = replica().use { it.completedAt() }
        replica().use { phone ->
            val actions = journal()
            assertEquals(listOf(milk), actions.actions.map { it.todo })
            actions.replay(phone, now)
            assertEquals(1, phone.state.pending)
            assertEquals(before, phone.completedAt())
            assertTrue(journal().actions.isEmpty())

            actions.record(eggs, Change.DELETE, now)
            isJournalBroken = true
            assertFailsWith<IOException> { actions.replay(phone, now) }
            isJournalBroken = false
            assertEquals(2, phone.state.pending)
            actions.replay(phone, now)
            assertEquals(2, phone.state.pending)
            assertEquals(listOf("Milk"), phone.titles())
        }
    }

    @Test fun actionStaysUntilItsVisibleChangeIsDurable() {
        val milk = add("Milk")
        replica().use { it.merge(remote, status) }
        // Storage fails after the replay has confirmed the earlier checkpoint.
        var flushes = 1
        Replica(local) { if (--flushes < 0) throw IOException("flush") }.use { phone ->
            val actions = journal()
            actions.record(milk, Change.COMPLETE)
            assertFailsWith<IOException> { actions.replay(phone, now) }
        }
        isCheckpointBroken = true
        // The next process sees the change, but its directory entry was never flushed.
        replica().use { phone ->
            val actions = journal()
            assertTrue(phone.state.snapshot.items.single().completed)
            repeat(2) { assertFailsWith<IOException> { actions.replay(phone, now) } }
            assertEquals(listOf(milk), journal().actions.map { it.todo })
            isCheckpointBroken = false
            actions.replay(phone, now)
            assertTrue(journal().actions.isEmpty())
            assertEquals(1, phone.state.pending)
        }
    }

    @Test fun missingTargetsAndUnlistedRowsNeedNothing() {
        val milk = add("Milk")
        replica().use { phone ->
            phone.merge(remote, status)
            val actions = journal()
            actions.record(UUID.randomUUID().toString(), Change.DELETE, now)
            actions.record(UUID.randomUUID().toString(), Change.COMPLETE)
            actions.record(milk, Change.COMPLETE)
            remote.startTransaction().use {
                it.delete(it.map(ObjectId.ROOT, "lists"), work)
                it.commit()
            }
            phone.merge(remote, status)
            actions.replay(phone, now)
            assertEquals(0, phone.state.pending)
            assertFalse(phone.state.snapshot.items.single().completed)
            assertTrue(actions.actions.isEmpty())
        }
    }

    @Test fun swipedAdditionStaysDeletedWhenItsListDisappears() {
        replica().use { phone ->
            phone.merge(remote, status)
            val item = TodoItem("", work, "Milk")
            phone.save(phone.edit(item), item)
            phone.merge(remote, status)
            val actions = journal()
            actions.record(phone.state.snapshot.items.single().id, Change.DELETE, now + 6_000)
            remote.startTransaction().use {
                it.delete(it.map(ObjectId.ROOT, "lists"), work)
                it.commit()
            }
            phone.merge(remote, status)
            assertEquals("Milk", phone.state.drafts.orphaned.single().title)
            actions.replay(phone, now + 6_000)
            assertTrue(phone.state.drafts.orphaned.isEmpty())
            repeat(2) { phone.merge(remote, status) }
            assertTrue(remote.snapshot().items.isEmpty())
        }
        replica().use { assertTrue(it.state.drafts.orphaned.isEmpty()) }
    }

    @Test fun renewalReadsOnlyAnUnambiguousOwnerWithoutModifyingTheJournal() {
        journal().confirm()
        val proof = Files.readAllBytes(file)
        assertEquals("doc", ActionJournal.recoveryDocument(file, "first"))
        assertEquals(null, ActionJournal.recoveryDocument(file, "other"))
        assertTrue(proof.contentEquals(Files.readAllBytes(file)))
        Files.write(file, confirmation("second", "first"), StandardOpenOption.APPEND)
        assertEquals(null, ActionJournal.recoveryDocument(file, "first"))
        Files.write(file, proof + byteArrayOf(0))
        assertEquals(null, ActionJournal.recoveryDocument(file, "first"))
        Files.delete(file)
        journal().record("tea", Change.COMPLETE)
        assertEquals("doc", ActionJournal.recoveryDocument(file, "first"))
    }

    @Test fun actionsBelongToOneDocumentAndPairing() {
        val milk = add("Milk")
        journal().record(milk, Change.DELETE, now)
        assertTrue(journal(document = "other").apply { confirm() }.actions.isEmpty())
        // Only a confirmed open of the new document or pairing can retire old actions.
        assertTrue(journal().actions.isEmpty())
        journal().record(milk, Change.DELETE, now)
        assertTrue(journal(pairing = "second").apply { confirm() }.actions.isEmpty())
        assertTrue(journal().actions.isEmpty())
        val actions = journal()
        actions.record(milk, Change.DELETE, now)
        actions.clear()
        assertTrue(actions.actions.isEmpty())
        assertTrue(journal().actions.isEmpty())
        // A failed clear still cannot carry the action into the next pairing.
        actions.record(milk, Change.DELETE, now)
        isJournalBroken = true
        actions.clear()
        assertTrue(journal(pairing = "second").actions.isEmpty())
    }

    @Test fun interruptedForceRollsBackBothSwipeAndUndo() {
        val milk = add("Milk")
        val eggs = add("Eggs")
        val kept = journal().record(milk, Change.DELETE, now)
        val original = Files.readAllBytes(file)
        for (interruptAt in 1..2) {
            for (undo in listOf(false, true)) {
                var remaining = interruptAt
                val actions = ActionJournal(file, "doc", "first") { channel ->
                    if (--remaining == 0) Thread.currentThread().interrupt()
                    try {
                        channel.force(true)
                    } finally {
                        Thread.interrupted()
                    }
                }
                assertFailsWith<IOException> {
                    if (undo) actions.undo(kept) else actions.record(eggs, Change.DELETE, now)
                }
                assertFalse(actions.uncertain)
                assertTrue(original.contentEquals(Files.readAllBytes(file)))
                assertEquals(listOf(kept), journal().actions)
            }
        }
        replica().use { phone ->
            phone.merge(remote, status)
            journal().replay(phone, now)
            assertEquals(listOf("Eggs"), phone.titles())
        }
    }

    @Test fun failedRollbackFreezesFurtherActionsAndReplay() {
        val kept = journal().record("milk", Change.DELETE, now)
        val actions = ActionJournal(file, "doc", "first", rollback = { throw IOException("rollback") }) {
            throw IOException("flush")
        }
        val failure = assertFailsWith<IOException> { actions.retire(kept.id) }
        assertEquals("rollback", failure.suppressed.single().message)
        assertTrue(actions.uncertain)
        assertFailsWith<IOException> { actions.record("eggs", Change.COMPLETE) }
        replica().use { assertFailsWith<IOException> { actions.replay(it, now) } }
        assertEquals(listOf(kept), journal().actions)
    }

    @Test fun completionCancelsOnlyTheMatchingSwipeAndLaterSwipesStillWork() {
        val milk = add("Milk")
        val eggs = add("Eggs")
        replica().use { phone ->
            phone.merge(remote, status)
            val actions = journal()
            actions.record(milk, Change.COMPLETE)
            actions.record(milk, Change.DELETE, now + 6_000)
            actions.record(eggs, Change.DELETE, now + 6_000)
            actions.record(milk, Change.COMPLETE)
            journal().replay(phone, now + 7_000)
            assertEquals(listOf("Milk"), phone.titles())
            assertTrue(phone.state.snapshot.items.single().completed)
            assertEquals(2, phone.state.pending)
            journal().record(milk, Change.DELETE, now)
            journal().replay(phone, now)
            assertTrue(phone.titles().isEmpty())
        }
    }

    @Test fun confirmCheckpointEvenWithNoEligibleAction() {
        val id = add("Milk")
        replica().use { it.merge(remote, status) }
        replica().use { phone ->
            val actions = journal()
            isCheckpointBroken = true
            assertFailsWith<IOException> { actions.replay(phone, now) }
            actions.record(id, Change.DELETE, now + 6_000)
            assertFailsWith<IOException> { actions.replay(phone, now) }
            isCheckpointBroken = false
            actions.replay(phone, now)
            assertTrue("Milk" in phone.titles())
        }
    }

    @Test fun corruptMiddleRecordDoesNotHideUndoOrAuthorizeAnotherAction() {
        val milk = add("Milk")
        val eggs = add("Eggs")
        val tea = add("Tea")
        val bread = add("Bread")
        val actions = journal()
        val canceled = actions.record(milk, Change.DELETE, now)
        val checksum = Files.size(file).toInt() + 3 * Int.SIZE_BYTES
        actions.record(eggs, Change.DELETE, now)
        actions.undo(canceled)
        val done = actions.record(tea, Change.COMPLETE)
        val skip = actions.record(bread, Change.DELETE, now)
        val damaged = Files.readAllBytes(file)
        damaged[checksum] = (damaged[checksum].toInt() xor 1).toByte()
        Files.write(file, damaged)
        replica().use { phone ->
            phone.merge(remote, status)
            val broken = journal()
            assertTrue(broken.needsReview)
            assertTrue(broken.actions.isEmpty())
            assertEquals(listOf(done, skip), broken.candidates)
            assertFailsWith<IOException> { broken.replay(phone, now) }
            assertFailsWith<IOException> { broken.record(tea, Change.COMPLETE) }
            assertFailsWith<IllegalArgumentException> { broken.recover(setOf(canceled.id)) }
            assertTrue(damaged.contentEquals(Files.readAllBytes(file)))
            assertEquals(0, phone.state.pending)
            broken.recover(setOf(done.id))
            repeat(2) { journal().replay(phone, now) }
            assertEquals(setOf("Milk", "Eggs", "Tea", "Bread"), phone.titles().toSet())
            assertTrue(phone.state.snapshot.items.single { it.id == tea }.completed)
            assertEquals(1, phone.state.pending)
        }
        val archive = directory.toFile().listFiles()!!.single { it.name.startsWith("actions.archive-") }
        assertTrue(damaged.contentEquals(archive.readBytes()))
        journal().clear()
        assertFalse(archive.exists())
        assertTrue(journal(pairing = "second").actions.isEmpty())
    }

    @Test fun unknownBoundariesRequireReviewEvenWhenNothingCanBeRecovered() {
        for (damaged in listOf(byteArrayOf(1, 2), ByteArray(12), ByteArray(35) { 127 })) {
            Files.write(file, damaged)
            val actions = journal()
            assertTrue(actions.needsReview)
            assertTrue(actions.candidates.isEmpty())
            assertTrue(damaged.contentEquals(Files.readAllBytes(file)))
            actions.recover(emptySet())
            assertTrue(journal().actions.isEmpty())
            assertFalse(journal().needsReview)
        }
    }

    @Test fun restartSeesOriginalOrOnlyApprovedActionsAtEveryRecoveryBoundary() {
        val milk = add("Milk")
        val eggs = add("Eggs")
        val a = journal()
        val approved = a.record(milk, Change.DELETE, now + 6000)
        a.record(eggs, Change.DELETE, now)
        Files.write(file, byteArrayOf(1), StandardOpenOption.APPEND)
        val original = Files.readAllBytes(file)
        for (boundary in 1..4) {
            var count = 0
            val interrupted = ActionJournal(file, "doc", "first", syncDirectory = {
                if (++count == boundary) throw IOException("crash at directory sync")
            })
            assertFailsWith<IOException> { interrupted.recover(setOf(approved.id)) }
            if (boundary < 4) {
                assertTrue(original.contentEquals(Files.readAllBytes(file)))
                assertTrue(journal().needsReview)
                // Start each injection before the backup has been created.
                directory.toFile().listFiles()!!.filter { it.name.startsWith("actions.archive-") }.forEach { it.delete() }
            }
        }
        replica().use { phone ->
            phone.merge(remote, status)
            repeat(2) { journal().replay(phone, now) }
            assertEquals(listOf("Eggs"), phone.titles())
            assertEquals(1, phone.state.pending)
        }
    }

    // Encode the exact unversioned records written by PR #8, independently of the new writer.
    private fun legacy(out: DataOutputStream, id: String, todo: String?, change: Change = Change.DELETE) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.writeInt(if (todo == null) 2 else 1)
            it.writeUTF(id)
            if (todo != null) {
                it.writeUTF("doc")
                it.writeUTF("first")
                it.writeUTF(todo)
                it.writeUTF(change.name)
                it.writeBoolean(change == Change.DELETE)
                if (change == Change.DELETE) it.writeLong(now)
            }
        }
        val payload = bytes.toByteArray()
        out.writeInt(payload.size)
        out.writeInt(CRC32().apply { update(payload) }.value.toInt())
        out.write(payload)
    }

    @Test fun legacyAndNewRecordsHonorLaterIntentWithoutCrossingPairings() {
        val milk = add("Milk")
        val tea = add("Tea")
        val eggs = add("Eggs")
        DataOutputStream(Files.newOutputStream(file)).use {
            legacy(it, "a", milk)
            legacy(it, "b", milk, Change.COMPLETE)
            legacy(it, "c", tea, Change.COMPLETE)
            legacy(it, "d", tea)
            legacy(it, "e", eggs)
            legacy(it, "e", null)
        }
        assertEquals(listOf("b", "c", "d"), journal().actions.map { it.id })
        journal().record(eggs, Change.COMPLETE)
        replica().use { phone ->
            phone.merge(remote, status)
            journal().replay(phone, now)
            assertEquals(setOf("Milk", "Eggs"), phone.titles().toSet())
            assertTrue(phone.state.snapshot.items.all { it.completed })
        }
    }

    @Test fun legacyDamageBeforeUndoRequiresReviewAndSuppressesCanceledDelete() {
        DataOutputStream(Files.newOutputStream(file)).use {
            legacy(it, "a", "milk")
            legacy(it, "b", "eggs")
            legacy(it, "a", null)
            legacy(it, "c", "tea", Change.COMPLETE)
        }
        val bytes = Files.readAllBytes(file)
        val second = java.nio.ByteBuffer.wrap(bytes).int + 8
        bytes[second + 4] = (bytes[second + 4].toInt() xor 1).toByte()
        Files.write(file, bytes)
        assertEquals(listOf("c"), journal().candidates.map { it.id })
        assertTrue(journal(pairing = "other").candidates.isEmpty())
        java.nio.ByteBuffer.wrap(bytes).putInt(second, 60_000)
        Files.write(file, bytes)
        assertTrue(journal().needsReview)
        assertTrue(journal().actions.isEmpty())
    }

    @Test fun bothUndoFlushesProtectOnlyTheCanceledSwipeIfRollbackFails() {
        for (flushAt in 1..2) for (rollbackAt in 1..2) {
            val fresh = journal()
            fresh.confirm()
            val swipe = fresh.record("milk", Change.DELETE, now + 1)
            val other = fresh.record("tea", Change.DELETE, now + 1)
            var flushes = 0
            var rollbacks = 0
            val broken = ActionJournal(file, "doc", "first", rollback = {
                if (++rollbacks == rollbackAt) throw IOException("rollback")
                it.force(true)
            }) {
                if (++flushes == flushAt) throw IOException("flush")
                it.force(true)
            }
            assertFailsWith<IOException> { broken.undo(swipe) }
            assertTrue(broken.uncertain)
            for (at in listOf(now, now + 10)) {
                val reopened = journal()
                reopened.confirm()
                assertEquals(listOf(other), reopened.actions)
                assertEquals(if (at == now) emptySet() else setOf(other.id), reopened.expired(at))
            }
            val later = journal().record("milk", Change.DELETE, now)
            assertEquals(listOf(other, later), journal().actions)
            journal().clear()
        }
    }

    @Test fun partialUndoRequiresReviewUnlessTheEntireCheckedIdentitySurvives() {
        val milk = journal().record("milk", Change.DELETE, now)
        val original = Files.readAllBytes(file)
        val undo = milk.undoFrame()
        for (length in 1..undo.size) {
            Files.write(file, original + undo.copyOf(length))
            val reopened = journal()
            if (length < undo.size - COMMIT_BYTES) {
                assertTrue(reopened.needsReview)
                assertEquals(listOf(milk), reopened.candidates)
            } else {
                assertFalse(reopened.needsReview)
                assertTrue(reopened.actions.isEmpty())
                val next = reopened.record("tea", Change.COMPLETE)
                assertEquals(listOf(next), journal().actions)
            }
        }
        for (other in listOf(milk.copy(document = "other"), milk.copy(pairing = "later"))) {
            Files.write(file, original + other.undoFrame())
            assertEquals(listOf(milk), journal().actions)
        }
        Files.write(file, original + undo.copyOf().also { it[it.lastIndex] = 0 })
        assertTrue(journal().needsReview)
        assertTrue(journal().candidates.isEmpty())
        Files.write(file, original + milk.copy(todo = "tea").undoFrame())
        assertTrue(journal().needsReview)
        // Ordinary records still require a commit even if the entire body is readable.
        val partial = milk.copy(id = "other", change = Change.COMPLETE, deadline = null).frame()
        Files.write(file, original + partial.copyOf(partial.size - COMMIT_BYTES))
        assertEquals(listOf(milk), journal().actions)
    }

    private fun offline(document: String = "doc", pairing: String = "first") =
        ActionJournal(file, document, pairing, syncDirectory = { throw IOException("directory") })

    @Test fun onlyConfirmedJournalForSavedOwnerAcceptsCompletionsWhileDirectoryIsUnavailable() {
        assertFailsWith<IOException> { offline().confirm() }
        journal().confirm(pairingSaved = false)
        assertFailsWith<IOException> { offline().confirm() }
        journal().confirm()
        assertFailsWith<IOException> { offline().confirm(pairingSaved = false) }
        assertFailsWith<IOException> { offline("other").confirm() }
        assertFailsWith<IOException> { offline(pairing = "second").confirm() }
        val paused = offline()
        paused.confirm()
        assertTrue(paused.directoryPending)
        val milk = paused.record("milk", Change.COMPLETE)
        assertEquals(milk, paused.record("milk", Change.COMPLETE))
        assertFailsWith<IOException> { paused.record("tea", Change.DELETE, now) }
        replica().use { phone -> assertFailsWith<IOException> { paused.replay(phone, now) } }
        var fail = true
        val failed = ActionJournal(file, "doc", "first", syncDirectory = { throw IOException("directory") }) {
            if (fail) throw IOException("file")
            it.force(true)
        }
        assertEquals("file", assertFailsWith<IOException> { failed.confirm() }.message)
        fail = false
        failed.confirm()
        fail = true
        assertFailsWith<IOException> { failed.record("tea", Change.COMPLETE) }
        assertEquals(listOf(milk), journal().actions)
        // Replacing the queue with just the accepted actions cannot transfer proof.
        Files.write(file, milk.frame())
        assertFailsWith<IOException> { failed.record("milk", Change.COMPLETE) }
        assertTrue(failed.uncertain)
        Files.delete(file)
        assertFailsWith<IOException> { paused.record("tea", Change.COMPLETE) }
        assertTrue(Files.notExists(file))
    }

    @Test fun duplicateTapsDuringDirectoryFailurePreserveTheOriginalCompletionTime() {
        val milk = add("Milk")
        val eggs = add("Eggs")
        replica().use { it.merge(remote, status) }
        journal().confirm()
        repeat(2) {
            val paused = offline()
            paused.confirm()
            for (id in listOf(milk, eggs)) paused.record(id, Change.COMPLETE)
            assertEquals(2, paused.actions.size)
        }
        fun recover(): List<Date> = replica().use { phone ->
            val actions = journal()
            actions.confirm()
            actions.replay(phone, now)
            assertEquals(2, phone.state.pending)
            phone.merge(remote, status)
            listOf(milk, eggs).map { id ->
                val row = remote.map(remote.map(ObjectId.ROOT, "todos"), id)
                (remote.get(row, "completedAt").get() as AmValue.Timestamp).value
            }
        }
        val saved = recover()
        Thread.sleep(5)
        assertEquals(saved, recover())
    }

    @Test fun approvedReplacementCannotBorrowProofFromDamagedOriginal() {
        val actions = journal()
        actions.confirm()
        val approved = actions.record("milk", Change.COMPLETE)
        Files.write(file, byteArrayOf(0), StandardOpenOption.APPEND)
        assertFailsWith<IOException> { offline().confirm() }
        journal().recover(setOf(approved.id))
        assertFailsWith<IOException> { offline().confirm() }
        assertEquals(listOf(approved), journal().actions)
        journal().confirm()
        assertTrue(offline().apply { confirm() }.directoryPending)
    }

    private fun failFlush(at: Int, failRollback: Boolean = false): ActionJournal {
        var count = 0
        return ActionJournal(file, "doc", "first", rollback = {
            if (failRollback) throw IOException("rollback")
            it.force(true)
        }) {
            if (++count == at) throw IOException("full")
            it.force(true)
        }
    }

    @Test fun optionalProofCanWaitOnlyWhenTheOriginalQueueIsVerified() {
        for (flush in 2..3) {
            Files.write(file, byteArrayOf())
            val empty = failFlush(flush)
            empty.confirm()
            assertTrue(empty.actions.isEmpty())
            assertFalse(empty.uncertain)
            assertEquals(0L, Files.size(file))
            assertFailsWith<IOException> { offline().confirm() }

            val uncertain = failFlush(flush, failRollback = true)
            assertFailsWith<IOException> { uncertain.confirm() }
            assertTrue(uncertain.uncertain)
            assertFailsWith<IOException> { uncertain.record("milk", Change.COMPLETE) }
        }
        // The initial file flush and directory barrier are still mandatory.
        assertFailsWith<IOException> { failFlush(1).confirm() }
        assertFailsWith<IOException> { offline().confirm() }
        journal().confirm()
        assertTrue(offline().apply { confirm() }.directoryPending)
    }

    @Test fun interruptedMigrationAndCompactionDoNotResurrectLegacySwipe() {
        DataOutputStream(Files.newOutputStream(file)).use { legacy(it, "first", "milk") }
        val swipe = journal().actions.single()
        assertFailsWith<IOException> { offline().confirm() }
        // The journal itself is confirmed. A rejected proof does not block the swipe.
        val migrated = failFlush(2)
        migrated.confirm()
        assertEquals(listOf(swipe), migrated.actions)
        assertEquals(listOf(swipe), journal().actions)
        assertFailsWith<IOException> { offline().confirm() }
        val current = journal()
        current.confirm()
        current.undo(swipe)
        val paused = offline()
        paused.confirm()
        assertTrue(paused.actions.isEmpty())
        // Fail the flush after truncating the empty migrated queue, before writing proof.
        assertFailsWith<IOException> { failFlush(2).confirm() }
        assertFailsWith<IOException> { offline().confirm() }
        journal().confirm()
        val ready = offline()
        ready.confirm()
        assertTrue(ready.actions.isEmpty())
        val next = ready.record("tea", Change.COMPLETE)
        val confirmed = journal()
        confirmed.confirm()
        confirmed.retire(next.id)
        assertTrue(offline().apply { confirm() }.actions.isEmpty())
    }

    @Test fun retryChecksForLossEvenWhenNothingTriedToAppend() {
        val installed = journal()
        installed.confirm()
        val swipe = installed.record("milk", Change.DELETE, now + 100)
        var blocked = true
        val paused = ActionJournal(file, "doc", "first", syncDirectory = {
            if (blocked) throw IOException("directory")
        })
        paused.confirm()
        val tea = paused.record("tea", Change.COMPLETE)
        val eggs = paused.record("eggs", Change.REOPEN)
        Files.delete(file)
        assertFailsWith<IOException> { paused.restoreMissing(null) }
        assertTrue(Files.notExists(file))
        blocked = false
        paused.restoreMissing(null)
        assertFailsWith<IOException> { offline().confirm() }
        val reopened = journal()
        reopened.confirm()
        assertEquals(listOf(swipe, tea, eggs), reopened.actions)
        assertEquals(setOf(swipe.id), reopened.expired(now + 100))
    }

    @Test fun retryCannotRestoreUnverifiedCandidatesWhenADamagedFileDisappears() {
        journal().record("milk", Change.DELETE, now)
        Files.write(file, byteArrayOf(0), StandardOpenOption.APPEND)
        val damaged = journal()
        assertTrue(damaged.candidates.isNotEmpty())
        Files.delete(file)
        damaged.restoreMissing(null)
        assertTrue(Files.notExists(file))
    }

    @Test fun onlyRetryCanRestoreAVanishedJournalWithoutTheCanceledSwipeOrOldProof() {
        val actions = journal()
        actions.confirm()
        val milk = actions.record("milk", Change.DELETE, now)
        val tea = actions.record("tea", Change.DELETE, now + 5_000)
        val eggs = actions.record("eggs", Change.COMPLETE)
        Files.delete(file)
        assertFailsWith<IOException> { actions.undo(milk) }
        assertTrue(actions.uncertain && Files.notExists(file))
        assertFailsWith<IOException> { actions.record("tea", Change.COMPLETE) }
        actions.restoreMissing(milk)
        assertFailsWith<IOException> { offline().confirm() }
        val reopened = journal()
        reopened.confirm()
        assertEquals(listOf(tea, eggs), reopened.actions)
        assertTrue(reopened.expired(now).isEmpty())
        reopened.undo(tea)
        // A late Retry must never overwrite a file that has returned.
        actions.restoreMissing(milk)
        assertEquals(listOf(eggs), journal().actions)
    }
}
