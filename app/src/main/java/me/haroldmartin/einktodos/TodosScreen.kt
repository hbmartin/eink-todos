package me.haroldmartin.einktodos

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import me.haroldmartin.riso.RisoButton
import me.haroldmartin.riso.RisoButtonEmphasis
import me.haroldmartin.riso.RisoCard
import me.haroldmartin.riso.RisoCheckbox
import me.haroldmartin.riso.RisoDialog
import me.haroldmartin.riso.RisoOptionGroup
import me.haroldmartin.riso.RisoSwitchRow
import me.haroldmartin.riso.RisoTheme
import me.haroldmartin.todos.sync.EditSession
import me.haroldmartin.todos.sync.ListColor
import me.haroldmartin.todos.sync.LocalState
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

// Each delivery has its own identity, even when the same widget row is tapped twice.
@Suppress("UseDataClass")
internal class LaunchTarget(
    val item: String? = null,
    val quickList: String? = null,
    val missed: Set<String> = emptySet(),
)

// The first page is the list that the person is browsing. Widgets and notifications open pages above
// it, so Back always returns to that list and filter. A quick add from the home screen has none beneath.
internal class BrowserModel : ViewModel() {
    @Suppress("AvoidMutableCollections")
    private val pages = mutableStateListOf<Browse>()
    var pending by mutableStateOf<LaunchTarget?>(null)
    var isPagingEnabled by mutableStateOf(false)
    val hasPrevious get() = pages.size > 1

    // Keep the target queued while the list screen shows connection status and access to Settings.
    fun isOpeningTarget(state: ScreenState) = pending != null && state.local.initialized

    fun receive(intent: Intent) {
        // Recents restarts a finished task with the intent from its last tap.
        val isReplay = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (isReplay) return
        val item = intent.getStringExtra(OPEN_ITEM)
        val quick = intent.getStringExtra(QUICK_ADD)
        val missed = intent.getStringArrayExtra(MISSED).orEmpty().toSet()
        if (item == null && quick == null && missed.isEmpty()) return
        pending = LaunchTarget(item, quick, missed)
        intent.removeExtra(OPEN_ITEM)
        intent.removeExtra(QUICK_ADD)
        intent.removeExtra(MISSED)
    }

    fun page(revision: Int): Browse {
        val top = pages.lastOrNull()
        if (top?.revision == revision) return top
        pages.clear()
        return Browse(revision, viewModelScope).also { pages.add(it) }
    }

    fun show(target: LaunchTarget, revision: Int, session: EditSession?) {
        if (pending !== target) return
        pending = null
        if (pages.lastOrNull()?.revision != revision) pages.clear()
        if (resume(target.item) || (session == null && target.missed.isEmpty())) return
        val kind = when {
            target.quickList != null -> PageKind.QUICK_ADD
            target.missed.isNotEmpty() -> PageKind.MISSED
            else -> PageKind.TODO
        }
        if (kind == PageKind.QUICK_ADD) {
            // A quick add returns to the screen it covered, but replaces an untouched quick add.
            pages.lastOrNull()?.takeIf { it.kind == kind && it.isUntouched }?.let { pages.remove(it) }
        } else {
            leaveUntouched()
            if (pages.isEmpty()) page(revision)
        }
        val page = Browse(revision = revision, scope = viewModelScope, kind = kind, missed = target.missed)
        session?.let(page::open)
        pages.add(page)
    }

    fun open(page: Browse, session: EditSession) {
        if (pages.lastOrNull() !== page) return
        val source = pages.lastOrNull { it.editor?.isDraftOf(session.initial.id) == true }
        if (source == null) page.open(session) else page.editor = take(source)
    }

    // Return to an unsaved draft. A second editor for the same todo would splice its text twice.
    private fun resume(id: String?): Boolean {
        val source = pages.lastOrNull { it.editor?.isDraftOf(id) == true } ?: return false
        leaveUntouched()
        if (pages.lastOrNull() !== source) {
            val page = Browse(source.revision, viewModelScope, PageKind.TODO)
            page.editor = take(source)
            pages.add(page)
        }
        return true
    }

    private fun take(source: Browse): EditorDraft? {
        val draft = source.editor
        source.editor = null
        if (source.isUntouched) pages.remove(source)
        return draft
    }

    // A new target replaces earlier ones without edits. The list beneath keeps its filter and position.
    private fun leaveUntouched() {
        pages.removeAll { it.isUntouched }
        pages.lastOrNull()?.run { if (editor?.isUnsaved == false) editor = null }
    }

    fun back(page: Browse) {
        if (pages.lastOrNull() !== page) return
        when {
            page.isPicking -> page.isPicking = false
            page.editor != null && page.hasList -> page.editor = null
            hasPrevious -> pages.remove(page)
            else -> page.editor = null
        }
    }
}

internal enum class PageKind { LISTS, MISSED, TODO, QUICK_ADD }

