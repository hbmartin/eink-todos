package me.haroldmartin.einktodos

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlinx.coroutines.runBlocking
import me.haroldmartin.todos.sync.EditSession
import me.haroldmartin.todos.sync.TodoItem
import org.junit.Assert.assertEquals
import org.junit.Test

class BrowseTest {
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
