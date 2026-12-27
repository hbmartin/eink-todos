package me.haroldmartin.einktodos

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.runBlocking
import me.haroldmartin.todos.sync.TodoItem
import me.haroldmartin.todos.sync.applyCommand
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/** Swipes and queued completions when the process stops or storage fails. */
@RunWith(AndroidJUnit4::class)
class SavedActionsTest {
    private lateinit var phone: Sandbox

    @Before fun open() {
        phone = Sandbox()
    }

    @After fun close() {
        if (::phone.isInitialized) phone.close()
    }

    private fun titles() = phone.state.items.map { it.title }
    private fun isCompleted(todo: TodoItem) = phone.state.items.single { it.id == todo.id }.completed
    private fun ScreenState.undoable() = removing.filter { it.isUndoable }.map { it.todo.title }

    private fun swipe(todo: TodoItem) {
        phone.repository.remove(todo)
        phone.await { state -> state.removing.any { it.todo.id == todo.id } }
    }

    private fun undo(todo: TodoItem) {
        phone.repository.undo(phone.state.removing.single { it.todo.id == todo.id })
    }

    private fun retry() {
        phone.isCheckpointBroken = false
        phone.repository.retryLocalSave()
        phone.await { !it.isSaveBlocked }
    }

    @Test fun swipesKeepTheirUndoTimeWhenTheProcessStops() {
        val milk = phone.add("Milk")
        val eggs = phone.add("Eggs")
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        swipe(milk)
        phone.now += 2_000
        swipe(eggs)
        swipe(tea)
        undo(tea)
        phone.await { it.undoable() == listOf("Milk", "Eggs") }

        // Two seconds into the first Undo time.
        phone.start()
        assertEquals(listOf("Milk", "Eggs"), phone.state.undoable())
        assertEquals(setOf("Milk", "Eggs", "Tea"), titles().toSet())
        assertEquals(0, phone.state.local.pending)

        // Milk's time ends while the app is stopped. Half a second remains for Eggs.
        phone.now += 5_500
        phone.start()
        assertEquals(1, phone.state.local.pending)
        assertFalse("Milk" in titles())
        phone.await { it.local.pending == 2 }
        assertEquals(listOf("Tea"), titles())

        // Nothing is left to do or to offer.
        repeat(2) {
            phone.start()
            assertEquals(2, phone.state.local.pending)
            assertEquals(listOf("Tea"), titles())
            assertTrue(phone.state.removing.isEmpty())
        }
    }

    // The clock can change while two swipes wait. Each one still gets its own six seconds.
    @Test fun clockChangeDoesNotEndAnotherUndoEarly() {
        val milk = phone.add("Milk")
        val eggs = phone.add("Eggs")
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        swipe(milk)
        Thread.sleep(3_000)
        phone.now -= 60_000
        swipe(eggs)
        assertTrue("Eggs" in phone.await { it.local.pending == 1 }.undoable())
        undo(eggs)
        phone.await { it.removing.isEmpty() }
        assertEquals(setOf("Eggs", "Tea"), titles().toSet())

        swipe(eggs)
        Thread.sleep(3_000)
        swipe(tea)
        phone.now += 3_600_000
        assertTrue("Tea" in phone.await { it.local.pending == 2 }.undoable())
        assertEquals(listOf("Tea"), titles())
        phone.await { it.local.pending == 3 }
    }

    // A swipe recorded under an ID that is not on disk would be lost at the next start.
    @Test fun swipeIsNotAcceptedUntilItsPairingIdIsSaved() {
        val milk = phone.add("Milk")
        phone.install()
        val directory = phone.target.dataDir.resolve("shared_prefs")
        assertTrue(directory.setWritable(false))
        try {
            phone.start()
            phone.repository.remove(milk)
            phone.await { it.problem?.contains("Could not remove “Milk”") == true }
            assertTrue(phone.state.removing.isEmpty())
        } finally {
            assertTrue(directory.setWritable(true))
        }
        swipe(milk)
        assertTrue("pairing-id" in directory.resolve("sync.xml").readText())
    }

    @Test fun changeIsNotAcceptedUntilItIsRecorded() {
        val milk = phone.add("Milk")
        val eggs = phone.add("Eggs")
        phone.install()
        phone.start()
        phone.isJournalBroken = true
        phone.repository.remove(milk)
        phone.await { it.problem?.contains("Could not remove “Milk”") == true }
        assertTrue(phone.state.removing.isEmpty())

        phone.isJournalBroken = false
        swipe(milk)
        phone.isJournalBroken = true
        undo(milk)
        phone.await { it.problem?.contains("Could not undo") == true }
        assertEquals(listOf("Milk"), phone.state.undoable())
        phone.isJournalBroken = false
        undo(milk)
        phone.await { it.removing.isEmpty() }

        phone.interruptSave("Bread")
        phone.isJournalBroken = true
        assertFalse(runBlocking { phone.repository.complete(eggs.id, true) })
        assertTrue(phone.state.problem?.contains("Could not record the change") == true)
        phone.isJournalBroken = false
        retry()
        assertFalse(isCompleted(eggs))
        phone.start()
        assertEquals(1, phone.state.local.pending)
        assertEquals(setOf("Milk", "Eggs", "Bread"), titles().toSet())
    }

    @Test fun failedRecoveryKeepsQueuedActionsForTheNextRetry() {
        val milk = phone.add("Milk")
        val eggs = phone.add("Eggs")
        phone.install()
        phone.start()
        phone.interruptSave("Bread")
        repeat(2) { assertTrue(runBlocking { phone.repository.complete(milk.id, true) }) }
        swipe(eggs)
        phone.now += 6_000

        // A restart does not count as recovery while storage still fails.
        for (restart in listOf(false, true)) {
            if (restart) phone.start()
            repeat(2) {
                phone.repository.retryLocalSave()
                phone.await { it.problem?.startsWith("Still unable to save") == true }
            }
            // The Undo time still ends, but the deletion has to wait.
            phone.await { it.undoable().isEmpty() }
            assertTrue(phone.state.isSaveBlocked)
            assertEquals(listOf("Eggs"), phone.state.removing.map { it.todo.title })
        }
        repeat(2) { retry() }
        assertTrue(isCompleted(milk))
        assertEquals(setOf("Milk", "Bread"), titles().toSet())
        assertEquals(3, phone.state.local.pending)
        phone.start()
        assertEquals(3, phone.state.local.pending)
        assertTrue(phone.state.removing.isEmpty())
    }

    @Test fun unpairForgetsAcceptedActionsAndKeepsSavedEdits() {
        val milk = phone.add("Milk")
        val eggs = phone.add("Eggs")
        phone.install()
        phone.start()
        assertTrue(runBlocking { phone.repository.complete(eggs.id, true) })
        swipe(milk)
        phone.repository.unpair()
        phone.await { !it.isPaired }
        phone.now += 60_000

        // Pair with the same document again.
        phone.install()
        phone.start()
        assertEquals(setOf("Milk", "Eggs"), titles().toSet())
        assertTrue(isCompleted(eggs))
        assertEquals(1, phone.state.local.pending)
        assertTrue(phone.state.removing.isEmpty())
    }

    @Test fun actionsNeverReachAnotherDocument() {
        val milk = phone.add("Milk")
        phone.install()
        phone.start()
        swipe(milk)
        phone.kill()
        phone.otherDocument()
        phone.now += 60_000
        phone.start()
        assertTrue(phone.state.removing.isEmpty())
        phone.install()
        phone.start()
        assertEquals(listOf("Milk"), titles())
        assertEquals(0, phone.state.local.pending)
    }

