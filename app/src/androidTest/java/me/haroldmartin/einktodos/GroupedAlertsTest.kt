package me.haroldmartin.einktodos

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.haroldmartin.todos.sync.DueDate
import me.haroldmartin.todos.sync.LocalState
import me.haroldmartin.todos.sync.Snapshot
import me.haroldmartin.todos.sync.TodoItem
import me.haroldmartin.todos.sync.TodoList
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.LocalTime

@RunWith(AndroidJUnit4::class)
class GroupedAlertsTest {
    private fun awaitNotice(predicate: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!predicate() && System.nanoTime() < end) Thread.sleep(50)
        assertTrue(predicate())
    }

    @Test fun upgradeKeepsLegacyGroupUntilReplaced() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName.endsWith(".sandbox") && context.notificationsAllowed())
        val service = context.getSystemService(NotificationManager::class.java)
        service.createNotificationChannel(NotificationChannel("timed", "Test", NotificationManager.IMPORTANCE_LOW))
        val alerts = Alerts(context)
        val list = TodoList("home", "Home")
        val due = DueDate(LocalDate.now().minusDays(1), LocalTime.NOON)
        val rows = (1..6).map { TodoItem("id-$it", list.id, "Legacy $it", due = due) }
        fun refresh(count: Int) {
            val snapshot = Snapshot(listOf(list), rows.take(count))
            alerts.refresh(ScreenState(local = LocalState(snapshot = snapshot, initialized = true)))
        }
        fun group() = service.activeNotifications.singleOrNull { it.tag == MISSED }?.notification
        try {
            alerts.clear()
            refresh(3) // Previous version already recorded delivery, including silent backlog.
            service.notify(MISSED, 21, Notification.Builder(context, "timed")
                .setSmallIcon(R.drawable.ic_reminder).setContentTitle("Prior group").build())
            awaitNotice { group() != null }
            refresh(3)
            refresh(4)
            awaitNotice { service.activeNotifications.any { it.tag == "id-4" } }
            assertTrue(group()?.extras?.getCharSequence(Notification.EXTRA_TITLE) == "Prior group")
            assertTrue(service.activeNotifications.none { it.tag in setOf("id-1", "id-2", "id-3") })
            refresh(6)
            awaitNotice { group()?.extras?.getStringArray(MISSED)?.size == 2 }
        } finally {
            alerts.clear()
        }
    }

    @Test fun groupTracksOnlyItsOutstandingDeadlines() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName.endsWith(".sandbox") && context.notificationsAllowed())
        val service = context.getSystemService(NotificationManager::class.java)
        service.createNotificationChannel(NotificationChannel("timed", "Test", NotificationManager.IMPORTANCE_LOW))
        val alerts = Alerts(context)
        val list = TodoList("home", "Home")
        val due = DueDate(LocalDate.now().minusDays(1), LocalTime.NOON)
        val rows = (1..3).map { TodoItem("id-$it", list.id, "Test $it", due = due) }

        fun refresh(items: List<TodoItem>) {
            val snapshot = Snapshot(listOf(list), items)
            alerts.refresh(ScreenState(local = LocalState(snapshot = snapshot, initialized = true)))
        }

        fun matches(count: Int): Boolean {
            val notice = service.activeNotifications.singleOrNull { it.tag == MISSED }
            if (count == 0) return notice == null
            return notice?.notification?.extras?.getStringArray(MISSED)?.size == count
        }

        fun expect(count: Int) {
            awaitNotice { matches(count) }
        }

        try {
            alerts.clear()
            refresh(emptyList())
            refresh(rows)
            expect(3)
            refresh(listOf(rows[0].copy(completed = true), rows[1], rows[2]))
            expect(2)
            refresh(listOf(rows[1].copy(due = null), rows[2]))
            expect(1)
            refresh(emptyList())
            expect(0)
            refresh(rows.map { it.copy(completed = true) })
            expect(0)
        } finally {
            alerts.clear()
        }
    }
}
