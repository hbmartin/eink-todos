package me.haroldmartin.einktodos

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlinx.coroutines.runBlocking
import me.haroldmartin.todos.sync.EditSession
import me.haroldmartin.todos.sync.TodoItem
import me.haroldmartin.todos.sync.applyCommand
import org.automerge.Document
import org.automerge.ObjectId
import org.automerge.ObjectType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.Date
import java.util.UUID

class BrowseTest {
    @Test
    fun repeatedLaunchesReturnToTheSameUnsavedEditor() {
        val browser = BrowserModel()
        val original = browser.page(1)
        original.open(EditSession(TodoItem("a", "work", "Call"), null))
        val editor = checkNotNull(original.editor)
        editor.notes.setTextAndPlaceCursorAtEnd("Friday")
        fun open(target: LaunchTarget, item: TodoItem? = null): Browse {
            browser.pending = target
            browser.show(target, 1, item?.let { EditSession(it, null) })
            assertNull(browser.pending)
            return browser.page(1)
        }
        val yesterday = open(LaunchTarget(missed = setOf("a", "b", "c")))
        val today = open(LaunchTarget(missed = setOf("d", "e")))
        assertNotSame(yesterday, today)
        assertEquals(setOf("d", "e"), today.missed)
        val remaining = TodoItem("e", "home", "New reminder")
        val single = open(LaunchTarget(item = "e"), remaining)
        assertEquals(remaining, single.editor?.item)
        browser.back(single)
        assertSame(editor, browser.page(1).editor)
        val again = open(LaunchTarget(item = "e"), remaining)
        assertNotSame(single, again)
        browser.back(again)
        val quick = open(LaunchTarget(quickList = "work"), TodoItem("", "work", ""))
        browser.back(quick)
        assertSame(editor, browser.page(1).editor)
        assertEquals("Friday", editor.notes.text.toString())
        assertNull(browser.page(2).editor)
        assertFalse(browser.hasPrevious)
    }

    private fun BrowserModel.launch(target: LaunchTarget, item: TodoItem): Browse {
        pending = target
        show(target, 1, EditSession(item, null))
        return page(1)
    }

    private fun Browse.type(text: String) = checkNotNull(editor).also { it.notes.setTextAndPlaceCursorAtEnd(text) }

    @Test
    fun repeatedQuickAddReplacesOnlyAnUntouchedDialog() {
        val blank = TodoItem("", "work", "")
        val cold = BrowserModel()
        cold.launch(LaunchTarget(quickList = "work"), blank)
        cold.launch(LaunchTarget(quickList = "work"), blank)
        // Back from here leaves the app and returns to the widget.
        assertFalse(cold.hasPrevious)

        val browser = BrowserModel()
        val list = browser.page(1)
        browser.launch(LaunchTarget(quickList = "work"), blank)
        val typed = browser.launch(LaunchTarget(quickList = "work"), blank)
        typed.type("Friday")
        val next = browser.launch(LaunchTarget(quickList = "work"), blank)
        browser.back(next)
        assertSame(typed, browser.page(1))
        browser.back(typed)
        assertSame(list, browser.page(1))
    }

    @Test
    fun reopeningACoveredTodoReturnsToItsDraft() {
        val call = TodoItem("a", "work", "Call")
        val milk = TodoItem("b", "home", "Buy milk")
        val browser = BrowserModel()
        val list = browser.page(1)
        list.filter = Filter.ALL
        list.open(EditSession(call, null))
        val draft = list.type("Friday")

        browser.launch(LaunchTarget(item = "b"), milk)
        assertSame(draft, browser.launch(LaunchTarget(item = "a"), call).editor)
        assertSame(list, browser.page(1))

        val other = browser.launch(LaunchTarget(item = "b"), milk).type("Oat")
        val second = browser.launch(LaunchTarget(item = "a"), call)
        assertSame(draft, second.editor)
        assertNull(list.editor)
        browser.back(second)
        assertSame(other, browser.page(1).editor)
        browser.back(browser.page(1))
        assertSame(list, browser.page(1))
        assertEquals(Filter.ALL, list.filter)
    }

    @Test
    fun missedListReturnsToACoveredDraft() {
        val call = TodoItem("a", "work", "Call")
        val browser = BrowserModel()
        val list = browser.page(1)
        list.open(EditSession(call, null))
        val draft = list.type("Friday")
        val target = LaunchTarget(missed = setOf("a", "b"))
        browser.pending = target
        browser.show(target, 1, null)
        val missed = browser.page(1)
        browser.open(missed, EditSession(call, null))
        assertSame(draft, browser.page(1).editor)
        browser.back(browser.page(1))
        assertSame(missed, browser.page(1))
        browser.open(missed, EditSession(TodoItem("b", "home", "Buy milk"), null))
        assertEquals("b", missed.editor?.item?.id)
    }

