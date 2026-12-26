package me.haroldmartin.einktodos

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import me.haroldmartin.todos.sync.TodoItem
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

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
        phone.repository.undo(tea.id)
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
        phone.repository.undo(eggs.id)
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
        phone.repository.undo(milk.id)
        phone.await { it.problem?.contains("Could not undo") == true }
        assertEquals(listOf("Milk"), phone.state.undoable())
        phone.isJournalBroken = false
        phone.repository.undo(milk.id)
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
}
