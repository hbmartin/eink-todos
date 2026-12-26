package me.haroldmartin.einktodos

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.haroldmartin.todos.sync.TodoItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * One interrupted save across real processes. scripts/android-interop.py stops the app after each
 * phase. The document directory loses read access, so its sync fails after the rename.
 */
@RunWith(AndroidJUnit4::class)
class ProcessRestartTest {
    private val target get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val repository get() = target.todos

    private fun requirePhase(name: String) {
        assumeTrue(target.packageName.endsWith(".sandbox"))
        assumeTrue(InstrumentationRegistry.getArguments().getString("phase") == name)
    }

    private fun await(predicate: (ScreenState) -> Boolean): ScreenState = runBlocking {
        try {
            withTimeout(30_000) { repository.state.first(predicate) }
        } catch (failure: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("Last state ${repository.state.value}", failure)
        }
    }

    private fun document(): File = checkNotNull(target.noBackupFilesDir.listFiles()).single { it.isDirectory }
    private fun ScreenState.todo(title: String): TodoItem = items.single { it.title == title }

    private fun completeFromNotification(todo: TodoItem) {
        val action = target.missed(todo).actions.single { it.title == "Complete" }
        val done = CountDownLatch(1)
        // This callback comes after the receiver has finished its asynchronous work.
        action.actionIntent.send(0, { _, _, _, _, _ -> done.countDown() }, null)
        assertTrue(done.await(20, TimeUnit.SECONDS))
    }

    private fun expectFinished(state: ScreenState) {
        assertEquals(listOf("Bread", "Eggs", "Milk"), state.items.map { it.title }.sorted())
        assertTrue(state.todo("Milk").completed && state.todo("Eggs").completed)
        assertTrue(state.removing.isEmpty())
        assertEquals(4, state.local.pending)
    }

    @Test fun prepare() {
        requirePhase("prepare")
        // Leave the files for the next process. Do not close this sandbox.
        Sandbox().run {
            listOf("Milk", "Eggs", "Tea").forEach { add(it) }
            install()
        }
    }

    @Test fun interruptWithQueuedTaps() {
        requirePhase("interrupt")
        val state = await { it.isReady && it.items.size == 3 }
        assertTrue(document().setReadable(false))
        CoroutineScope(Dispatchers.Default).launch {
            val item = TodoItem("", state.todo("Milk").listId, "Bread")
            repository.save(checkNotNull(repository.edit(item)), item)
        }
        await { it.isSaveBlocked }
        // Each tap must supersede a different swipe even with the checkpoint blocked.
        repository.remove(state.todo("Milk"))
        repository.remove(state.todo("Eggs"))
        await { it.removing.size == 2 }
        BoundWidget(target).use { widget -> repeat(2) { widget.complete(state.todo("Milk")) } }
        val journal = target.noBackupFilesDir.resolve("actions")
        val recorded = journal.length()
        completeFromNotification(state.todo("Eggs"))
        assertTrue(journal.length() > recorded)
        assertTrue(repository.state.value.removing.isEmpty())
        repository.remove(state.todo("Tea"))
        await { it.removing.isNotEmpty() }
        assertTrue(repository.state.value.isSaveBlocked)
    }

    @Test fun retryAfterRestart() {
        requirePhase("retry")
        await { it.isReady && it.isSaveBlocked }
        repository.retryLocalSave()
        await { it.problem?.startsWith("Still unable to save") == true }
        assertTrue(document().setReadable(true))
        repository.retryLocalSave()
        expectFinished(await { !it.isSaveBlocked && it.removing.isEmpty() })
    }

    @Test fun nothingRepeatsAfterAnotherRestart() {
        requirePhase("finished")
        val state = await { it.isReady && it.items.isNotEmpty() }
        expectFinished(state)
        // A stale widget row and an old notification can still be tapped.
        BoundWidget(target).use { it.complete(state.todo("Milk")) }
        completeFromNotification(state.todo("Eggs"))
        repository.retryLocalSave()
        runBlocking { repository.reschedule() }
        expectFinished(repository.state.value)
    }

    @Test fun saveWinsBeforeProcessStops() {
        requirePhase("choose")
        val item = await { it.isReady }.todo("Bread")
        repository.remove(item)
        await { it.removing.isNotEmpty() }
        val result = runBlocking {
            repository.save(checkNotNull(repository.open(item.id)), item.copy(title = "Unsaved"))
        }
        assertEquals(SaveResult.CHOOSE, result)
    }

    @Test fun restartBeforeAnswerKeepsSavedVersion() {
        requirePhase("kept")
        expectFinished(await { it.isReady })
    }

    @Test fun stopDuringUnverifiedUndo() {
        requirePhase("undo")
        await { it.isReady }
        Sandbox().run {
            val milk = add("Milk")
            val tea = add("Tea")
            install()
            start()
            repository.remove(milk)
            repository.remove(tea)
            val rows = await { it.removing.size == 2 }.removing
            isJournalBroken = true
            isRollbackBroken = true
            repository.undo(rows.single { it.todo.id == milk.id })
            await { it.pause == SavePause.JOURNAL }
        }
    }

    @Test fun keepOnlyIdentifiableUndoAfterExpiry() {
        requirePhase("undoKept")
        verifyMilk()
    }

    private fun verifyMilk() {
        val state = await { it.isReady }
        assertEquals(listOf("Milk"), state.items.map { it.title })
        assertEquals(1, state.local.pending)
        assertTrue(state.removing.isEmpty() && !state.isSaveBlocked)
    }

    @Test fun undoStillKeptAfterSecondRestart() {
        requirePhase("undoAgain")
        verifyMilk()
    }

    @Test fun directoryFailureQueuesWidgetAndReminder() {
        requirePhase("directory")
        await { it.isReady }
        Sandbox().run {
            val milk = add("Milk")
            val eggs = add("Eggs")
            install()
            start()
            isJournalDirectoryBroken = true
            start()
            assertEquals(SavePause.DIRECTORY, state.pause)
            BoundWidget(target).use { widget -> repeat(2) { widget.complete(milk) } }
            val size = actions.length()
            repeat(2) { completeFromNotification(eggs) }
            assertTrue(actions.length() > size)
            assertEquals(0, state.local.pending)
            assertTrue(state.items.none { it.completed })
            repository.retryLocalSave()
            await { it.message?.startsWith("Still unable") == true }
            assertEquals(SavePause.DIRECTORY, state.pause)
        }
    }

    private fun verifyCompletions() {
        val state = await { it.isReady }
        assertTrue(state.todo("Milk").completed && state.todo("Eggs").completed)
        assertEquals(2, state.local.pending)
        assertTrue(state.removing.isEmpty() && !state.isSaveBlocked)
    }

    @Test fun directoryRecoveredAfterRestart() {
        requirePhase("applied")
        verifyCompletions()
    }

    @Test fun directoryCompletionsDoNotRepeat() {
        requirePhase("appliedAgain")
        verifyCompletions()
    }
}
