package me.haroldmartin.einktodos

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import me.haroldmartin.riso.RisoButton
import me.haroldmartin.riso.RisoButtonEmphasis
import me.haroldmartin.riso.RisoCheckbox
import me.haroldmartin.riso.RisoTheme
import me.haroldmartin.todos.sync.EditSession
import me.haroldmartin.todos.sync.Priority
import me.haroldmartin.todos.sync.TodoItem
import me.haroldmartin.todos.sync.TodoList
import kotlinx.coroutines.launch

private val swipeDistance = 96.dp
private const val DRAFTS = "drafts"

internal enum class Filter(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    COMPLETED("Completed"),
}

internal class BrowserModel : ViewModel() {
    @Suppress("AvoidVarsExceptWithDelegate") // This cache does not drive recomposition.
    private var current: Browse? = null

    fun page(intent: Intent, revision: Int): Browse = current?.takeIf { it.revision == revision }
        ?: Browse(intent, revision, viewModelScope).also { current = it }
}

internal class Browse(intent: Intent, val revision: Int, private val scope: kotlinx.coroutines.CoroutineScope) {
    val isQuickAdd = intent.hasExtra(QUICK_ADD)
    val missed = intent.getStringArrayExtra(MISSED).orEmpty().toSet().also { intent.removeExtra(MISSED) }
    var listId by mutableStateOf(if (missed.isEmpty()) null else MISSED)
    var isPicking by mutableStateOf(false)
    var filter by mutableStateOf(Filter.ACTIVE)
    var editor by mutableStateOf<EditorDraft?>(null)
    var hasHandledIntent by mutableStateOf(false)

    fun open(session: EditSession) {
        editor = EditorDraft(session, scope)
    }

    fun select(id: String?) {
        listId = id
        isPicking = false
    }

    fun visible(state: ScreenState): List<TodoItem> {
        if (listId == DRAFTS) return state.local.drafts.orphaned
        val list = state.local.snapshot.lists.find { it.id == listId }
        return state.items.filter { todo ->
            val isMatch = filter == Filter.ALL || todo.completed == (filter == Filter.COMPLETED)
            val isInScope = if (listId == MISSED) todo.id in missed else list == null || todo.listId == list.id
            isMatch && isInScope && state.removing.none { it.id == todo.id }
        }
    }
}

@Composable
internal fun TodosScreen(repository: TodoRepository, state: ScreenState, intent: Intent, browser: BrowserModel) {
    val page = browser.page(intent, state.pairingRevision)
    val lists = state.local.snapshot.lists
    LaunchedEffect(page, state.local.initialized) {
        if (state.local.initialized && !page.hasHandledIntent) {
            val id = intent.getStringExtra(OPEN_ITEM)
            val list = intent.getStringExtra(QUICK_ADD)
            val item = state.items.find { it.id == id }
            if (item != null) repository.edit(item)?.let(page::open)
            if (list != null) repository.edit(TodoItem("", list, ""))?.let(page::open)
            page.hasHandledIntent = true
            intent.removeExtra(OPEN_ITEM)
            intent.removeExtra(QUICK_ADD)
        }
    }
    BackHandler(page.editor != null || page.isPicking) {
        page.editor = null
        page.isPicking = false
    }
    Column {
        val selected = page.editor
        when {
            selected != null && page.isQuickAdd -> WidgetAdd(selected, lists, repository)
            selected != null -> Details(selected, lists, repository) { page.editor = null }
            page.isPicking -> ListPicker(state, page)
            else -> TodoListView(state, page, repository)
        }
    }
}

@Composable
private fun ListPicker(state: ScreenState, page: Browse) {
    Form {
        Heading("Choose a list")
        ListOption("All lists") { page.select(null) }
        if (state.local.drafts.orphaned.isNotEmpty()) {
            ListOption("Needs a list") { page.select(DRAFTS) }
        }
        state.local.snapshot.lists.forEach { list -> ListOption(list.name) { page.select(list.id) } }
    }
}

@Composable
private fun WidgetAdd(editor: EditorDraft, lists: List<TodoList>, repository: TodoRepository) {
    val activity = LocalActivity.current
    Dialog(onDismissRequest = { activity?.finish() }) {
        Surface(color = RisoTheme.colors.background) {
            Column(Modifier.padding(horizontal = 18.dp)) {
                Details(editor, lists, repository) { activity?.finish() }
            }
        }
    }
}