    @Test
    fun coveredDraftUsesTheFreshSessionAfterItsListIsRemoved() {
        val gone = UUID.randomUUID().toString()
        val doc = Document()
        try {
            doc.startTransaction().use { tx ->
                tx.set(ObjectId.ROOT, "schemaVersion", 1)
                val row = tx.set(tx.set(ObjectId.ROOT, "lists", ObjectType.MAP), gone, ObjectType.MAP)
                tx.set(row, "name", "Work")
                tx.set(row, "createdAt", Date())
                tx.set(row, "ext", ObjectType.MAP)
                tx.set(ObjectId.ROOT, "todos", ObjectType.MAP)
                tx.commit()
            }
            val call = TodoItem(doc.applyCommand(listOf("add", gone, "Call")), gone, "Call")
            val browser = BrowserModel()
            val list = browser.page(1)
            list.open(EditSession(call, doc))
            val draft = list.type("Friday")
            browser.launch(LaunchTarget(missed = setOf(call.id, "b")), TodoItem("c", "home", "Post"))
            val covering = browser.page(1)
            covering.editor = null

            val fresh = EditSession(call.copy(title = "Call home"), null)
            browser.open(covering, fresh)
            assertSame(draft, browser.page(1).editor)
            runBlocking {
                draft.refresh(object : TodoStore {
                    override suspend fun resume(editor: EditSession) = fresh
                    override suspend fun save(editor: EditSession, value: TodoItem) = SaveResult.FAILED
                })
            }
            assertSame(fresh, draft.session)
            assertEquals("Call home", draft.title.text.toString())
            assertEquals("Friday", draft.notes.text.toString())
            browser.back(browser.page(1))
            assertSame(covering, browser.page(1))
            assertNull(list.editor)
        } finally {
            doc.free()
        }
    }

    private fun BrowserModel.launchGroup(vararg ids: String): Browse {
        val target = LaunchTarget(missed = ids.toSet())
        pending = target
        show(target, 1, null)
        return page(1)
    }

    @Test
    fun launchesReturnToTheSelectedListAndFilter() {
        val call = TodoItem("a", "home", "Call")
        val milk = TodoItem("b", "home", "Buy milk")
        val browser = BrowserModel()
        val list = browser.page(1)
        list.select("work")
        list.filter = Filter.COMPLETED
        val position = list.scroll
        val launches = listOf<() -> Browse>(
            { browser.launch(LaunchTarget(item = "a"), call) },
            { browser.launch(LaunchTarget(item = "a"), call) },
            { browser.launchGroup("a", "b") },
            { browser.launchGroup("b", "c") },
            { browser.launch(LaunchTarget(item = "b"), milk) },
        )
        fun expectWork() {
            assertSame(list, browser.page(1))
            assertEquals("work", list.listId)
            assertEquals(Filter.COMPLETED, list.filter)
            assertSame(position, list.scroll)
            assertNull(list.editor)
            assertFalse(browser.hasPrevious)
        }
        // One Back is enough after each launch and after all of them.
        for (launch in launches) {
            browser.back(launch())
            expectWork()
        }
        browser.back(launches.map { it() }[launches.lastIndex])
        expectWork()

        // An open row without edits closes. Back goes to the list it came from.
        browser.open(list, EditSession(call, null))
        browser.back(browser.launch(LaunchTarget(item = "b"), milk))
        expectWork()
    }

    @Test
    fun rowOpenedInAMissedGroupReturnsToTheGroupFirst() {
        val browser = BrowserModel()
        val list = browser.page(1)
        list.select("work")
        val group = browser.launchGroup("a", "b")
        browser.open(group, EditSession(TodoItem("a", "home", "Call"), null))
        browser.back(group)
        assertSame(group, browser.page(1))
        assertEquals(MISSED, group.listId)
        browser.back(group)
        assertSame(list, browser.page(1))
    }

    @Test
    fun listPickedInAMissedGroupBecomesTheListToReturnTo() {
        val browser = BrowserModel()
        val list = browser.page(1)
        val group = browser.launchGroup("a", "b")
        group.select("home")
        group.filter = Filter.ALL
        browser.back(browser.launch(LaunchTarget(item = "c"), TodoItem("c", "work", "Post")))
        assertSame(group, browser.page(1))
        assertEquals("home", group.listId)
        assertEquals(Filter.ALL, group.filter)
        browser.back(group)
        assertSame(list, browser.page(1))
    }

    @Test
    fun quickAddReturnsToTheReminderItCovered() {
        val browser = BrowserModel()
        val list = browser.page(1)
        list.filter = Filter.COMPLETED
        val reminder = browser.launch(LaunchTarget(item = "a"), TodoItem("a", "home", "Call"))
        repeat(2) { browser.launch(LaunchTarget(quickList = "work"), TodoItem("", "work", "")) }
        assertEquals(PageKind.QUICK_ADD, browser.page(1).kind)
        browser.back(browser.page(1))
        assertSame(reminder, browser.page(1))
        browser.back(reminder)
        assertSame(list, browser.page(1))
        assertEquals(Filter.COMPLETED, list.filter)
    }

    @Test
    fun missingTodoLeavesTheCurrentPageAlone() {
        val browser = BrowserModel()
        val reminder = browser.launch(LaunchTarget(item = "a"), TodoItem("a", "home", "Call"))
        val gone = LaunchTarget(item = "gone")
        browser.pending = gone
        browser.show(gone, 1, null)
        assertNull(browser.pending)
        assertSame(reminder, browser.page(1))
    }

    @Test
    fun retainedEditorOwnsItsTextUntilClosed() = runBlocking {
        val first = TodoItem("a", "work", "Call dentist")
        val draft = EditorDraft(EditSession(first, null), this)
        draft.notes.setTextAndPlaceCursorAtEnd("Friday")
        val second = TodoItem("b", "home", "Buy milk")
        val other = EditorDraft(EditSession(second, null), this)
        assertEquals("Friday", draft.notes.text.toString())
        assertEquals(second.title, other.title.text.toString())
        assertEquals("", other.notes.text.toString())
    }
}
