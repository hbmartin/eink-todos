package me.haroldmartin.einktodos

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import me.haroldmartin.riso.RisoButton
import me.haroldmartin.riso.RisoButtonEmphasis
import me.haroldmartin.riso.RisoTextField
import me.haroldmartin.todos.sync.DueDate
import me.haroldmartin.todos.sync.EditSession
import me.haroldmartin.todos.sync.Priority
import me.haroldmartin.todos.sync.TodoList
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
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

@Composable
internal fun Details(
    editor: EditSession,
    lists: List<TodoList>,
    repository: TodoRepository,
    close: () -> Unit,
) {
    val item = editor.initial
    val title = rememberTextFieldState(item.title)
    val notes = rememberTextFieldState(item.notes)
    var list by remember { mutableStateOf(item.listId) }
    var due by remember { mutableStateOf(item.due) }
    var priority by remember { mutableStateOf(item.priority) }
    var isExpanded by remember { mutableStateOf(item.id.isNotEmpty()) }
    var isSaving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val selected = lists.find { it.id == list }
    Form {
        Heading(if (item.id.isEmpty()) "Add todo" else "Todo details")
        RisoTextField(
            state = title,
            label = "Title",
            modifier = Modifier.fillMaxWidth(),
            lineLimits = TextFieldLineLimits.SingleLine,
        )
        Destination(lists, selected) { list = it }
        if (!isExpanded) {
            ListOption("Add details") { isExpanded = true }
        } else {
            RisoTextField(state = notes, label = "Notes", modifier = Modifier.fillMaxWidth())
            DuePicker(due) { due = it }
            ListOption("Priority · ${priority.name}") {
                priority = Priority.entries[(priority.ordinal + 1) % Priority.entries.size]
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RisoButton(onClick = close, enabled = !isSaving) { Text("Cancel") }
            RisoButton(
                onClick = {
                    isSaving = true
                    val next = item.copy(
                        title = title.text.toString(),
                        notes = notes.text.toString(),
                        listId = list,
                        due = due,
                        priority = priority,
                    )
                    scope.launch {
                        if (repository.save(editor, next)) close()
                        isSaving = false
                    }
                },
                enabled = title.text.isNotBlank() && selected != null && !isSaving,
                modifier = Modifier.weight(1f),
                emphasis = RisoButtonEmphasis.Strong,
            ) { Text("Save") }
        }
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
