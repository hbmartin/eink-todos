package me.haroldmartin.todos.sync

import java.time.ZoneId

data class Schedule(val missed: List<TodoItem>, val delivered: Set<String>, val next: Long?)

fun schedule(
    items: List<TodoItem>,
    now: Long,
    delivered: Set<String>?,
    zone: ZoneId = ZoneId.systemDefault(),
): Schedule {
    val due = mutableListOf<TodoItem>()
    val seen = mutableSetOf<String>()
    var next: Long? = null
    for (item in items) {
        val date = item.due ?: continue
        val deadline = date.deadline(zone) ?: continue
        val key = item.id + "/" + date.encode()
        // Older clients recorded UTC and GMT under the floating wall time.
        val legacyAlert = deadline <= now && (date.zone == "UTC" || date.zone == "GMT") &&
            delivered != null && item.id + "/" + date.copy(zone = null).encode() in delivered
        if (legacyAlert || (delivered != null && key in delivered)) {
            seen.add(key)
            continue
        }
        if (item.completed) continue
        when {
            deadline > now -> next = minOf(next ?: deadline, deadline)
            else -> {
                seen.add(key)
                // A null set marks the initial import, which can contain years of history.
                if (delivered != null) due.add(item)
            }
        }
    }
    return Schedule(due, seen, next)
}