    @Test fun restartConfirmsCheckpointEvenBeforeAnyActionIsDue() {
        val milk = phone.add("Milk")
        phone.install()
        phone.start()
        phone.interruptSave("Bread")
        phone.start()
        assertTrue(phone.state.isSaveBlocked)
        assertEquals(SavePause.CHECKPOINT, phone.state.pause)
        swipe(milk)
        phone.start()
        assertTrue(phone.state.isSaveBlocked)
        assertEquals(listOf("Milk"), phone.state.undoable())
        retry()
        undo(milk)
        phone.await { it.removing.isEmpty() }
        phone.start()
        assertEquals(setOf("Milk", "Bread"), titles().toSet())
        assertEquals(1, phone.state.local.pending)
    }

    @Test fun staleUndoCannotCancelANewerSwipeOnTheSameTodo() {
        val milk = phone.add("Milk")
        val eggs = phone.add("Eggs")
        phone.install()
        phone.start()
        swipe(milk)
        val old = phone.state.removing.single()
        phone.repository.undo(old)
        phone.await { it.removing.isEmpty() }
        swipe(milk)
        phone.repository.undo(old)
        swipe(eggs) // A later operation on the same dispatcher has finished.
        assertEquals(listOf("Milk", "Eggs"), phone.state.undoable())
        phone.now += 9_000
        phone.start()
        assertTrue(titles().isEmpty())
    }

    @Test fun failedUndoStopsOfferingRetryWhenTheSwipeExpires() {
        val milk = phone.add("Milk")
        phone.install()
        phone.start()
        swipe(milk)
        phone.isJournalBroken = true
        undo(milk)
        phone.await { it.problem?.contains("Could not undo") == true }
        phone.isJournalBroken = false
        val saved = phone.await { it.items.isEmpty() && it.removing.isEmpty() }
        assertEquals(null, saved.problem)
    }

    @Test fun reviewApprovalReplacesAnActiveSwipeTimer() {
        val milk = phone.add("Milk")
        val eggs = phone.add("Eggs")
        phone.install()
        phone.start()
        swipe(milk)
        val first = phone.actions.readBytes()
        swipe(eggs)
        // The next write discovers that the second record is no longer intact.
        phone.actions.writeBytes(first + byteArrayOf(0))
        undo(eggs)
        phone.await { it.pause == SavePause.JOURNAL && it.removing.isEmpty() }
        phone.repository.retryLocalSave()
        val review = checkNotNull(phone.await { it.review != null }.review)
        val action = review.items.single().choices.single()
        assertEquals(milk.id, action.todo)
        phone.repository.finishReview(review, setOf(action.id))
        val resumed = phone.await { !it.isSaveBlocked }
        assertEquals(listOf("Eggs"), resumed.items.map { it.title })
        assertTrue(resumed.removing.isEmpty())
        assertEquals(1, resumed.local.pending)
    }

    @Test fun successfulRetryClearsOnlyTheMatchingFailure() {
        val milk = phone.add("Milk")
        val eggs = phone.add("Eggs")
        phone.install()
        phone.start()
        phone.isJournalBroken = true
        phone.repository.remove(milk)
        phone.await { it.problem?.contains("Could not remove") == true }
        phone.isJournalBroken = false
        swipe(eggs)
        assertTrue(phone.state.problem?.contains("Milk") == true)
        swipe(milk)
        assertEquals(null, phone.state.problem)
        phone.isJournalBroken = true
        undo(milk)
        phone.await { it.problem?.contains("Could not undo") == true }
        phone.isJournalBroken = false
        undo(milk)
        phone.await { it.removing.none { row -> row.todo.id == milk.id } }
        assertEquals(null, phone.state.problem)

        phone.interruptSave("Bread")
        phone.isJournalBroken = true
        assertFalse(runBlocking { phone.repository.complete(milk.id, true) })
        assertTrue(phone.state.problem?.contains("Could not record") == true)
        phone.isJournalBroken = false
        assertTrue(runBlocking { phone.repository.complete(milk.id, true) })
        assertEquals(null, phone.state.problem)
        retry()
        assertTrue(isCompleted(milk))
    }

    @Test fun completionDuringUndoSurvivesRetryAndExpiry() {
        val milk = phone.add("Milk")
        val eggs = phone.add("Eggs")
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        swipe(milk)
        repeat(2) { assertTrue(runBlocking { phone.repository.complete(milk.id, true) }) }
        assertTrue(isCompleted(milk))
        assertTrue(phone.state.removing.isEmpty())
        assertEquals(1, phone.state.local.pending)
        // Repeating Complete on an already completed item still needs to cancel its swipe.
        swipe(milk)
        phone.isJournalBroken = true
        assertFalse(runBlocking { phone.repository.complete(milk.id, true) })
        assertTrue(ActionKey(milk.id, Operation.COMPLETE) in phone.state.failures)
        phone.isJournalBroken = false
        assertTrue(runBlocking { phone.repository.complete(milk.id, true) })
        assertTrue(phone.state.removing.isEmpty() && phone.state.failures.isEmpty())
        assertEquals(1, phone.state.local.pending)
        phone.interruptSave("Bread")
        swipe(eggs)
        swipe(tea)
        repeat(2) { assertTrue(runBlocking { phone.repository.complete(eggs.id, true) }) }
        assertEquals(listOf("Tea"), phone.state.undoable())
        phone.now += 9_000
        phone.start()
        assertTrue(phone.state.isSaveBlocked)
        retry()
        phone.start()
        assertTrue(isCompleted(milk) && isCompleted(eggs))
        assertFalse("Tea" in titles())
        assertTrue(phone.state.removing.isEmpty())
        assertEquals(4, phone.state.local.pending)
    }

    @Test fun saveWaitsForDurableCancellationAndBackKeepsLastVersion() {
        val milk = phone.add("Milk")
        phone.install()
        phone.start()
        val session = runBlocking { checkNotNull(phone.repository.open(milk.id)) }
        swipe(milk)
        fun save() = runBlocking { phone.repository.save(session, milk.copy(title = "Oats")) }
        phone.isJournalBroken = true
        assertEquals(SaveResult.FAILED, save())
        assertEquals(listOf("Milk"), phone.state.undoable())
        phone.isJournalBroken = false
        assertEquals(SaveResult.CHOOSE, save())
        assertTrue(phone.state.removing.isEmpty())
        phone.now += 60_000
        phone.start()
        assertEquals(listOf("Milk"), titles())
        assertEquals(0, phone.state.local.pending)
    }

    @Test fun damagedJournalStaysPrivateAndCannotFollowAPairing() {
        val milk = phone.add("Milk")
        phone.install()
        phone.start()
        swipe(milk)
        phone.kill()
        phone.actions.appendBytes(byteArrayOf(0))
        val original = phone.actions.readBytes()
        phone.now += 10_000
        phone.start()
        assertEquals(SavePause.JOURNAL, phone.state.pause)
        assertTrue(phone.state.isPaired)
        assertFalse(runBlocking { phone.repository.complete(milk.id, true) })
        // The callback must be able to show its warning even on a worker without a Looper.
        BoundWidget(phone.target).use { it.complete(milk) }
        assertFalse(isCompleted(milk))
        assertTrue(original.contentEquals(phone.actions.readBytes()))
        phone.repository.retryLocalSave()
        val review = checkNotNull(phone.await { it.review != null }.review)
        assertEquals(milk.id, review.items.single().todo.id)
        phone.repository.finishReview(review, emptySet())
        phone.await { !it.isSaveBlocked }
        phone.start()
        val archive = phone.target.noBackupFilesDir.listFiles()!!.single { it.name.startsWith("actions.archive-") }
        assertTrue(original.contentEquals(archive.readBytes()))
        assertEquals(listOf("Milk"), titles())
        phone.repository.unpair()
        phone.await { !it.isPaired }
        assertFalse(archive.exists())
        phone.install()
        phone.start()
        assertEquals(listOf("Milk"), titles())
        assertFalse(phone.state.isSaveBlocked)
    }