internal class Browse(
    val revision: Int,
    private val scope: kotlinx.coroutines.CoroutineScope,
    val kind: PageKind = PageKind.LISTS,
    val missed: Set<String> = emptySet(),
) {
    var listId by mutableStateOf(if (kind == PageKind.MISSED) MISSED else null)
        private set
    var isPicking by mutableStateOf(false)
    var filter by mutableStateOf(Filter.ACTIVE)
    var editor by mutableStateOf<EditorDraft?>(null)
    var scroll by mutableStateOf(LazyListState())
        private set

    val hasList get() = kind == PageKind.LISTS || kind == PageKind.MISSED

    // A missed group becomes an ordinary list page once the person picks another list in it.
    val isUntouched
        get() = kind != PageKind.LISTS && editor?.isUnsaved != true && (kind != PageKind.MISSED || listId == MISSED)

    fun open(session: EditSession) {
        editor = EditorDraft(session, scope)
    }

    fun select(id: String?) {
        if (id != listId) scroll = LazyListState()
        listId = id
        isPicking = false
    }

    fun visible(state: ScreenState): List<TodoItem> {
        val removing = state.removing.map { it.todo.id }.toSet()
        if (listId == DRAFTS) return state.local.drafts.orphaned.filter { it.id !in removing }
        val list = state.local.snapshot.lists.find { it.id == listId }
        return state.items.filter { todo ->
            val isMatch = filter == Filter.ALL || todo.completed == (filter == Filter.COMPLETED)
            val isInScope = if (listId == MISSED) todo.id in missed else list == null || todo.listId == list.id
            isMatch && isInScope && todo.id !in removing
        }
    }
}

@Composable
internal fun TodosScreen(repository: TodoRepository, state: ScreenState, browser: BrowserModel) {
    val page = browser.page(state.pairingRevision)
    val activity = LocalActivity.current
    val isQuickAdd = page.kind == PageKind.QUICK_ADD
    val back: () -> Unit = {
        if (isQuickAdd && !browser.hasPrevious) activity?.finish() else browser.back(page)
    }
    BackHandler(page.editor != null || page.isPicking || browser.hasPrevious, back)
    Column {
        val selected = page.editor
        when {
            selected != null && isQuickAdd -> WidgetAdd(selected, state.local, repository) { back() }
            selected != null -> key(selected) { Details(selected, state.local, repository) { back() } }
            page.isPicking -> ListPicker(state, page)
            else -> TodoListView(state = state, page = page, repository = repository, browser = browser)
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
        state.local.snapshot.lists.forEach { list -> ListOption(list.name, list.color) { page.select(list.id) } }
    }
}

@Composable
private fun WidgetAdd(editor: EditorDraft, local: LocalState, repository: TodoRepository, close: () -> Unit) {
    RisoDialog(onDismissRequest = close) {
        Box(Modifier.padding(horizontal = RisoTheme.spacing.medium)) {
            key(editor) { Details(editor = editor, local = local, repository = repository, close = close) }
        }
    }
}

@Composable
private fun TodoListView(
    state: ScreenState,
    page: Browse,
    repository: TodoRepository,
    browser: BrowserModel,
) {
    val scope = rememberCoroutineScope()
    val open: (TodoItem) -> Unit = { item ->
        scope.launch { repository.edit(item)?.let { browser.open(page, it) } }
    }
    val isSandbox = LocalContext.current.packageName.endsWith(".sandbox")
    val isPagingEnabled = isSandbox && browser.isPagingEnabled
    Column {
        Summary(state)
        ListControls(state.local.snapshot.lists, page, open)
        if (isSandbox) {
            RisoSwitchRow(
                checked = isPagingEnabled,
                onCheckedChange = { browser.isPagingEnabled = it },
            ) { Text("Page buttons") }
        }
        Removals(state, repository)
        TodoRows(
            state = state,
            page = page,
            repository = repository,
            open = open,
            modifier = if (isPagingEnabled) Modifier.weight(1f, fill = false) else Modifier,
        )
        if (isPagingEnabled) PageButtons(page.scroll)
    }
}

@Composable
private fun TodoRows(
    state: ScreenState,
    page: Browse,
    repository: TodoRepository,
    open: (TodoItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val rows = page.visible(state)
    val drafts = state.local.drafts.orphaned
    val isDraft = page.listId == DRAFTS
    LazyColumn(
        modifier = modifier,
        state = page.scroll,
        verticalArrangement = Arrangement.spacedBy(RisoTheme.spacing.extraSmall),
    ) {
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

@Composable
internal fun Removals(state: ScreenState, repository: TodoRepository) {
    LazyColumn(Modifier.heightIn(max = 180.dp)) {
        items(state.removing.filter { it.isUndoable }, key = { it.actionId }) { removal ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Removed “${removal.todo.title}”", Modifier.weight(1f), maxLines = 1)
                RisoButton(onClick = { repository.undo(removal) }) { Text("Undo") }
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
            RisoButton(onClick = { page.isPicking = true }, modifier = Modifier.weight(1f)) {
                ListLabel("$name ▾", current?.color)
            }
            RisoButton(
                onClick = { open(TodoItem("", current?.id ?: lists.singleOrNull()?.id.orEmpty(), "")) },
                enabled = lists.isNotEmpty(),
                emphasis = RisoButtonEmphasis.Strong,
            ) { Text("＋ Add") }
        }
        if (page.listId != DRAFTS) {
            RisoOptionGroup(
                options = Filter.entries,
                selected = page.filter,
                onSelectionChange = { page.filter = it },
                modifier = Modifier.padding(vertical = 8.dp),
                optionLabel = { it.label },
            )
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
internal fun ListOption(name: String, color: ListColor? = null, select: () -> Unit) {
    RisoButton(onClick = select, modifier = Modifier.fillMaxWidth()) { ListLabel(name, color) }
}

@Composable
private fun TodoRow(
    todo: TodoItem,
    draft: Boolean,
    onEdit: () -> Unit,
    onComplete: () -> Unit,
    onRemove: () -> Unit,
) {
    val latestRemove by rememberUpdatedState(onRemove)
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
        RisoCard(onClick = onEdit, modifier = Modifier.weight(1f)) {
            TodoLabel(todo)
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