@Composable
private fun TodoListView(state: ScreenState, page: Browse, repository: TodoRepository) {
    val scope = rememberCoroutineScope()
    val open: (TodoItem) -> Unit = { item -> scope.launch { repository.edit(item)?.let(page::open) } }
    val rows = page.visible(state)
    val drafts = state.local.drafts.orphaned
    val isDraft = page.listId == DRAFTS
    Column {
        Summary(state)
        ListControls(state.local.snapshot.lists, page, open)
        LazyColumn(Modifier.heightIn(max = 180.dp)) {
            items(state.removing, key = { it.id }) { todo ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Removed “${todo.title}”", Modifier.weight(1f), maxLines = 1)
                    RisoButton(onClick = { repository.undo(todo.id) }) { Text("Undo") }
                }
            }
        }
        LazyColumn {
            if (drafts.isNotEmpty() && !isDraft) {
                item { ListOption("Needs a list (${drafts.size})") { page.select(DRAFTS) } }
            }
            if (rows.isEmpty()) {
                item {
                    val isEmpty = state.local.snapshot.lists.isEmpty()
                    Text(
                        if (isEmpty) "Waiting for shared lists from your Mac." else "No todos in this view.",
                        Modifier.padding(vertical = 20.dp),
                    )
                }
            }
            items(rows, key = { it.id }) { todo ->
                TodoRow(
                    todo = todo,
                    draft = isDraft,
                    onEdit = { open(todo) },
                    onComplete = { scope.launch { repository.complete(todo.id, !todo.completed) } },
                    onRemove = { repository.remove(todo) },
                )
            }
        }
    }
}

@Composable
private fun ListControls(lists: List<TodoList>, page: Browse, open: (TodoItem) -> Unit) {
    val current = lists.find { it.id == page.listId }
    val name = when (page.listId) {
        DRAFTS -> "Needs a list"
        MISSED -> "Missed reminders"
        else -> current?.name ?: "All lists"
    }
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            RisoButton(onClick = { page.isPicking = true }, modifier = Modifier.weight(1f)) { Text("$name ▾") }
            RisoButton(
                onClick = { open(TodoItem("", current?.id ?: lists.singleOrNull()?.id.orEmpty(), "")) },
                enabled = lists.isNotEmpty(),
                emphasis = RisoButtonEmphasis.Strong,
            ) { Text("＋ Add") }
        }
        if (page.listId != DRAFTS) {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                Filter.entries.forEach { option ->
                    val isSelected = page.filter == option
                    RisoButton(
                        onClick = { page.filter = option },
                        modifier = Modifier.weight(1f),
                        emphasis = if (isSelected) RisoButtonEmphasis.Strong else RisoButtonEmphasis.Standard,
                    ) { Text(option.label) }
                }
            }
        }
    }
}

@Composable
private fun Summary(state: ScreenState) {
    Column(Modifier.padding(vertical = 10.dp)) {
        val pending = state.local.pending
        Text(if (pending == 0) state.status else "${state.status} · $pending waiting")
        if (state.hasWarning) {
            val warning = if (state.isFresh) "Check Reminders on your Mac" else "Last report from Mac · Check Reminders"
            Text(warning, fontWeight = FontWeight.Bold)
        }
        val context = LocalContext.current
        val hasTimed = state.items.any { !it.completed && it.due?.time != null }
        if (hasTimed && !context.notificationsAllowed()) Text("Allow notifications in Settings for timed alerts.")
        if (state.local.snapshot.invalidRows > 0) Text("Some items could not be read.")
    }
}

@Composable
internal fun ListOption(name: String, select: () -> Unit) {
    RisoButton(onClick = select, modifier = Modifier.fillMaxWidth()) { Text(name) }
}

@Composable
private fun TodoRow(
    todo: TodoItem,
    draft: Boolean,
    onEdit: () -> Unit,
    onComplete: () -> Unit,
    onRemove: () -> Unit,
) {
    val latestRemove by androidx.compose.runtime.rememberUpdatedState(onRemove)
    Column {
        Rule()
        Row(
            Modifier.fillMaxWidth().pointerInput(todo.id, draft) {
                // The drag accumulator lives only for the duration of this pointer handler.
                @Suppress("AvoidVarsExceptWithDelegate")
                var distance = 0f
                detectHorizontalDragGestures(
                    onDragStart = { distance = 0f },
                    onHorizontalDrag = { _, delta -> distance += delta },
                    onDragEnd = { if (!draft && distance < -swipeDistance.toPx()) latestRemove() },
                )
            },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!draft) RisoCheckbox(checked = todo.completed, onCheckedChange = { onComplete() })
            Column(Modifier.weight(1f).clickable(onClick = onEdit).padding(vertical = 14.dp, horizontal = 8.dp)) {
                TodoLabel(todo)
            }
        }
    }
}

@Composable
private fun TodoLabel(todo: TodoItem) {
    Column {
        Text(
            todo.title,
            textDecoration = if (todo.completed) TextDecoration.LineThrough else TextDecoration.None,
            fontWeight = if (todo.priority == Priority.HIGH) FontWeight.Bold else FontWeight.Normal,
        )
        val info = listOfNotNull(
            todo.due?.run { encode().replaceFirst('T', ' ') },
            todo.priority.takeUnless { it == Priority.NONE }?.name,
        )
        if (info.isNotEmpty()) Text(info.joinToString(" · "))
    }
}
