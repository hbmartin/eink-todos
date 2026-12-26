package me.haroldmartin.einktodos

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlinx.coroutines.runBlocking
import me.haroldmartin.todos.sync.EditSession
import me.haroldmartin.todos.sync.TodoItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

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
