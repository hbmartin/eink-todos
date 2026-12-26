package me.haroldmartin.einktodos

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import me.haroldmartin.riso.RisoButton
import me.haroldmartin.riso.RisoButtonEmphasis
import me.haroldmartin.riso.RisoTextField
import me.haroldmartin.riso.RisoTheme
import me.haroldmartin.todos.sync.DueDate
import me.haroldmartin.todos.sync.EditSession
import me.haroldmartin.todos.sync.LocalState
import me.haroldmartin.todos.sync.Priority
import me.haroldmartin.todos.sync.TodoItem
import me.haroldmartin.todos.sync.TodoList
import me.haroldmartin.todos.sync.mergeText
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
private fun Destination(lists: List<TodoList>, selected: TodoList?, select: (String) -> Unit) {
    var isChoosing by remember { mutableStateOf(false) }
    Column {
        ListOption(selected?.let { "List · ${it.name} ▾" } ?: "Choose a list") { isChoosing = !isChoosing }
        if (isChoosing || selected == null) {
            lists.forEach { entry ->
                ListOption(entry.name) {
                    select(entry.id)
                    isChoosing = false
                }
            }
        }
    }
}

internal enum class SaveResult { SAVED, CHOOSE, FAILED }

/** The document behind an editor. */
internal interface TodoStore {
    /** Return a session that can save this draft now. Its own session stays while the row is intact. */
    suspend fun resume(editor: EditSession): EditSession?
    suspend fun save(editor: EditSession, value: TodoItem): SaveResult
}

/**
 * Two versions of one field that changed the same words. Keep both until the todo is saved, so the
 * person can compare them after choosing.
 */
internal class TextReview(private val field: TextFieldState) {
    @Immutable
    data class Versions(val start: String, val local: String, val mac: String)

    var versions by mutableStateOf<Versions?>(null)
        private set
    var isPending by mutableStateOf(false)
        private set

    fun choose(text: String) {
        field.setTextAndPlaceCursorAtEnd(text)
        isPending = false
    }

    // The field was edited from one text, and the todo now contains another.
    fun combine(from: String, to: String) {
        if (from == to) return
        // An unanswered choice still starts from the text that both devices changed.
        val start = versions?.takeIf { isPending }?.start ?: from
        val local = field.text.toString()
        val merged = mergeText(start, local, to)
        versions = if (merged == null) Versions(start, local, to) else null
        isPending = merged == null
        if (merged != null && merged != local) field.setTextAndPlaceCursorAtEnd(merged)
    }
}

// Keep the baseline (including text object IDs and Automerge heads) and
// the editable fields together, even while Settings owns the composition.
@Suppress("TooManyFunctions")
internal class EditorDraft(session: EditSession, private val scope: CoroutineScope) {
    var session by mutableStateOf(session)
        private set
    val item get() = session.initial
    val title = TextFieldState(item.title)
    val notes = TextFieldState(item.notes)
    val titleReview = TextReview(title)
    val notesReview = TextReview(notes)
    var list by mutableStateOf(item.listId)
    var due by mutableStateOf(item.due)
    var priority by mutableStateOf(item.priority)
    var isExpanded by mutableStateOf(item.id.isNotEmpty())
    var isSaving by mutableStateOf(false)
        private set
    var isSaved by mutableStateOf(false)
        private set

    var isChoosingRemoval by mutableStateOf(false)
        private set

    // Choosing the Mac's text can leave no edits. The choice itself is still worth keeping.
    val isDirty
        get() = isChoosingRemoval || isSaving || value() != item ||
            titleReview.versions != null || notesReview.versions != null
    val isUnsaved get() = isDirty && !isSaved

    // New todos have no ID, so each one stays a separate draft.
    fun isDraftOf(id: String?) = !id.isNullOrEmpty() && item.id == id && isUnsaved

    fun canSave(lists: List<TodoList>) = title.text.isNotBlank() && lists.any { it.id == list } &&
        !titleReview.isPending && !notesReview.isPending && !isSaving && !isSaved

    /**
     * Check the draft against the document before it can be saved. Every way back to an editor ends
     * here, because the todo can lose or regain its list while something else covers it.
     */
    suspend fun refresh(store: TodoStore) {
        val before = session
        val fresh = store.resume(before) ?: return
        if (session === before && !isSaving && !isSaved) continueWith(fresh)
    }

    private fun continueWith(fresh: EditSession) {
        if (fresh === session) return
        val old = item
        val next = fresh.initial
        titleReview.combine(old.title, next.title)
        notesReview.combine(old.notes, next.notes)
        if (list == old.listId) list = next.listId
        if (due == old.due) due = next.due
        if (priority == old.priority) priority = next.priority
        session = fresh
    }

    private fun value() = item.copy(
        title = title.text.toString(),
        notes = notes.text.toString(),
        listId = list,
        due = due,
        priority = priority,
    )

