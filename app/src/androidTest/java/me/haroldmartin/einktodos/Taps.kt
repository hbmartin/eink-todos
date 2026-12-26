package me.haroldmartin.einktodos

import android.Manifest
import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.view.children
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.compose
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.haroldmartin.todos.sync.DueDate
import me.haroldmartin.todos.sync.LocalState
import me.haroldmartin.todos.sync.Snapshot
import me.haroldmartin.todos.sync.TodoItem
import me.haroldmartin.todos.sync.TodoList
import org.junit.Assert.assertTrue
import java.time.LocalDate
import java.time.LocalTime

private const val HOST = 7

/** Post the notification that these missed reminders would cause. */
internal fun Context.missed(vararg items: TodoItem): Notification = runBlocking {
    val service = getSystemService(NotificationManager::class.java)
    val alerts = Alerts(this@missed)
    val due = DueDate(LocalDate.now().minusDays(1), LocalTime.NOON)
    fun refresh(rows: List<TodoItem>) {
        val lists = items.map { it.listId }.distinct().map { TodoList(it, it) }
        alerts.refresh(ScreenState(local = LocalState(Snapshot(lists, rows), initialized = true)))
    }
    alerts.clear()
    // The first run records old deadlines without an alert.
    refresh(emptyList())
    refresh(items.map { it.copy(due = due, completed = false) })
    val tag = items.singleOrNull()?.id ?: MISSED
    withTimeout(10_000) {
        while (service.activeNotifications.none { it.tag == tag }) delay(50)
    }
    service.activeNotifications.single { it.tag == tag }.notification
}

/** Send a notification's intent as System UI does. */
internal fun PendingIntent.tap(context: Context) {
    val options = ActivityOptions.makeBasic()
    if (Build.VERSION.SDK_INT >= 36) {
        options.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS)
    } else if (Build.VERSION.SDK_INT >= 34) {
        @Suppress("DEPRECATION")
        options.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
    }
    send(context, 0, null, null, null, null, options.toBundle())
}

/** Tap a line of the drawn widget as a launcher does. */
internal fun Context.tapWidgetLine(text: String, list: String) {
    val selected = preferencesOf(stringPreferencesKey("list") to list)
    val drawn = runBlocking { TodosWidget().compose(this@tapWidgetLine, size = DpSize(300.dp, 300.dp), state = selected) }
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
        val line = drawn.apply(this, FrameLayout(this)).lines().single { it.text.startsWith(text) }
        assertTrue(generateSequence<View>(line) { it.parent as? View }.first { it.hasOnClickListeners() }.performClick())
    }
}

private fun View.lines(): List<TextView> = when (this) {
    is TextView -> listOf(this)
    is ViewGroup -> children.toList().flatMap { it.lines() }
    else -> emptyList()
}

/** Put a real widget on a private host, so taps on it use a valid ID. */
internal class BoundWidget(private val context: Context) : AutoCloseable {
    private val host = AppWidgetHost(context, HOST)
    private val glance: GlanceId

    init {
        val id = host.allocateAppWidgetId()
        val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
        shell.adoptShellPermissionIdentity(Manifest.permission.BIND_APPWIDGET)
        try {
            val provider = ComponentName(context, WidgetReceiver::class.java)
            assertTrue(AppWidgetManager.getInstance(context).bindAppWidgetIdIfAllowed(id, provider))
        } finally {
            shell.dropShellPermissionIdentity()
        }
        glance = GlanceAppWidgetManager(context).getGlanceIdBy(id)
    }

    fun complete(todo: TodoItem) = runBlocking(Dispatchers.Default) {
        val item = ActionParameters.Key<String>("item")
        WidgetAction().onAction(context, glance, actionParametersOf(item to todo.id))
    }

    override fun close() = host.deleteHost()
}
