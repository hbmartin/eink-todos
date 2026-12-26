package me.haroldmartin.einktodos

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.lazy.LazyColumn
import androidx.glance.appwidget.lazy.items
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.background
import androidx.glance.currentState
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.padding
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

private val selectedList = stringPreferencesKey("list")
private val listKey = ActionParameters.Key<String>("list")
private val itemKey = ActionParameters.Key<String>("item")
private val ink = TextStyle(color = ColorProvider(Color.Black), fontSize = 16.sp)
private val strong = TextStyle(color = ColorProvider(Color.Black), fontWeight = FontWeight.Bold, fontSize = 18.sp)

class WidgetAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        parameters[listKey]?.let { id -> updateAppWidgetState(context, glanceId) { it[selectedList] = id } }
        parameters[itemKey]?.let { id ->
            context.todos.state.first { it.isReady }
            if (!context.todos.complete(id, true)) {
                withContext(Dispatchers.Main.immediate) {
                    Toast.makeText(context, "Todo not completed. Open the app.", Toast.LENGTH_LONG).show()
                }
            }
        }
        TodosWidget().update(context, glanceId)
    }
}

class WidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget = TodosWidget()
}

class TodosWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        context.todos.state.first { it.isReady }
        provideContent { Contents(context, context.todos.state.collectAsState().value) }
    }

    @Composable
    private fun Contents(context: Context, state: ScreenState) {
        val current = currentState(selectedList)
        val lists = state.local.snapshot.lists
        val list = lists.find { it.id == current }
        val open = Intent(context, MainActivity::class.java)
        Column(GlanceModifier.fillMaxSize().background(Color.White).padding(8.dp)) {
            if (state.isSaveBlocked) {
                Text(
                    state.problem ?: "Local save interrupted. Open the app to retry.",
                    GlanceModifier.clickable(actionStartActivity(open)).padding(10.dp),
                    style = ink,
                )
            }
            if (lists.isEmpty()) {
                Text(
                    "Open E-ink Todos",
                    GlanceModifier.clickable(actionStartActivity(open)).padding(12.dp),
                    style = strong,
                )
            } else if (list == null) {
                Text("Choose a list", style = strong)
                LazyColumn {
                    items(lists) { entry ->
                        val choose = actionRunCallback<WidgetAction>(actionParametersOf(listKey to entry.id))
                        Text(entry.name, GlanceModifier.fillMaxWidth().clickable(choose).padding(12.dp), style = ink)
                    }
                }
            } else {
                Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val choose = actionRunCallback<WidgetAction>(actionParametersOf(listKey to ""))
                    Text(
                        list.name + " ▾",
                        GlanceModifier.defaultWeight().clickable(choose).padding(10.dp),
                        style = strong,
                    )
                    val quick = Intent(open).setIdentifier(list.id).putExtra(QUICK_ADD, list.id)
                    Text("＋ Add", GlanceModifier.clickable(actionStartActivity(quick)).padding(10.dp), style = strong)
                }
                LazyColumn {
                    items(state.items.filter { it.listId == list.id && !it.completed }) { item ->
                        val done = actionRunCallback<WidgetAction>(actionParametersOf(itemKey to item.id))
                        val detail = Intent(context, MainActivity::class.java)
                            .setIdentifier(item.id)
                            .putExtra(OPEN_ITEM, item.id)
                        Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("☐", GlanceModifier.clickable(done).padding(14.dp), style = strong)
                            Text(
                                item.title,
                                GlanceModifier.defaultWeight().clickable(actionStartActivity(detail)),
                                style = ink,
                            )
                        }
                    }
                }
            }
        }
    }
}