    fun save(lists: List<TodoList>, store: TodoStore) {
        if (!canSave(lists)) return
        isChoosingRemoval = false
        isSaving = true
        val editing = session
        val next = value()
        scope.launch {
            val result = store.save(editing, next)
            isSaved = result == SaveResult.SAVED
            isChoosingRemoval = result == SaveResult.CHOOSE
            isSaving = false
        }
    }

    fun dismissRemoval() {
        isChoosingRemoval = false
    }

    fun delete(repository: TodoRepository) {
        if (isSaving || !isChoosingRemoval) return
        isChoosingRemoval = false
        isSaving = true
        val editing = session
        val revision = repository.state.value.pairingRevision
        scope.launch {
            isSaved = repository.confirmDelete(editing, revision)
            isSaving = false
        }
    }
}

@Composable
internal fun Details(
    editor: EditorDraft,
    local: LocalState,
    repository: TodoRepository,
    close: () -> Unit,
) = with(editor) {
    if (isSaved) SideEffect { close() }
    LaunchedEffect(editor, local, isSaving) { refresh(repository) }
    val lists = local.snapshot.lists
    val selected = lists.find { it.id == list }
    if (isChoosingRemoval) {
        Dialog(onDismissRequest = ::dismissRemoval) {
            Surface(color = RisoTheme.colors.background) {
                Column(Modifier.padding(20.dp)) {
                    Form {
                        Heading("Keep or delete this todo?")
                        Text("You swiped away “${item.title}”. The timed deletion has been canceled.")
                        RisoButton(
                            onClick = { save(lists, repository) },
                            enabled = canSave(lists),
                            modifier = Modifier.fillMaxWidth(),
                            emphasis = RisoButtonEmphasis.Strong,
                        ) { Text("Keep and save") }
                        ListOption("Delete") { delete(repository) }
                        ListOption("Back to editing", ::dismissRemoval)
                    }
                }
            }
        }
    }
    Form {
        Heading(if (item.id.isEmpty()) "Add todo" else "Todo details")
        Reviewed("title", titleReview) {
            RisoTextField(
                state = title,
                label = "Title",
                modifier = Modifier.fillMaxWidth(),
                lineLimits = TextFieldLineLimits.SingleLine,
            )
        }
        Destination(lists, selected) { list = it }
        if (!isExpanded) {
            ListOption("Add details") { isExpanded = true }
        } else {
            Reviewed("notes", notesReview) {
                RisoTextField(state = notes, label = "Notes", modifier = Modifier.fillMaxWidth())
            }
            DuePicker(due) { due = it }
            ListOption("Priority · ${priority.name}") {
                priority = Priority.entries[(priority.ordinal + 1) % Priority.entries.size]
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RisoButton(onClick = close, enabled = !isSaving) { Text("Cancel") }
            RisoButton(
                onClick = { save(lists, repository) },
                enabled = canSave(lists),
                modifier = Modifier.weight(1f),
                emphasis = RisoButtonEmphasis.Strong,
            ) { Text("Save") }
        }
    }
}

@Composable
private fun Reviewed(name: String, review: TextReview, field: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        review.versions?.let { Versions(name, it, review) }
        if (!review.isPending) field()
    }
}

// Both versions stay in view after a choice, so part of the other one can still be typed back in.
@Composable
private fun Versions(name: String, versions: TextReview.Versions, review: TextReview) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("This device and your Mac changed the same part of the $name.", fontWeight = FontWeight.Bold)
        Text(if (review.isPending) "Choose a version. You can edit it before saving." else "Edit the $name below.")
        Text("This device: ${versions.local.ifEmpty { "(empty)" }}")
        ListOption("Use $name from this device") { review.choose(versions.local) }
        Text("Mac: ${versions.mac.ifEmpty { "(empty)" }}")
        ListOption("Use $name from Mac") { review.choose(versions.mac) }
    }
}

@Composable
private fun DuePicker(due: DueDate?, change: (DueDate?) -> Unit) {
    val context = LocalContext.current
    val date = due?.date ?: LocalDate.now()
    val time = due?.time ?: LocalTime.now()
    Column {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RisoButton(onClick = {
                DatePickerDialog(
                    context,
                    { _, year, month, day ->
                        change(DueDate(LocalDate.of(year, month + 1, day), due?.time, due?.zone))
                    },
                    date.year,
                    date.monthValue - 1,
                    date.dayOfMonth,
                ).show()
            }) { Text(due?.run { date.toString() } ?: "Add date") }
            if (due != null) {
                RisoButton(onClick = {
                    TimePickerDialog(
                        context,
                        { _, hour, minute ->
                            val zone = due.zone ?: ZoneId.systemDefault().id
                            change(DueDate(date, LocalTime.of(hour, minute), zone))
                        },
                        time.hour,
                        time.minute,
                        android.text.format.DateFormat.is24HourFormat(context),
                    ).show()
                }) { Text(due.time?.toString() ?: "Add time") }
            }
        }
        if (due != null) {
            due.zone?.let { Text(it) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (due.time != null) RisoButton(onClick = { change(DueDate(date)) }) { Text("Clear time") }
                RisoButton(onClick = { change(null) }) { Text("Clear date") }
            }
        }
    }
}
