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
        assertNull(browser.page(2).previous)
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
        assertNull(cold.launch(LaunchTarget(quickList = "work"), blank).previous)

        val browser = BrowserModel()
        val list = browser.page(1)
        browser.launch(LaunchTarget(quickList = "work"), blank)
        val typed = browser.launch(LaunchTarget(quickList = "work"), blank)
        assertSame(list, typed.previous)
        typed.type("Friday")
        val next = browser.launch(LaunchTarget(quickList = "work"), blank)
        assertSame(typed, next.previous)
        browser.back(next)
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
        val first = browser.launch(LaunchTarget(item = "a"), call)
        assertSame(draft, first.editor)
        assertSame(list, first.previous)
        assertNull(list.editor)

        val other = browser.launch(LaunchTarget(item = "b"), milk).type("Oat")
        val second = browser.launch(LaunchTarget(item = "a"), call)
        assertSame(draft, second.editor)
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

            browser.open(covering, EditSession(call.copy(title = "Call home"), null))
            val moved = checkNotNull(browser.page(1).editor)
            assertNotSame(draft, moved)
            assertEquals("Call home", moved.title.text.toString())
            assertEquals("Friday", moved.notes.text.toString())
            browser.back(browser.page(1))
            assertSame(covering, browser.page(1))
            assertNull(list.editor)
        } finally {
            doc.free()
        }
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
