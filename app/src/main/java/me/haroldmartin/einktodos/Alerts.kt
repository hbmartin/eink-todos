package me.haroldmartin.einktodos

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.edit
import me.haroldmartin.todos.sync.TodoItem
import me.haroldmartin.todos.sync.schedule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val WAKE = "me.haroldmartin.einktodos.WAKE"
private const val COMPLETE = "me.haroldmartin.einktodos.COMPLETE"
private const val CHANNEL = "timed"
private const val REQUEST = 20
private const val NOTICE = 21
private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
internal const val OPEN_ITEM = "open-item"
internal const val MISSED = "missed"
internal const val QUICK_ADD = "quick-add"

internal fun Context.exactAllowed() =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.S || getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

internal fun Context.notificationsAllowed() =
    getSystemService(NotificationManager::class.java).areNotificationsEnabled()

internal class Alerts(private val app: Context) {
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val notices = app.getSystemService(NotificationManager::class.java)
    private val history = app.getSharedPreferences("notifications", Context.MODE_PRIVATE)
    private val wake = PendingIntent.getBroadcast(
        app,
        REQUEST,
        Intent(app, AlertReceiver::class.java).setAction(WAKE),
        FLAGS,
    )

    fun clear() {
        alarms.cancel(wake)
        notices.cancelAll()
        history.edit { clear() }
    }

    fun refresh(state: ScreenState) {
        if (!state.local.initialized) return
        val now = System.currentTimeMillis()
        val schedule = schedule(state.items, now, history.getStringSet("seen", null))
        val active = state.items.filter { item ->
            !item.completed && item.due?.time != null && item.id + "/" + item.due?.encode() in schedule.delivered
        }.map { it.id }.toSet()
        notices.activeNotifications.forEach { notification ->
            val key = notification.tag
            if (key != null && key != MISSED && key !in active) notices.cancel(key, NOTICE)
        }
        if (schedule.next == null) alarms.cancel(wake) else arm(checkNotNull(schedule.next))
        if (schedule.missed.isNotEmpty() && app.notificationsAllowed()) notifyDue(schedule.missed)
        history.edit(commit = true) { putStringSet("seen", schedule.delivered) }
    }

    @SuppressLint("ScheduleExactAlarm")
    private fun arm(time: Long) {
        if (app.exactAllowed()) {
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, wake)
                return
            } catch (_: SecurityException) {
                // Access can change after canScheduleExactAlarms().
            }
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, wake)
    }

    @SuppressLint("MissingPermission")
    private fun notifyDue(items: List<TodoItem>) {
        notices.createNotificationChannel(
            NotificationChannel(CHANNEL, "Due reminders", NotificationManager.IMPORTANCE_HIGH),
        )
        val single = items.singleOrNull()
        val key = single?.id ?: MISSED
        val intent = Intent(app, MainActivity::class.java).setIdentifier(key)
        if (single != null) {
            intent.putExtra(OPEN_ITEM, key)
        } else {
            intent.putExtra(MISSED, items.map { it.id }.toTypedArray())
        }
        val open = PendingIntent.getActivity(app, REQUEST, intent, FLAGS)
        val builder = Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_reminder)
            .setContentTitle(single?.title ?: "${items.size} missed reminders")
            .setContentText(single?.notes ?: items.joinToString { it.title })
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Open", open).build())
        if (single != null) {
            val complete = Intent(app, AlertReceiver::class.java)
                .setAction(COMPLETE)
                .setIdentifier(key)
                .putExtra(OPEN_ITEM, key)
            val pending = PendingIntent.getBroadcast(app, REQUEST, complete, FLAGS)
            builder.addAction(Notification.Action.Builder(null, "Complete", pending).build())
        }
        notices.notify(key, NOTICE, builder.build())
    }
}

class AlertReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            WAKE, COMPLETE, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
            -> Unit
            else -> return
        }
        val pending = goAsync()
        CoroutineScope(Dispatchers.Main.immediate).launch {
            try {
                val repository = context.todos
                repository.state.first { it.isReady }
                val id = intent.getStringExtra(OPEN_ITEM)
                if (intent.action == COMPLETE && id != null) {
                    repository.complete(id, true)
                } else {
                    repository.reschedule()
                }
            } finally {
                pending.finish()
            }
        }
    }
}
