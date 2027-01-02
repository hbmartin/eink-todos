package me.haroldmartin.todos.sync

import org.automerge.AmValue
import org.automerge.Document
import org.automerge.ObjectId
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

enum class ListColor(val token: String) {
    BLUE("blue"),
    BROWN("brown"),
    GRAY("gray"),
    GREEN("green"),
    INDIGO("indigo"),
    LIGHT_BLUE("light-blue"),
    ORANGE("orange"),
    PINK("pink"),
    PURPLE("purple"),
    RED("red"),
    ROSE("rose"),
    YELLOW("yellow"),
}

data class TodoList(val id: String, val name: String, val color: ListColor? = null)

enum class Priority { NONE, LOW, MEDIUM, HIGH }

data class DueDate(val date: LocalDate, val time: LocalTime? = null, val zone: String? = null) {
    fun encode() = dueString(date, time, zone)
    fun deadline(local: ZoneId): Long? = time?.let {
        date.atTime(it).atZone(supportedZone(zone)?.let(ZoneId::of) ?: local).toInstant().toEpochMilli()
    }

    companion object {
        fun parse(input: String): DueDate {
            val local = input.substringBefore('[')
            val date = LocalDate.parse(local.substringBefore('T'))
            require(date.year in 1..9999)
            if ('T' !in local) {
                require(local == input)
                return DueDate(date)
            }
            require(local.length == 16)
            val time = LocalTime.parse(local.substringAfter('T'))
            val zone = if ('[' in input) {
                require(input.endsWith(']'))
                supportedZone(input.substringAfter('[').dropLast(1))
            } else null
            return DueDate(date, time, zone)
        }
    }
}

data class TodoItem(
    val id: String,
    val listId: String,
    val title: String,
    val notes: String = "",
    val completed: Boolean = false,
    val due: DueDate? = null,
    val priority: Priority = Priority.NONE,
)

data class Snapshot(
    val lists: List<TodoList> = emptyList(),
    val items: List<TodoItem> = emptyList(),
    val invalidRows: Int = 0,
)

fun Document.snapshot(): Snapshot {
    require((get(ObjectId.ROOT, "schemaVersion").get() as AmValue.Int).value == 1L)
    val lists = map(ObjectId.ROOT, "lists")
    val todos = map(ObjectId.ROOT, "todos")
    val listIds = keys(lists).get()
    val itemIds = keys(todos).get()
    val names = listIds.mapNotNull { id ->
        runCatching {
            require(UUID.fromString(id).toString() == id)
            val row = map(lists, id)
            require(get(row, "createdAt").get() is AmValue.Timestamp)
            val ext = map(row, "ext")
            val token = get(ext, "apple.reminders.color").orElse(null) as? AmValue.Str
            val color = ListColor.entries.find { it.token == token?.value }
            TodoList(id, (get(row, "name").get() as AmValue.Str).value, color)
        }.getOrNull()
    }
    val items = itemIds.mapNotNull { id ->
        runCatching {
            validateTodo(id, requireList = false)
            val row = map(todos, id)
            fun field(name: String) = get(row, name).get()
            TodoItem(
                id, (field("listId") as AmValue.Str).value,
                text(textId(row, "title")).get(), text(textId(row, "notes")).get(),
                (field("completed") as AmValue.Bool).value,
                (field("due") as? AmValue.Str)?.value?.let(DueDate::parse),
                Priority.entries[(field("priority") as AmValue.Int).value.toInt()],
            )
        }.getOrNull()
    }
    return Snapshot(names.sortedBy { it.name }, items.sortedBy { it.title.lowercase() },
        listIds.size + itemIds.size - names.size - items.size)
}

// The starting objects and heads must outlive the editor, but no transaction stays open.
class EditSession(val initial: TodoItem, doc: Document?) {
    val isNew = doc == null
    private val title = doc?.beginTextEdit(initial.id)
    private val notes = doc?.beginTextEdit(initial.id, "notes")

    // The row can disappear with its list, or return in a new form, while the editor is open.
    internal fun isCurrent(doc: Document) = title?.isCurrent(doc) == true && notes?.isCurrent(doc) == true

    fun apply(doc: Document, next: TodoItem): String {
        require(next.id == initial.id && next.title.isNotBlank())
        require(next.notes.toByteArray().decodeToString() == next.notes)
        val due = next.due?.encode()
        require(doc.snapshot().lists.any { it.id == next.listId })
        val adding = title == null
        val id = if (adding) {
            doc.applyCommand(listOf("add", next.listId, next.title))
        } else {
            checkNotNull(title).commit(doc, next.title)
            checkNotNull(notes).commit(doc, next.notes)
            initial.id
        }
        fun set(command: String, value: String) { doc.applyCommand(listOf(command, id, value)) }
        if (adding && next.notes.isNotEmpty()) set("notes", next.notes)
        if (!adding && next.listId != initial.listId) set("move", next.listId)
        if (adding || next.priority != initial.priority) set("priority", next.priority.ordinal.toString())
        if (adding || next.due != initial.due) set("due", due ?: "clear")
        if (adding && next.completed) doc.applyCommand(listOf("complete", id))
        return id
    }
}

data class Drafts(val waiting: List<TodoItem>, val orphaned: List<TodoItem>) {
    // Never infer delivery from apple.reminders or a partial snapshot. A concurrent
    // move to another valid list is also a delivery of the original todo ID.
    fun reconcile(snapshot: Snapshot, confirmed: Boolean): Drafts {
        if (snapshot.invalidRows != 0) return this
        val lists = snapshot.lists.mapTo(hashSetOf()) { it.id }
        val items = snapshot.items.associateBy { it.id }
        fun present(item: TodoItem) = items[item.id]?.listId in lists
        val (recover, remaining) = waiting.map { items[it.id] ?: it }.partition { it.listId !in lists }
        return Drafts(
            // A confirmed deletion in a surviving list retires the journal entry.
            if (confirmed) emptyList() else remaining,
            (orphaned.filterNot(::present) + recover).distinctBy { it.id },
        )
    }
}