    @Test fun uncertainUndoSurvivesRetryAndRestart() {
        val milk = phone.add("Milk")
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        swipe(milk)
        swipe(tea)
        phone.isJournalBroken = true
        phone.isRollbackBroken = true
        undo(milk)
        phone.await { it.pause == SavePause.JOURNAL }
        phone.isRollbackBroken = false
        phone.isJournalBroken = false
        phone.now += 7_000
        retry()
        phone.start()
        assertEquals(listOf("Milk"), titles())
        assertEquals(1, phone.state.local.pending)
        swipe(milk)
        phone.now += 7_000
        phone.start()
        assertTrue(titles().isEmpty())
    }

    @Test fun trustedReloadRestoresUndoBeforeCheckpointRecovery() {
        val milk = phone.add("Milk")
        phone.install()
        phone.start()
        swipe(milk)
        phone.isJournalUnavailable = true
        phone.start()
        assertEquals(SavePause.JOURNAL, phone.state.pause)
        phone.now += 2_000
        phone.isJournalUnavailable = false
        phone.isCheckpointBroken = true
        phone.repository.retryLocalSave()
        val blocked = phone.await { it.pause == SavePause.CHECKPOINT }
        assertEquals(listOf("Milk"), blocked.undoable())
        undo(milk)
        phone.await { it.removing.isEmpty() }
        phone.now += 9_000
        retry()
        phone.start()
        assertEquals(listOf("Milk"), titles())
    }

    @Test fun macCompletionRetiresOnlyApplicableWarnings() {
        val milk = phone.add("Milk")
        val eggs = phone.add("Eggs")
        phone.install()
        phone.start()
        phone.interruptSave("Bread")
        phone.isJournalBroken = true
        for (item in listOf(milk, eggs)) {
            assertFalse(runBlocking { phone.repository.complete(item.id, true) })
        }
        phone.isJournalBroken = false
        retry()
        assertEquals(2, phone.state.failures.size)
        phone.mac.applyCommand(listOf("complete", milk.id))
        phone.sync()
        assertTrue(isCompleted(milk))
        assertEquals(setOf(ActionKey(eggs.id, Operation.COMPLETE)), phone.state.failures.keys)
    }

    @Test fun previouslyConfirmedQueueAcceptsTapsDuringDirectoryFailure() {
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        swipe(tea)
        undo(tea)
        phone.await { it.removing.isEmpty() }
        phone.isJournalDirectoryBroken = true
        phone.start()
        assertTrue(phone.state.isSaveBlocked)
        repeat(2) { assertTrue(runBlocking { phone.repository.complete(tea.id, true) }) }
        phone.start()
        assertFalse(isCompleted(tea))
        assertTrue(phone.state.isSaveBlocked)
        phone.isJournalDirectoryBroken = false
        retry()
        phone.start()
        assertTrue(isCompleted(tea))
        assertEquals(1, phone.state.local.pending)
    }

    @Test fun uncertainUndoKeepsItsIdentityThroughFailedRetriesAndDamage() {
        val milk = phone.add("Milk")
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        swipe(milk)
        swipe(tea)
        val before = phone.actions.readBytes()
        phone.isJournalBroken = true
        phone.isRollbackBroken = true
        undo(milk)
        phone.await { it.pause == SavePause.JOURNAL }
        // Even a file containing just the pre-Undo history cannot override the known tap.
        phone.actions.writeBytes(before)
        phone.repository.retryLocalSave()
        phone.await { it.message?.startsWith("Still unable") == true }
        phone.actions.writeBytes(before + byteArrayOf(0))
        phone.isJournalBroken = false
        phone.isRollbackBroken = false
        phone.repository.retryLocalSave()
        val review = checkNotNull(phone.await { it.review != null }.review)
        val candidate = review.items.single().choices.single()
        assertEquals(tea.id, candidate.todo)
        phone.repository.finishReview(review, setOf(candidate.id))
        phone.await { !it.isSaveBlocked }
        phone.start()
        assertEquals(listOf("Milk"), titles())
        assertEquals(1, phone.state.local.pending)
    }

    @Test fun partialReplayRebuildsTimersEvenAfterAnotherFailure() {
        val milk = phone.add("Milk")
        val tea = phone.add("Tea")
        val eggs = phone.add("Eggs")
        phone.install()
        phone.start()
        phone.interruptSave("Bread")
        for (todo in listOf(tea, eggs)) assertTrue(runBlocking { phone.repository.complete(todo.id, true) })
        swipe(milk)
        phone.isJournalUnavailable = true
        phone.start()
        phone.isJournalUnavailable = false
        phone.isCheckpointBroken = false
        // Confirm the checkpoint and save Tea. Fail the next write after its rename.
        phone.checkpointChecksLeft = 2
        phone.now += 5_000
        phone.repository.retryLocalSave()
        assertEquals(listOf("Milk"), phone.await { it.pause == SavePause.CHECKPOINT }.undoable())
        phone.now -= 60_000
        phone.repository.retryLocalSave()
        phone.await { it.removing.singleOrNull()?.isUndoable == false }
        phone.checkpointChecksLeft = Int.MAX_VALUE
        retry()
        repeat(2) {
            phone.start()
            assertEquals(setOf("Tea", "Eggs", "Bread"), titles().toSet())
            assertTrue(isCompleted(tea) && isCompleted(eggs))
            assertEquals(4, phone.state.local.pending)
        }
    }

    @Test fun separateDownloadKeepsOriginalWhenOpeningRecoversOrBothPathsFail() {
        phone.add("Tea")
        phone.install()
        val file = phone.directory.resolve("local")
        val original = file.readBytes()
        phone.openFailure = java.io.IOException("Test storage unavailable")
        phone.start()
        assertEquals(StartupBlock.STORAGE, phone.state.startupBlock)
        phone.repository.restoreFromMac(StartupBlock.STORAGE)
        phone.awaitStorage()
        assertEquals(StartupBlock.STORAGE, phone.state.startupBlock)
        assertTrue(original.contentEquals(file.readBytes()))
        phone.openFailure = null
        phone.repository.restoreFromMac(StartupBlock.STORAGE)
        phone.await { it.isPaired }
        assertEquals(listOf("Tea"), titles())
        assertTrue(original.contentEquals(file.readBytes()))
    }

    @Test fun readOnlyDirectoryDoesNotHideRecoveredTodosAndCleanupRetriesOnRestart() {
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        phone.isOriginalUnreadable = true
        phone.start()
        phone.repository.restoreFromMac(StartupBlock.STORAGE)
        phone.await { it.isPaired }
        phone.kill()
        phone.isOriginalUnreadable = false
        val request = phone.directory.resolve("local.download")
        assertTrue(request.exists())
        try {
            assertTrue(phone.directory.setWritable(false, false))
            phone.start()
            assertTrue(phone.state.local.initialized && isCompleted(tea))
            assertEquals(1, phone.state.local.pending)
            assertTrue(request.exists())
        } finally {
            assertTrue(phone.directory.setWritable(true, true))
        }
        phone.start()
        assertTrue(isCompleted(tea))
        assertFalse(request.exists())
    }

