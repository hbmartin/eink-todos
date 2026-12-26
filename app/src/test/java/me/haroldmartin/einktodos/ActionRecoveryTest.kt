package me.haroldmartin.einktodos

import me.haroldmartin.todos.sync.Drafts
import me.haroldmartin.todos.sync.LocalState
import me.haroldmartin.todos.sync.Snapshot
import me.haroldmartin.todos.sync.TodoItem
import me.haroldmartin.todos.sync.TodoList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionRecoveryTest {
    private val work = TodoList("work", "Work")
    private val open = TodoItem("a", work.id, "Milk")
    private val done = TodoItem("b", work.id, "Tea", completed = true)
    private val state = ScreenState(
        local = LocalState(Snapshot(listOf(work), listOf(open, done))),
        failures = listOf(open, done).flatMap { todo ->
            Operation.entries.map { ActionKey(todo.id, it) }
        }.associateWith { "Retry" },
    )

    @Test fun actionableWarningsFollowMacChangesIndependentlyOfTheCurrentFilter() {
        val initial = state.withCurrentFailures()
        assertEquals(
            setOf(
                ActionKey(open.id, Operation.COMPLETE), ActionKey(done.id, Operation.REOPEN),
                ActionKey(open.id, Operation.REMOVE), ActionKey(done.id, Operation.REMOVE),
            ),
            initial.failures.keys,
        )
        val page = BrowserModel().page(1)
        assertSame(initial, initial.withCurrentFailures())
        val changed = listOf(open.copy(completed = true), done.copy(completed = false))
        val updated = initial.copy(local = LocalState(Snapshot(listOf(work), changed))).withCurrentFailures()
        assertEquals(setOf(open.id, done.id).map { ActionKey(it, Operation.REMOVE) }.toSet(), updated.failures.keys)
        assertTrue(updated.copy(local = LocalState()).withCurrentFailures().failures.isEmpty())
    }

    @Test fun needsAListRowsHaveNoCompleteReopenOrSwipeAction() {
        val unlisted = LocalState(
            Snapshot(items = listOf(open, done)),
            Drafts(emptyList(), listOf(open)),
        )
        assertTrue(state.copy(local = unlisted).withCurrentFailures().failures.isEmpty())
    }

    @Test fun onlyActiveSwipeSupportsUndoAndItSupersedesRemove() {
        for (item in listOf(open, done)) {
            val swipe = Removal(item, "first", true)
            val current = state.copy(removing = listOf(swipe)).withCurrentFailures()
            val undo = ActionKey(item.id, Operation.UNDO)
            val same = ActionKey(item.id, if (item.completed) Operation.COMPLETE else Operation.REOPEN)
            assertTrue(undo in current.failures)
            assertTrue(same in current.failures)
            assertTrue(ActionKey(item.id, Operation.REMOVE) !in current.failures)
            val expired = current.copy(removing = listOf(swipe.copy(isUndoable = false))).withCurrentFailures()
            assertEquals(current.failures - undo - same, expired.failures)
            assertEquals(expired.failures, current.copy(removing = emptyList()).withCurrentFailures().failures)
        }
    }

    @Test fun widgetRecoveryInstructionTakesPrecedenceOverOldErrors() {
        val old = state.copy(message = "Still unable to save")
        for (pause in SavePause.entries) {
            val paused = old.copy(pause = pause)
            assertTrue(paused.recoveryNotice.endsWith("Open the app to retry."))
            val review = paused.copy(review = ActionReview(paused.local, emptyList()))
            assertEquals("Open the app to review pending changes.", review.recoveryNotice)
        }
    }
}
