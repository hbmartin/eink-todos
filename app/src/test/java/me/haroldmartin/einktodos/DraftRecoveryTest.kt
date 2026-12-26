package me.haroldmartin.einktodos

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.haroldmartin.todos.sync.EditSession
import me.haroldmartin.todos.sync.Priority
import me.haroldmartin.todos.sync.Replica
import me.haroldmartin.todos.sync.SyncStatus
import me.haroldmartin.todos.sync.TodoItem
import me.haroldmartin.todos.sync.applyCommand
import me.haroldmartin.todos.sync.map
import me.haroldmartin.todos.sync.snapshot
import org.automerge.Document
import org.automerge.ObjectId
import org.automerge.ObjectType
import org.automerge.repo.Repo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.Date
import java.util.UUID

/** Drafts whose todo loses its list on the Mac while another page covers the editor. */
class DraftRecoveryTest {
    private val directory = Files.createTempDirectory("draft")
    private val work = UUID.randomUUID().toString()
    private val home = UUID.randomUUID().toString()
    private val mac = Document()
    private val repo = Repo.load()
    private val status = SyncStatus(repo.create().get().url)
    private var phone = Replica(directory.resolve("local"))
    private val browser = BrowserModel()

    // The same calls that TodoRepository makes, without Android storage.
    private val store = object : TodoStore {
        override suspend fun resume(editor: EditSession) = phone.resume(editor)
        override suspend fun save(editor: EditSession, value: TodoItem) =
            runCatching { phone.save(editor, value); SaveResult.SAVED }.getOrDefault(SaveResult.FAILED)
    }