    @Test fun failedRecoveryRevocationKeepsTheDownloadThatIdentifiesTheOriginal() {
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        phone.kill()
        val download = phone.directory.resolve("local.download")
        val recovery = phone.directory.resolve("local.recovery")
        download.writeBytes(ByteArray(16) { 1 })
        recovery.writeBytes(ByteArray(16) { 2 })
        try {
            assertTrue(recovery.setWritable(false, false))
            assertTrue(phone.directory.setWritable(false, false))
            phone.start()
            assertTrue(isCompleted(tea))
            assertEquals(16L, download.length())
            phone.start()
            assertTrue(isCompleted(tea))
        } finally {
            assertTrue(phone.directory.setWritable(true, true))
            recovery.setWritable(true, true)
        }
        phone.start()
        assertTrue(isCompleted(tea))
        assertFalse(download.exists() || recovery.exists())
    }

    private fun selectorBytes(id: java.util.UUID) = java.nio.ByteBuffer.allocate(16)
        .putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).array()

    @Test fun unreadableRepairsFolderAllowsConfirmedRecoveryOfSelectedEdits() {
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        phone.kill()
        val id = java.util.UUID.randomUUID()
        val directory = phone.directory
        assertTrue(directory.resolve("local").renameTo(directory.resolve("local.copy-$id")))
        directory.resolve("local.current").writeBytes(selectorBytes(id))
        val repairs = directory.resolve("local.repairs")
        assertTrue(repairs.mkdir())
        try {
            assertTrue(repairs.setReadable(false, false))
            phone.start()
            if (phone.state.startupBlock == StartupBlock.STORAGE) {
                phone.repository.restoreFromMac(StartupBlock.STORAGE)
                phone.awaitStorage()
            }
            assertTrue(phone.state.isPaired && isCompleted(tea))
            phone.start()
            assertEquals(1, phone.state.local.pending)
        } finally {
            directory.listFiles()?.filter { it.name.startsWith("local.repairs") }?.forEach {
                it.setReadable(true, true)
            }
        }
    }

    @Test fun failedUnlinkCannotReuseConsentAfterRestartEvenBeforeTheNextEdit() {
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        phone.isOriginalUnreadable = true
        phone.start()
        phone.repository.restoreFromMac(StartupBlock.STORAGE)
        phone.await { it.isPaired }
        phone.isOriginalUnreadable = false
        try {
            assertTrue(phone.directory.setWritable(false, false))
            phone.start()
            assertTrue(isCompleted(tea))
            assertTrue(phone.directory.resolve("local.download").exists())
            phone.isOriginalUnreadable = true
            phone.start()
            assertEquals(StartupBlock.STORAGE, phone.state.startupBlock)
        } finally {
            assertTrue(phone.directory.setWritable(true, true))
        }
        phone.isOriginalUnreadable = false
        phone.start()
        assertTrue(isCompleted(tea))
        assertFalse(phone.directory.resolve("local.download").exists())
    }

    @Test fun staleDownloadCannotReplaceAnEditSavedAfterCleanupFailed() {
        val tea = phone.add("Tea")
        phone.install()
        phone.isOriginalUnreadable = true
        phone.start()
        phone.repository.restoreFromMac(StartupBlock.STORAGE)
        phone.await { it.isPaired }
        phone.kill()
        phone.isOriginalUnreadable = false
        val request = phone.directory.resolve("local.download")
        try {
            assertTrue(request.setWritable(false, false))
            assertTrue(phone.directory.setWritable(false, false))
            phone.start()
            assertTrue(phone.state.local.initialized)
            assertTrue(request.exists())
        } finally {
            assertTrue(phone.directory.setWritable(true, true))
            request.setWritable(true, true)
        }
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        phone.isOriginalUnreadable = true
        phone.start()
        assertEquals(StartupBlock.STORAGE, phone.state.startupBlock)
        phone.isOriginalUnreadable = false
        phone.repository.retryStartup()
        phone.awaitStorage()
        assertTrue(isCompleted(tea))
        assertEquals(1, phone.state.local.pending)
    }

    @Test fun unreadableFinishedRecoveryCanRejoinTheFirstMergeAfterRestart() =
        recoverCompletionAfterRestart(restoreOlderCopy = false)

    @Test fun restoringAnOlderCopyKeepsUnreadableRecoveryAcrossRestart() =
        recoverCompletionAfterRestart(restoreOlderCopy = true)

    private fun recoverCompletionAfterRestart(restoreOlderCopy: Boolean) {
        val tea = phone.add("Tea")
        phone.install()
        val file = phone.directory.resolve("local")
        val earlier = file.readBytes()
        phone.start()
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        phone.kill()
        val id = java.util.UUID.randomUUID()
        val finished = phone.directory.resolve("local.copy-$id")
        file.copyTo(finished)
        file.writeBytes(earlier)
        if (restoreOlderCopy) {
            val old = java.util.UUID.randomUUID()
            phone.directory.resolve("local.current").writeBytes(selectorBytes(old))
            phone.directory.resolve("local.copy-$old").writeBytes(byteArrayOf(0))
        }
        val recovery = phone.directory.resolve("local.recovery")
        val pointer = selectorBytes(id)
        recovery.writeBytes(pointer)
        try {
            assertTrue(recovery.setReadable(false, false))
            phone.start()
            assertEquals(StartupBlock.STORAGE, phone.state.startupBlock)
            phone.repository.restoreFromMac(StartupBlock.STORAGE)
            phone.awaitStorage()
            assertTrue(phone.state.isPaired)
            if (restoreOlderCopy) {
                phone.sync()
                assertEquals(StartupBlock.DOCUMENT, phone.state.startupBlock)
                phone.repository.restoreFromMac()
                phone.awaitStorage()
                assertEquals(null, phone.state.startupBlock)
            }
            phone.start()
            assertTrue(recovery.setReadable(true, true))
            assertTrue(pointer.contentEquals(recovery.readBytes()))
            phone.sync()
            phone.start()
            assertTrue(isCompleted(tea))
            assertEquals(1, phone.state.local.pending)
        } finally {
            recovery.setReadable(true, true)
        }
    }

    @Test fun lateCorruptionFollowedByKeyLossAllowsDiscoveryWithoutSyncing() {
        phone.add("Tea")
        phone.install()
        phone.isOriginalUnreadable = true
        phone.start()
        phone.repository.restoreFromMac(StartupBlock.STORAGE)
        phone.await { it.isPaired }
        phone.isOriginalUnreadable = false
        phone.directory.resolve("local").writeBytes(byteArrayOf(1))
        phone.sync()
        assertEquals(StartupBlock.DOCUMENT, phone.state.startupBlock)
        assertEquals(NetworkMode.OFF, phone.state.networkMode(true))
        val owner = androidx.lifecycle.ProcessLifecycleOwner.get()
        phone.repository.onStart(owner)
        phone.loseKey()
        phone.repository.retryStartup()
        phone.awaitStorage()
        assertTrue(phone.state.hasRenewalTarget && phone.state.isPaired)
        assertEquals(NetworkMode.DISCOVER, phone.state.networkMode(true))
        phone.repository.onNetworkAvailable()
        phone.awaitStorage()
        assertEquals(NetworkMode.DISCOVER, phone.state.networkMode(true))
        assertEquals(NetworkMode.OFF, phone.state.networkMode(false))
        assertEquals(NetworkMode.OFF, phone.state.copy(isAccessMissing = true).networkMode(true))
        phone.repository.onStop(owner)
        phone.awaitStorage()
    }

    @Test fun persistentMemoryFailureAllowsConfirmedDownloadWithoutMovingTheOriginal() {
        val tea = phone.add("Tea")
        phone.install()
        val file = phone.directory.resolve("local")
        val saved = file.readBytes()
        phone.originalFailure = OutOfMemoryError("Test oversized document")
        phone.start()
        assertEquals(StartupBlock.STORAGE, phone.state.startupBlock)
        phone.repository.retryStartup()
        phone.awaitStorage()
        assertEquals(StartupBlock.STORAGE, phone.state.startupBlock)
        phone.repository.restoreFromMac(StartupBlock.STORAGE)
        phone.awaitStorage()
        assertTrue(phone.state.isPaired && !phone.state.local.initialized)
        phone.start()
        assertTrue(phone.state.isPaired && !phone.state.local.initialized)
        phone.sync()
        assertTrue(phone.state.items.any { it.id == tea.id })
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        phone.start()
        assertTrue(isCompleted(tea))
        assertTrue(saved.contentEquals(file.readBytes()))
    }

    @Test fun oversizedOriginalAtFirstSyncCanFinishDownloadingAndReplayActions() {
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        phone.interruptSave("Bread")
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        phone.kill()
        phone.isCheckpointBroken = false
        val file = phone.directory.resolve("local")
        val saved = file.readBytes()
        phone.isOriginalUnreadable = true
        phone.start()
        phone.repository.restoreFromMac(StartupBlock.STORAGE)
        phone.await { it.isPaired }
        phone.isOriginalUnreadable = false
        phone.originalFailure = OutOfMemoryError("Test oversized original")
        phone.sync()
        assertTrue(phone.state.local.initialized && isCompleted(tea))
        phone.start()
        assertEquals(1, phone.state.local.pending)
        assertTrue(isCompleted(tea))
        assertTrue(saved.contentEquals(file.readBytes()))
    }

    @Test fun transientMemoryFailureAtFirstSyncKeepsTheRecoveredEdits() {
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        phone.isOriginalUnreadable = true
        phone.start()
        phone.repository.restoreFromMac(StartupBlock.STORAGE)
        phone.await { it.isPaired }
        phone.isOriginalUnreadable = false
        phone.nextOriginalFailure = OutOfMemoryError("Test resource failure")
        phone.sync()
        assertTrue(phone.state.local.initialized && isCompleted(tea))
        assertEquals(1, phone.state.local.pending)
    }

    @Test fun lateCorruptionSurvivesRestartAndRetryCanRecoverTheUnsentEdit() {
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        phone.kill()
        val file = phone.directory.resolve("local")
        val original = file.readBytes()
        phone.isOriginalUnreadable = true
        phone.start()
        phone.repository.restoreFromMac(StartupBlock.STORAGE)
        phone.await { it.isPaired }
        phone.isOriginalUnreadable = false
        assertEquals(null, phone.state.startupBlock)
        assertFalse(phone.state.local.initialized)
        file.writeBytes(byteArrayOf(1))
        phone.sync()
        assertEquals(StartupBlock.DOCUMENT, phone.state.startupBlock)
        val expected = checkNotNull(phone.state.recoveryDocument)
        phone.start()
        assertEquals(StartupBlock.DOCUMENT, phone.state.startupBlock)
        assertEquals(expected, phone.state.recoveryDocument)
        file.writeBytes(original)
        phone.repository.retryStartup()
        phone.awaitStorage()
        assertEquals(null, phone.state.startupBlock)
        assertTrue(isCompleted(tea))
        assertEquals(1, phone.state.local.pending)
        assertTrue(phone.directory.listFiles()!!.none { it.name.startsWith("local.unreadable-") })
    }

    @Test fun transientConfirmationFailureKeepsUnsentEditsOnTheOriginal() {
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        for (failure in listOf(OutOfMemoryError("Test"), IllegalStateException("Test"), java.io.IOException("Test"))) {
            phone.nextOriginalFailure = java.io.IOException("Initial read failure")
            phone.start()
            assertEquals(StartupBlock.STORAGE, phone.state.startupBlock)
            phone.nextOriginalFailure = failure
            phone.repository.restoreFromMac(StartupBlock.STORAGE)
            phone.awaitStorage()
            assertEquals(null, phone.state.startupBlock)
            assertTrue(phone.state.local.initialized && isCompleted(tea))
            assertEquals(1, phone.state.local.pending)
            phone.start()
            assertTrue(isCompleted(tea))
            assertFalse(phone.directory.resolve("local.current").exists())
        }
    }

    @Test fun pendingDownloadRetriesOriginalOnRestartAndBeforeTheFirstMerge() {
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        val original = phone.directory.resolve("local").readBytes()
        for (restart in listOf(true, false)) {
            phone.isOriginalUnreadable = true
            phone.start()
            assertEquals(StartupBlock.STORAGE, phone.state.startupBlock)
            phone.repository.restoreFromMac(StartupBlock.STORAGE)
            phone.await { it.isPaired }
            assertFalse(phone.state.local.initialized)
            phone.isOriginalUnreadable = false
            if (restart) phone.start() else phone.sync()
            assertTrue(phone.state.local.initialized && isCompleted(tea))
            assertEquals(1, phone.state.local.pending)
            phone.start()
            assertTrue(isCompleted(tea))
            assertTrue(original.contentEquals(phone.directory.resolve("local").readBytes()))
        }
    }

    @Test fun unreadableCurrentSelectorCanBeReplacedWithoutChoosingTheOldCheckpoint() {
        phone.install()
        val original = phone.directory.resolve("local")
        val previous = original.readBytes()
        val selector = phone.directory.resolve("local.current")
        selector.writeBytes(ByteArray(16))
        try {
            assertTrue(selector.setReadable(false, false))
            phone.start()
            assertEquals(StartupBlock.STORAGE, phone.state.startupBlock)
            phone.repository.restoreFromMac(StartupBlock.STORAGE)
            phone.awaitStorage()
            assertTrue(phone.state.isPaired && !phone.state.local.initialized)
            phone.start()
            assertTrue(phone.state.isPaired && !phone.state.local.initialized)
            val milk = phone.add("New on Mac")
            phone.sync()
            phone.start()
            assertTrue(phone.state.items.any { it.id == milk.id })
            assertTrue(previous.contentEquals(original.readBytes()))
        } finally {
            selector.setReadable(true, true)
        }
    }

    @Test fun unreadableCredentialCanRenewOnlyForTheVerifiedDocument() {
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        swipe(tea)
        val action = phone.state.removing.single().actionId
        phone.kill()
        val credential = phone.target.noBackupFilesDir.resolve("pairing")
        val saved = credential.readBytes()
        val journal = phone.actions.readBytes()
        try {
            assertTrue(credential.setReadable(false, false))
            phone.start()
            assertEquals(StartupBlock.READ, phone.state.startupBlock)
            phone.isOtherMac = true
            phone.pair()
            assertEquals(1, phone.pinAttempts)
            assertFalse(phone.state.isPaired)
            assertTrue(credential.setReadable(true, true))
            assertTrue(saved.contentEquals(credential.readBytes()) && journal.contentEquals(phone.actions.readBytes()))
            assertTrue(credential.setReadable(false, false))
            phone.isOtherMac = false
            phone.pair()
            assertEquals(2, phone.pinAttempts)
            assertTrue(phone.state.isPaired)
            phone.start()
            assertEquals(action, phone.state.removing.single().actionId)
        } finally {
            credential.setReadable(true, true)
        }
    }

    @Test fun blockedCredentialReplacementReportsStorageBeforeSpendingThePin() {
        phone.install()
        phone.start()
        phone.kill()
        val credential = phone.target.noBackupFilesDir.resolve("pairing")
        val saved = credential.readBytes()
        assertTrue(credential.delete() && credential.mkdir())
        val child = credential.resolve("blocked")
        try {
            child.writeText("keep")
            phone.start()
            assertEquals(StartupBlock.READ, phone.state.startupBlock)
            phone.pair()
            assertEquals(0, phone.pinAttempts)
            val problem = phone.state.problem.orEmpty()
            assertTrue(problem.contains("storage") && problem.contains("PIN was not sent"))
            assertFalse(problem.contains("pairing key"))
            assertEquals("keep", child.readText())
        } finally {
            child.delete()
            credential.delete()
            credential.writeBytes(saved)
        }
    }

    @Test fun missingKeyAndUnverifiedOwnerNeverReplaceTheCredentialOrJournal() {
        phone.install()
        phone.start()
        phone.kill()
        phone.loseKey()
        phone.actions.appendBytes(byteArrayOf(0))
        val journal = phone.actions.readBytes()
        val credential = phone.target.noBackupFilesDir.resolve("pairing")
        val original = credential.readBytes()
        phone.start()
        assertEquals(StartupBlock.READ, phone.state.startupBlock)
        phone.pair()
        assertEquals(0, phone.pinAttempts)
        val keys = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        assertFalse(keys.containsAlias("todos-sync"))
        assertTrue(original.contentEquals(credential.readBytes()))
        assertTrue(journal.contentEquals(phone.actions.readBytes()))
    }

    @Test fun missingKeyCanBeReplacedDuringPairAgainWithoutLosingPendingActions() {
        val tea = phone.add("Tea")
        val milk = phone.add("Milk")
        phone.install()
        phone.start()
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        swipe(milk)
        val id = phone.state.removing.single().actionId
        val prefs = phone.target.getSharedPreferences("sync", android.content.Context.MODE_PRIVATE)
        val owner = checkNotNull(prefs.getString("pairing-id", null))
        phone.loseKey()
        phone.pair()
        assertEquals(1, phone.pinAttempts)
        assertTrue(PairStore(phone.target).read() != null)
        assertEquals(owner, prefs.getString("pairing-id", null))
        assertEquals(id, phone.state.removing.single().actionId)
        phone.start()
        assertTrue(isCompleted(tea))
        assertEquals(1, phone.state.local.pending)
        assertEquals(id, phone.state.removing.single().actionId)
    }

    @Test fun missingKeyAfterRestartCannotSendPendingActionsToAnotherDocument() {
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        phone.interruptSave("Bread")
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        phone.kill()
        phone.isCheckpointBroken = false
        phone.loseKey()
        val original = phone.actions.readBytes()
        val credential = phone.target.noBackupFilesDir.resolve("pairing")
        val before = credential.readBytes()
        phone.start()
        assertEquals(StartupBlock.READ, phone.state.startupBlock)
        phone.actions.appendBytes(byteArrayOf(0))
        phone.pair()
        assertEquals(0, phone.pinAttempts)
        assertTrue(phone.state.problem.orEmpty().contains("PIN was not sent"))
        phone.actions.writeBytes(original)
        phone.isOtherMac = true
        phone.pair()
        assertEquals(1, phone.pinAttempts)
        assertFalse(phone.state.isPaired)
        assertTrue(credential.readBytes().contentEquals(before))
        assertTrue(phone.actions.readBytes().contentEquals(original))
        phone.start()
        phone.isOtherMac = false
        phone.pair()
        assertEquals(2, phone.pinAttempts)
        repeat(2) {
            assertTrue(phone.state.isPaired && !phone.state.isSaveBlocked)
            assertTrue(isCompleted(tea))
            assertTrue("Bread" in titles())
            assertEquals(2, phone.state.local.pending)
            phone.start()
        }
    }

    private fun installDecryptOnlyKey(alias: String = "todos-sync") {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(spec)
            generateKey()
        }
    }

    @Test fun listedUnusableKeyCanBeRenewedWithoutUnpairingOrLosingUndo() {
        val tea = phone.add("Tea")
        val milk = phone.add("Milk")
        phone.install()
        phone.start()
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        swipe(milk)
        val action = phone.state.removing.single().actionId
        installDecryptOnlyKey()
        phone.pair()
        assertEquals(1, phone.pinAttempts)
        phone.start()
        assertTrue(phone.state.isPaired && isCompleted(tea))
        assertEquals(action, phone.state.removing.single().actionId)
        assertEquals(1, phone.state.local.pending)
        installDecryptOnlyKey("todos-sync-renewal")
        phone.pair()
        assertEquals(2, phone.pinAttempts)
        phone.start()
        assertTrue(phone.state.isPaired && isCompleted(tea))
        assertEquals(action, phone.state.removing.single().actionId)
        phone.repository.unpair()
        phone.await { !it.isPaired }
        val keys = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        assertFalse(keys.containsAlias("todos-sync") || keys.containsAlias("todos-sync-renewal"))
    }

    @Test fun listedUnusableKeyAfterRestartRequiresTheSameDocumentBeforeReplacement() {
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        swipe(tea)
        val action = phone.state.removing.single().actionId
        phone.kill()
        installDecryptOnlyKey()
        val credential = phone.target.noBackupFilesDir.resolve("pairing")
        val original = credential.readBytes()
        val journal = phone.actions.readBytes()
        phone.start()
        assertEquals(StartupBlock.READ, phone.state.startupBlock)
        phone.isOtherMac = true
        phone.pair()
        assertEquals(1, phone.pinAttempts)
        assertFalse(phone.state.isPaired)
        assertTrue(original.contentEquals(credential.readBytes()))
        assertTrue(journal.contentEquals(phone.actions.readBytes()))
        val keys = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        assertTrue(keys.containsAlias("todos-sync"))
        phone.start()
        assertEquals(StartupBlock.READ, phone.state.startupBlock)
        phone.isOtherMac = false
        phone.pair()
        assertEquals(2, phone.pinAttempts)
        phone.start()
        assertTrue(phone.state.isPaired)
        assertEquals(action, phone.state.removing.single().actionId)
    }

    @Test fun unusableKeyStopsPairingBeforeThePinIsSent() {
        phone.isKeyDeletionBlocked = true
        phone.start()
        // The sandbox holds a real key that cannot encrypt a new credential.
        installDecryptOnlyKey()
        phone.pair()
        assertEquals(0, phone.pinAttempts)
        assertTrue(phone.state.problem.orEmpty().contains("PIN was not sent"))
        assertFalse(phone.state.isPaired || phone.state.isPairing)
        assertEquals(null, PairStore(phone.target).read())
        phone.isKeyDeletionBlocked = false
        phone.pair()
        assertEquals(1, phone.pinAttempts)
        assertTrue(phone.state.isPaired)
        assertTrue(PairStore(phone.target).read() != null)
    }

    @Test fun pairAgainKeepsLiveEditsWhenTheCheckpointIsUnreadable() {
        val tea = phone.add("Tea")
        val milk = phone.add("Milk")
        phone.install()
        phone.start()
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        swipe(milk)
        val swipeId = phone.state.removing.single().actionId
        val file = phone.directory.resolve("local")
        file.writeBytes(byteArrayOf(0))
        phone.pair()
        assertEquals(1, phone.pinAttempts)
        assertEquals(null, phone.state.startupBlock)
        assertTrue(isCompleted(tea))
        assertEquals(swipeId, phone.state.removing.single().actionId)
        phone.start()
        assertTrue(isCompleted(tea))
        assertEquals(1, phone.state.local.pending)
        assertEquals(swipeId, phone.state.removing.single().actionId)
        assertTrue(phone.directory.listFiles()!!.none { it.name.startsWith("local.unreadable-") })
    }

    @Test fun pairAgainWaitsForLocalDurabilityBeforeSendingPin() {
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        assertTrue(runBlocking { phone.repository.complete(tea.id, true) })
        val credential = phone.target.noBackupFilesDir.resolve("pairing")
        val original = credential.readBytes()
        phone.isCheckpointBroken = true
        phone.pair()
        assertEquals(0, phone.pinAttempts)
        assertEquals(SavePause.CHECKPOINT, phone.state.pause)
        assertTrue(credential.readBytes().contentEquals(original))
        assertTrue(phone.state.problem.orEmpty().contains("PIN was not sent"))
        retry()
        assertTrue(isCompleted(tea))
        phone.pair()
        assertEquals(1, phone.pinAttempts)
        assertEquals(1, phone.state.local.pending)
        assertTrue(isCompleted(tea))
    }

    @Test fun firstSnapshotSchedulesRemindersEvenWhenReplayIsBlocked() {
        val tea = phone.add("Tea")
        val milk = phone.add("Milk")
        val future = java.time.LocalDate.now().plusDays(1).toString() + "T12:00"
        val past = java.time.LocalDate.now().minusDays(1).toString() + "T12:00"
        phone.mac.applyCommand(listOf("due", tea.id, future))
        phone.mac.applyCommand(listOf("due", milk.id, past))
        phone.install()
        assertTrue(phone.directory.resolve("local").delete())
        phone.isJournalUnavailable = true
        phone.start()
        val history = phone.target.getSharedPreferences("notifications", android.content.Context.MODE_PRIVATE)
        assertFalse(history.contains("seen"))
        phone.sync()
        assertEquals(SavePause.JOURNAL, phone.state.pause)
        assertTrue(phone.state.local.initialized && !phone.state.isSynced)
        // Alerts commits the initial import history only after arming the next timed alarm.
        assertEquals(setOf(milk.id + "/" + past), history.getStringSet("seen", null))
        assertEquals(future, phone.state.items.single { it.id == tea.id }.due?.encode())
        phone.isJournalUnavailable = false
        retry()
        assertEquals(setOf(milk.id + "/" + past), history.getStringSet("seen", null))
    }

    @Test fun resourceFailureDuringRestoreNeverMovesAHealthyCheckpoint() {
        phone.add("Tea")
        phone.install()
        val local = phone.directory.resolve("local")
        val original = local.readBytes()
        for (failure in listOf(OutOfMemoryError("Test"), java.io.IOException("Test"), IllegalStateException("Test"))) {
            phone.kill()
            local.writeBytes(byteArrayOf(0))
            phone.start()
            assertEquals(StartupBlock.DOCUMENT, phone.state.startupBlock)
            local.writeBytes(original)
            phone.openFailure = failure
            phone.repository.restoreFromMac()
            phone.awaitStorage()
            assertTrue(local.exists() && original.contentEquals(local.readBytes()))
            assertTrue(phone.directory.listFiles()!!.none { it.name.startsWith("local.unreadable-") })
            phone.openFailure = null
            phone.repository.retryStartup()
            phone.await { it.isPaired }
            assertEquals(listOf("Tea"), titles())
        }
    }

    @Test fun keyDeletionFailureDoesNotBlockCleanupOrReuseOfTheDocument() {
        val milk = phone.add("Milk")
        phone.install()
        phone.start()
        swipe(milk)
        val prefs = phone.target.getSharedPreferences("sync", android.content.Context.MODE_PRIVATE)
        val oldId = checkNotNull(prefs.getString("pairing-id", null))
        val archive = phone.actions.resolveSibling("actions.archive-old").also { it.writeText("private") }
        val temporary = phone.actions.resolveSibling("actions.recovery-old.tmp").also { it.writeText("old") }
        phone.isKeyDeletionBlocked = true
        phone.repository.unpair()
        assertEquals(null, phone.await { !it.isPaired }.startupBlock)
        assertFalse(archive.exists() || temporary.exists() || phone.actions.exists())
        assertTrue(prefs.all.isEmpty())
        assertEquals(null, PairStore(phone.target).read())
        phone.start()
        assertEquals(null, phone.state.startupBlock)
        assertTrue(phone.keyDeletionAttempts >= 2)
        phone.install()
        phone.now += 10_000
        phone.start()
        assertTrue(phone.state.isPaired && !phone.state.isSaveBlocked)
        assertEquals(listOf("Milk"), titles())
        assertTrue(checkNotNull(prefs.getString("pairing-id", null)) != oldId)
    }

    @Test fun failedCleanupIsRetriedOnlyWhenCredentialsAreAbsent() {
        val milk = phone.add("Milk")
        phone.install()
        phone.start()
        swipe(milk)
        phone.kill()
        val directory = phone.target.noBackupFilesDir
        val credential = directory.resolve("pairing")
        val saved = credential.readBytes()
        val journal = phone.actions.readBytes()
        credential.writeBytes(byteArrayOf(0))
        phone.start()
        assertEquals(StartupBlock.READ, phone.state.startupBlock)
        assertTrue(phone.actions.readBytes().contentEquals(journal))
        credential.writeBytes(saved)
        phone.repository.retryStartup()
        assertEquals(listOf("Milk"), phone.await { it.isPaired }.undoable())
        val temporary = directory.resolve("actions.recovery-stuck.tmp")
        val archive = directory.resolve("actions.archive-old")
        archive.writeText("private")
        temporary.mkdir()
        val child = temporary.resolve("stuck").also { it.createNewFile() }
        try {
            phone.repository.unpair()
            assertEquals(StartupBlock.CLEANUP, phone.await { !it.isPaired }.startupBlock)
            phone.start()
            assertEquals(StartupBlock.CLEANUP, phone.state.startupBlock)
            child.delete()
            phone.repository.retryStartup()
            phone.await { it.startupBlock == null }
            assertFalse(temporary.exists() || archive.exists() || phone.actions.exists())
            phone.install()
            phone.now += 60_000
            phone.start()
            assertEquals(listOf("Milk"), titles())
        } finally {
            child.delete()
            temporary.delete()
        }
    }

    @Test fun unverifiedDirectoryCannotAcceptTapsOrCreateAnotherJournal() {
        val tea = phone.add("Tea")
        phone.install()
        phone.isJournalDirectoryBroken = true
        phone.start()
        assertEquals(SavePause.JOURNAL, phone.state.pause)
        assertFalse(runBlocking { phone.repository.complete(tea.id, true) })
        phone.isJournalDirectoryBroken = false
        retry()
        phone.isJournalDirectoryBroken = true
        phone.start()
        assertEquals(SavePause.DIRECTORY, phone.state.pause)
        phone.isJournalBroken = true
        assertFalse(runBlocking { phone.repository.complete(tea.id, true) })
        phone.isJournalBroken = false
        assertTrue(phone.actions.delete())
        assertFalse(runBlocking { phone.repository.complete(tea.id, true) })
        assertFalse(phone.actions.exists())
        phone.isJournalDirectoryBroken = false
        retry()
        assertFalse(isCompleted(tea))
        assertEquals(0, phone.state.local.pending)
    }

    @Test fun restoreKeepsTheOriginalWhenItBecomesReadableAgain() {
        phone.add("Tea")
        phone.install()
        phone.start()
        phone.interruptSave("Bread")
        phone.kill()
        phone.isCheckpointBroken = false
        val local = phone.directory.resolve("local")
        val saved = local.readBytes()
        local.writeBytes(byteArrayOf(0))
        phone.start()
        assertEquals(StartupBlock.DOCUMENT, phone.state.startupBlock)
        local.writeBytes(saved)
        phone.repository.restoreFromMac()
        phone.await { it.isPaired }
        assertTrue("Bread" in titles())
        assertTrue(local.readBytes().contentEquals(saved))
        assertTrue(phone.directory.listFiles()!!.none { it.name.startsWith("local.unreadable-") })
    }

    @Test fun restoreWaitsForMacBeforeReviewingADamagedJournal() {
        val milk = phone.add("Milk")
        phone.install()
        phone.start()
        swipe(milk)
        phone.kill()
        phone.directory.resolve("local").writeBytes(byteArrayOf(0))
        phone.actions.appendBytes(byteArrayOf(0))
        val original = phone.actions.readBytes()
        phone.now += 10_000
        phone.start()
        phone.repository.restoreFromMac()
        phone.await { it.isPaired }
        phone.start()
        assertFalse(phone.state.isSaveBlocked || phone.state.local.initialized)
        assertFalse(runBlocking { phone.repository.complete(milk.id, true) })
        assertTrue(phone.actions.readBytes().contentEquals(original))
        phone.sync()
        assertEquals(SavePause.JOURNAL, phone.state.pause)
        assertTrue(phone.state.local.initialized && !phone.state.isSynced)
        phone.repository.retryLocalSave()
        val review = checkNotNull(phone.await { it.review != null }.review)
        assertEquals(milk.id, review.items.single().todo.id)
        phone.repository.finishReview(review, emptySet())
        phone.await { !it.isSaveBlocked }
        assertEquals(listOf("Milk"), titles())
    }

    @Test fun retryRestoresDirectoryCompletionsWithoutAnotherTap() {
        val tea = phone.add("Tea")
        val milk = phone.add("Milk")
        phone.install()
        phone.start()
        phone.isJournalDirectoryBroken = true
        phone.start()
        assertEquals(SavePause.DIRECTORY, phone.state.pause)
        for (todo in listOf(tea, milk)) assertTrue(runBlocking { phone.repository.complete(todo.id, true) })
        assertTrue(phone.actions.delete())
        phone.isJournalDirectoryBroken = false
        retry()
        repeat(2) {
            assertTrue(isCompleted(tea) && isCompleted(milk))
            assertEquals(2, phone.state.local.pending)
            phone.start()
        }
    }

    @Test fun missingJournalCannotTurnAFailedCompletionIntoADeletion() {
        val milk = phone.add("Milk")
        val tea = phone.add("Tea")
        val eggs = phone.add("Eggs")
        phone.install()
        phone.start()
        phone.interruptSave("Bread")
        swipe(milk)
        swipe(tea)
        assertTrue(runBlocking { phone.repository.complete(eggs.id, true) })
        assertTrue(phone.actions.delete())
        assertFalse(runBlocking { phone.repository.complete(milk.id, true) })
        assertEquals(SavePause.JOURNAL, phone.state.pause)
        phone.now += 10_000
        retry()
        repeat(2) {
            assertTrue("Milk" in titles())
            assertFalse(isCompleted(milk))
            assertTrue(isCompleted(eggs))
            assertFalse("Tea" in titles())
            assertEquals(3, phone.state.local.pending)
            phone.start()
        }
        swipe(milk)
        phone.now += 10_000
        phone.start()
        assertFalse("Milk" in titles())
    }

    @Test fun failedReopenCancelsOnlyItsSwipeWhenTheJournalReturns() {
        val tea = phone.add("Tea")
        val milk = phone.add("Milk")
        phone.mac.applyCommand(listOf("complete", tea.id))
        phone.install()
        phone.start()
        swipe(tea)
        swipe(milk)
        phone.isJournalDirectoryBroken = true
        phone.start()
        assertEquals(SavePause.DIRECTORY, phone.state.pause)
        val original = phone.actions.readBytes()
        assertTrue(phone.actions.delete())
        assertFalse(runBlocking { phone.repository.complete(tea.id, false) })
        phone.now += 10_000
        phone.actions.writeBytes(original)
        phone.isJournalDirectoryBroken = false
        retry()
        phone.start()
        assertEquals(listOf("Tea"), titles())
        assertTrue(isCompleted(tea))
        assertEquals(1, phone.state.local.pending)
    }

    @Test fun missingJournalDuringCheckpointRetryPreservesTheQueue() {
        val milk = phone.add("Milk")
        val tea = phone.add("Tea")
        phone.install()
        phone.start()
        phone.interruptSave("Bread")
        for (todo in listOf(milk, tea)) assertTrue(runBlocking { phone.repository.complete(todo.id, true) })
        assertTrue(phone.actions.delete())
        phone.isCheckpointBroken = false
        phone.repository.retryLocalSave()
        val failed = phone.await { it.message?.startsWith("Still unable") == true }
        assertEquals(SavePause.JOURNAL, failed.pause)
        assertFalse(phone.actions.exists())
        retry()
        repeat(2) {
            assertTrue(isCompleted(milk) && isCompleted(tea))
            assertEquals(3, phone.state.local.pending)
            phone.start()
        }
    }

    @Test fun fullDiskDuringProofUpgradeKeepsTheVerifiedDocumentUsable() {
        val milk = phone.add("Milk")
        phone.install()
        phone.actions.writeBytes(byteArrayOf())
        phone.isAppendFull = true
        phone.start()
        assertFalse(phone.state.isSaveBlocked)
        assertEquals(listOf("Milk"), titles())
        assertTrue(runBlocking { phone.repository.complete(milk.id, true) })
        phone.repository.remove(milk)
        phone.await { ActionKey(milk.id, Operation.REMOVE) in it.failures }
        assertTrue(phone.state.removing.isEmpty())
        assertEquals(0L, phone.actions.length())
        phone.isAppendFull = false
        phone.isJournalDirectoryBroken = true
        phone.start()
        assertEquals(SavePause.JOURNAL, phone.state.pause)
        phone.isJournalDirectoryBroken = false
        retry()
        assertTrue(isCompleted(milk))
        phone.isJournalDirectoryBroken = true
        phone.start()
        assertEquals(SavePause.DIRECTORY, phone.state.pause)
    }

    @Test fun failedUnpairKeepsScheduledSyncUntilCredentialRemovalSucceeds() {
        // Earlier sandbox processes can leave a failed worker under the
        // same unique name. Start with only this pairing's scheduled work.
        val work = WorkManager.getInstance(phone.target)
        work.cancelUniqueWork("periodic").result.get(10, TimeUnit.SECONDS)
        work.pruneWork().result.get(10, TimeUnit.SECONDS)
        phone.add("Milk")
        phone.install(revoked = false)
        phone.start()
        val changes = OneTimeWorkRequestBuilder<SyncWorker>().setInitialDelay(1, TimeUnit.DAYS).build()
        work.enqueueUniqueWork("changes", ExistingWorkPolicy.REPLACE, changes).result.get(10, TimeUnit.SECONDS)
        fun scheduled(name: String) = work.getWorkInfosForUniqueWork(name).get(10, TimeUnit.SECONDS)
            .filterNot { it.state.isFinished }.map(WorkInfo::id)
        val periodic = scheduled("periodic")
        assertEquals(1, periodic.size)
        val directory = phone.target.noBackupFilesDir
        try {
            assertTrue(directory.setWritable(false))
            phone.repository.unpair()
            phone.await { it.message?.startsWith("Could not unpair") == true }
            assertTrue(phone.state.isPaired && phone.actions.exists())
            assertTrue(PairStore(phone.target).read() != null)
            assertEquals(periodic, scheduled("periodic"))
            assertEquals(listOf(changes.id), scheduled("changes"))
        } finally {
            assertTrue(directory.setWritable(true))
            phone.repository.unpair()
            phone.await { !it.isPaired }
        }
        assertTrue(scheduled("periodic").isEmpty())
        assertTrue(scheduled("changes").isEmpty())
    }
}