    init {
        mac.startTransaction().use { tx ->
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
        sync()
    }

    @After
    fun clean() {
        phone.close()
        repo.close()
        mac.free()
        directory.toFile().deleteRecursively()
    }

    private fun sync() = phone.merge(mac, status)

    private fun restart() {
        phone.close()
        phone = Replica(directory.resolve("local"))
    }

    private fun add(title: String, notes: String = ""): TodoItem {
        val before = phone.state.snapshot.items.map { it.id }
        val item = TodoItem("", work, title, notes, priority = Priority.LOW)
        phone.save(phone.edit(item), item)
        sync()
        return phone.state.snapshot.items.single { it.id !in before }
    }

    private fun removeWork() {
        mac.startTransaction().use {
            it.delete(it.map(ObjectId.ROOT, "lists"), work)
            it.commit()
        }
        sync()
    }

    private fun tap(target: LaunchTarget): Browse {
        browser.pending = target
        browser.show(target, 1, target.item?.let(phone::open))
        return browser.page(1)
    }

    /** What Details does whenever it shows an editor. */
    private fun shown(): EditorDraft = checkNotNull(browser.page(1).editor).also { draft ->
        runBlocking { draft.refresh(store) }
    }

    private fun save(draft: EditorDraft): Boolean = runBlocking {
        draft.save(phone.state.snapshot.lists, store)
        draft.isSaved
    }

    private fun edit(item: TodoItem): EditorDraft {
        val page = browser.page(1)
        page.editor = EditorDraft(checkNotNull(phone.open(item.id)), CoroutineScope(Dispatchers.Unconfined))
        return checkNotNull(page.editor)
    }

    private fun EditorDraft.type(title: String? = null, notes: String? = null) {
        title?.let(this.title::setTextAndPlaceCursorAtEnd)
        notes?.let(this.notes::setTextAndPlaceCursorAtEnd)
    }

    private fun expectOneTodo(removed: String): TodoItem {
        restart()
        repeat(3) { sync() }
        val saved = mac.snapshot().items.single()
        assertNotEquals(removed, saved.id)
        assertEquals(home, saved.listId)
        assertTrue(phone.state.drafts.orphaned.isEmpty())
        return saved
    }

    private fun assertNotEquals(first: String, second: String) = assertFalse(first == second)

    @Test
    fun independentMacEditsSurviveReassignment() {
        val item = add("Milk", "Milk")
        val draft = edit(item)
        draft.type("Milk and eggs", "Milk and eggs 🥚")
        tap(LaunchTarget(missed = setOf("x", "y")))
        mac.applyCommand(listOf("edit", item.id, "Buy Milk"))
        mac.applyCommand(listOf("notes", item.id, "Buy Milk"))
        mac.applyCommand(listOf("priority", item.id, "3"))
        removeWork()
        restart()
        browser.back(browser.page(1))
        assertSame(draft, shown())
        assertEquals("Buy Milk and eggs", draft.title.text.toString())
        assertEquals("Buy Milk and eggs 🥚", draft.notes.text.toString())
        // The old list is gone, so the todo needs a destination.
        assertFalse(save(draft))
        draft.list = home
        assertTrue(save(draft))
        val saved = expectOneTodo(item.id)
        assertEquals("Buy Milk and eggs", saved.title)
        assertEquals("Buy Milk and eggs 🥚", saved.notes)
        assertEquals(Priority.HIGH, saved.priority)
    }

    @Test
    fun identicalEditsAreKeptOnce() {
        val item = add("Milk", "Milk")
        val draft = edit(item)
        draft.type("Buy Milk", "Buy Milk and eggs")
        mac.applyCommand(listOf("edit", item.id, "Buy Milk"))
        mac.applyCommand(listOf("notes", item.id, "Buy Milk"))
        removeWork()
        shown()
        draft.list = home
        assertTrue(save(draft))
        val saved = expectOneTodo(item.id)
        assertEquals("Buy Milk", saved.title)
        assertEquals("Buy Milk and eggs", saved.notes)
    }

    // Each way back to the draft has to end with one saved todo.
    @Test
    fun everyRouteRestoresADraftThatCanBeSaved() {
        val routes = mapOf<String, (TodoItem) -> Unit>(
            "Back" to { browser.back(browser.page(1)) },
            "Repeat tap" to { tap(LaunchTarget(item = it.id)) },
            "Needs a list" to { browser.open(browser.page(1), checkNotNull(phone.open(it.id))) },
            "Still open" to { browser.back(browser.page(1)) },
        )
        for ((name, route) in routes) {
            val item = add("Call $name")
            val draft = edit(item)
            draft.type(notes = "Friday")
            if (name != "Still open") tap(LaunchTarget(missed = setOf("x", "y")))
            removeWork()
            if (name != "Still open") route(item)
            assertSame(name, draft, shown())
            assertEquals(name, "Friday", draft.notes.text.toString())
            draft.list = home
            assertTrue(name, save(draft))
            sync()
            val saved = mac.snapshot().items.single { it.title == "Call $name" }
            assertEquals(name, home, saved.listId)
            assertEquals(name, "Friday", saved.notes)
            assertNotEquals(item.id, saved.id)
            // A second Save of the same draft must not add another todo.
            assertEquals(name, SaveResult.FAILED, runBlocking { store.save(draft.session, item.copy(listId = home)) })
            restoreWork()
            browser.page(2)
        }
        repeat(3) { sync() }
        assertEquals(routes.size, mac.snapshot().items.size)
    }

    private fun restoreWork() {
        mac.startTransaction().use { tx ->
            val row = tx.set(tx.map(ObjectId.ROOT, "lists"), work, ObjectType.MAP)
            tx.set(row, "name", "Work")
            tx.set(row, "createdAt", Date())
            tx.set(row, "ext", ObjectType.MAP)
            tx.commit()
        }
        sync()
    }

    @Test
    fun conflictingWordsNeedAChoiceForEachField() {
        val item = add("Call dentist", "Bring card")
        val draft = edit(item)
        draft.type("Call doctor", "Bring cash")
        tap(LaunchTarget(missed = setOf("x", "y")))
        mac.applyCommand(listOf("edit", item.id, "Call surgeon"))
        mac.applyCommand(listOf("notes", item.id, "Bring passport"))
        removeWork()
        tap(LaunchTarget(item = item.id))
        assertSame(draft, shown())
        draft.list = home
        assertEquals("Call doctor", draft.titleReview.versions?.local)
        assertEquals("Call surgeon", draft.titleReview.versions?.mac)
        assertFalse(draft.canSave(phone.state.snapshot.lists))
        assertFalse(save(draft))

        draft.titleReview.choose("Call surgeon")
        assertEquals("Call surgeon", draft.title.text.toString())
        // Notes still need a choice.
        assertFalse(save(draft))
        draft.notesReview.choose("Bring cash")
        draft.type(notes = "Bring cash and passport")

        // Leave again and return. Nothing asks for the same choice twice.
        tap(LaunchTarget(missed = setOf("x", "z")))
        browser.back(browser.page(1))
        assertSame(draft, shown())
        assertFalse(draft.titleReview.isPending || draft.notesReview.isPending)
        assertTrue(save(draft))
        val saved = expectOneTodo(item.id)
        assertEquals("Call surgeon", saved.title)
        assertEquals("Bring cash and passport", saved.notes)
    }

    @Test
    fun choosingTheMacVersionIsStillADraft() {
        val item = add("Call dentist")
        val draft = edit(item)
        draft.type("Call doctor")
        mac.applyCommand(listOf("edit", item.id, "Call surgeon"))
        removeWork()
        shown().titleReview.choose("Call surgeon")
        assertTrue(draft.isUnsaved)
        val other = tap(LaunchTarget(missed = setOf("x", "y")))
        browser.back(other)
        assertSame(draft, shown())
        assertEquals("Call surgeon", draft.title.text.toString())
        assertFalse(draft.titleReview.isPending)
    }

    @Test
    fun unansweredChoiceFollowsTheTodoBackToItsList() {
        val item = add("Call dentist")
        val draft = edit(item)
        draft.type("Call doctor")
        mac.applyCommand(listOf("edit", item.id, "Call surgeon"))
        removeWork()
        assertTrue(shown().titleReview.isPending)
        // A later session has the Android wording too, so the question answers itself.
        val listed = EditSession(item.copy(title = "Please Call doctor"), null)
        runBlocking {
            draft.refresh(object : TodoStore by store {
                override suspend fun resume(editor: EditSession) = listed
            })
        }
        assertEquals("Please Call doctor", draft.title.text.toString())
        assertFalse(draft.titleReview.isPending)
        assertNull(draft.titleReview.versions)
    }

    @Test
    fun intactRowKeepsItsOriginalEditingSession() {
        val item = add("Milk", "Milk")
        val draft = edit(item)
        val session = draft.session
        draft.type(notes = "Milk and eggs")
        mac.applyCommand(listOf("notes", item.id, "Buy Milk"))
        sync()
        assertSame(session, shown().session)
        restart()
        assertSame(session, shown().session)
        assertTrue(save(draft))
        sync()
        assertEquals("Buy Milk and eggs", mac.snapshot().items.single().notes)
    }

    @Test
    fun todoDeletedOnTheMacIsNotRecreated() {
        val item = add("Milk")
        val draft = edit(item)
        val session = draft.session
        draft.type(notes = "Oat")
        mac.applyCommand(listOf("delete", item.id))
        sync()
        assertSame(session, shown().session)
        assertFalse(save(draft))
        assertEquals("Oat", draft.notes.text.toString())
        assertTrue(phone.state.snapshot.items.isEmpty())
    }

    @Test
    fun sameAdditionWithinAReplacementIsDeliveredOnce() {
        val item = add("Buy milk")
        val draft = edit(item)
        draft.type("Buy milk today")
        mac.applyCommand(listOf("edit", item.id, "Buy bread today"))
        removeWork()
        assertSame(draft, shown())
        draft.list = home
        assertFalse(draft.titleReview.isPending)
        assertTrue(save(draft))
        assertEquals("Buy bread today", expectOneTodo(item.id).title)
    }

    @Test
    fun competingAdditionsWithinAReplacementRequireAChoice() {
        val item = add("Call Mom", "Milk")
        val draft = edit(item)
        draft.type("Call Mom tomorrow", "Buy Milk")
        mac.applyCommand(listOf("notes", item.id, "Buy bread"))
        mac.applyCommand(listOf("edit", item.id, "Call Dad today"))
        removeWork()
        assertSame(draft, shown())
        draft.list = home
        assertFalse("Save was allowed for " + draft.title.text, draft.canSave(phone.state.snapshot.lists))
        assertEquals("Call Mom tomorrow", draft.titleReview.versions?.local)
        assertEquals("Call Dad today", draft.titleReview.versions?.mac)
        assertEquals("Buy bread", draft.notes.text.toString())
        draft.titleReview.choose("Call Dad today")
        assertTrue(save(draft))
        assertEquals("Buy bread", expectOneTodo(item.id).notes)
    }
}
