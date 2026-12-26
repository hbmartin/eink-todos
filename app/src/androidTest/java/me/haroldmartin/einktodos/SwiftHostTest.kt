package me.haroldmartin.einktodos

import android.app.ActivityOptions
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import me.haroldmartin.todos.sync.DueDate
import me.haroldmartin.todos.sync.HostEvent
import me.haroldmartin.todos.sync.NetworkSession
import me.haroldmartin.todos.sync.Pairing
import me.haroldmartin.todos.sync.TodoItem
import me.haroldmartin.todos.sync.endpoint
import me.haroldmartin.todos.sync.pairWithPin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Each fixture has a separate, single-use PIN. See scripts/android-interop.py. */
@RunWith(AndroidJUnit4::class)
class SwiftHostTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val target get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val arguments get() = InstrumentationRegistry.getArguments()
    private val address get() = "127.0.0.1:${arguments.getString("testPort")}"
    private val pin get() = arguments.getString("testPin") ?: target.cacheDir.resolve("test-pin").readText().trim()
    private val repository get() = target.todos

    private fun requireFixture(mode: String) {
        assumeTrue(target.packageName.endsWith(".sandbox") && arguments.containsKey("testPort"))
        assumeTrue((arguments.getString("fixture") ?: "legacy") == mode)
    }

    @Test
    fun pairsAndRequiresMacUpgrade() {
        requireFixture("legacy")
        val pairing = Pairing(pairWithPin(address, "Android-test", pin))
        val store = PairStore(target)
        val temp = target.cacheDir.resolve("interop")
        try {
            store.write(pairing)
            val restored = checkNotNull(store.read())
            assertEquals(pairing.document, restored.document)
            val events = LinkedBlockingQueue<HostEvent>()
            NetworkSession(restored, temp.toPath(), { listOf(endpoint(address)) }) { event, _ ->
                events.offer(event)
            }.use {
                assertEquals(HostEvent.UPDATE_MAC, events.poll(12, TimeUnit.SECONDS))
            }
        } finally {
            store.removeCredential()
            store.clearKey()
            temp.deleteRecursively()
        }
    }

    private fun await(predicate: (ScreenState) -> Boolean): ScreenState = runBlocking {
        try {
            withTimeout(25_000) { repository.state.first(predicate) }
        } catch (failure: Exception) {
            val state = repository.state.value
            throw AssertionError("Last status ${state.status}, warning=${state.hasWarning}, " +
                "fresh=${state.isFresh}, pending=${state.local.pending}, error=${state.problem}", failure)
        }
    }

    private fun launch(quickAdd: String? = null, identifier: String? = null): ActivityScenario<MainActivity> {
        val intent = Intent(target, MainActivity::class.java).setIdentifier(identifier)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (quickAdd != null) intent.putExtra(QUICK_ADD, quickAdd)
        return ActivityScenario.launch(intent)
    }

    private fun pair(): ScreenState {
        await { it.isReady }
        if (arguments.getString("fixture") == "strict") {
            compose.waitUntil(5_000) { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 2 }
            val fields = compose.onAllNodes(hasSetTextAction())
            fields[0].performTextInput(address)
            if (arguments.getString("latePin") == "true") Thread.sleep(95_000)
            fields[1].performTextInput(pin)
            compose.onNodeWithText("Pair device").performClick()
        } else {
            repository.pair(address, pin)
        }
        val state = await { it.isSynced && it.isFresh && it.items.any { item -> item.title == "Swift seed" } }
        assertEquals("Synced with Mac", state.status)
        val store = PairStore(target)
        val restored = checkNotNull(store.read())
        assertEquals(address, restored.remembered?.authority)
        return state
    }

    // A real, single-use PIN must still work after a blocked direct call.
    private fun blockFirstPairing() {
        await { it.isReady }
        val blocker = target.noBackupFilesDir.resolve("actions")
        assertTrue(blocker.mkdir())
        val child = blocker.resolve("stuck").also { it.createNewFile() }
        try {
            repository.pair(address, pin)
            await { it.startupBlock == StartupBlock.CLEANUP }
            assertTrue(PairStore(target).read() == null)
            child.delete()
            compose.onNodeWithText("Retry").performClick()
            await { it.startupBlock == null }
            assertTrue(!blocker.exists())
        } finally {
            child.delete()
            blocker.delete()
        }
    }

    @Test
    fun pairsWithBothFeaturesAndExchangesEdits() {
        requireFixture("strict")
        launch().use { activity ->
            activity.onActivity { it.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            blockFirstPairing()
            val seed = pair().items.single()
            val prefs = target.getSharedPreferences("sync", android.content.Context.MODE_PRIVATE)
            assertTrue(!prefs.getString("pairing-id", null).isNullOrBlank())
            compose.onNodeWithText("Swift seed").performClick()
            compose.onAllNodes(hasSetTextAction())[0].performTextInput(" draft")
            compose.onNodeWithText("Priority · NONE").performScrollTo().performClick()
            compose.onNodeWithText("Priority · LOW").assertIsDisplayed()
            compose.onNodeWithText("Settings").performClick()
            compose.onAllNodes(hasSetTextAction())[0].performTextInput("studio-mac:47322")
            activity.recreate()
            compose.onNodeWithText("studio-mac:47322").assertIsDisplayed()
            assertEquals("", repository.state.value.vpn)
            compose.onNodeWithText("Back").performClick()
            activity.recreate()
            compose.onNodeWithText("draft", substring = true).assertIsDisplayed()
            compose.onNodeWithText("Priority · LOW").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Cancel").performScrollTo().performClick()
            val session = runBlocking { checkNotNull(repository.edit(seed)) }
            val draft = seed.copy(title = "From Kotlin")
            repository.remove(seed)
            await { it.removing.singleOrNull()?.todo?.id == seed.id }
            runBlocking {
                assertEquals(SaveResult.CHOOSE, repository.save(session, draft))
                assertTrue(repository.state.value.removing.isEmpty())
                assertEquals(SaveResult.SAVED, repository.save(session, draft))
            }
            await { it.isSynced && it.local.pending == 0 && it.items.singleOrNull()?.completed == true }
            val file = target.noBackupFilesDir.resolve("pairing")
            assertTrue(file.renameTo(target.noBackupFilesDir.resolve("pairing.bak")))
            assertEquals(address, PairStore(target).read()?.remembered?.authority)
        }
        val list = repository.state.value.local.snapshot.lists.single().id
        val item = repository.state.value.items.single()
        // ActivityScenario tracks lifecycle events by the original intent's filter identity.
        launch(list, item.id).use { activity ->
            compose.waitUntil(5_000) { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodes(hasSetTextAction())[0].performTextInput("widget draft")
            activity.recreate()
            compose.onNodeWithText("widget draft").assertIsDisplayed()
            repeat(2) {
                val open = Intent(target, MainActivity::class.java).setIdentifier(item.id)
                    .putExtra(OPEN_ITEM, item.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                target.startActivity(open)
                compose.waitUntil(5_000) { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 2 }
                compose.onNodeWithText(item.title).assertIsDisplayed()
                activity.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                compose.onNodeWithText("widget draft").assertIsDisplayed()
            }
        }
    }

    // The host runner consumes these markers via run-as and controls Swift over stdin only.
    private fun command(action: String) = runBlocking {
        val marker = target.cacheDir.resolve("host-action")
        val temp = target.cacheDir.resolve("new-action")
        temp.writeText(action)
        check(temp.renameTo(marker))
        withTimeout(10_000) { while (marker.exists()) delay(100) }
    }

    private fun saveLocal(title: String): TodoItem = runBlocking {
        val item = TodoItem("", repository.state.value.local.snapshot.lists.single().id, title)
        assertEquals(SaveResult.SAVED, repository.save(checkNotNull(repository.edit(item)), item))
        repository.state.value.items.single { it.title == title }
    }

    // Post real sandbox notifications without changing the shared deadlines.
    private fun openMissedGroups(first: TodoItem, second: TodoItem) {
        val service = target.getSystemService(NotificationManager::class.java)
        val alerts = Alerts(target)
        val state = repository.state.value
        val seed = state.items.single { it.title == "Swift seed" }
        val options = ActivityOptions.makeBasic()
        if (Build.VERSION.SDK_INT >= 36) {
            options.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE)
        } else if (Build.VERSION.SDK_INT >= 34) {
            @Suppress("DEPRECATION")
            options.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
        }
        fun tap(daysAgo: Long, vararg items: TodoItem) {
            val due = DueDate(LocalDate.now().minusDays(daysAgo), LocalTime.NOON)
            val snapshot = state.local.snapshot.copy(items = items.map { it.copy(due = due) })
            alerts.refresh(state.copy(local = state.local.copy(snapshot = snapshot)))
            val keys = items.map { it.id + "/" + due.encode() }.toSet()
            val notice = runBlocking {
                withTimeout(5_000) {
                    while (true) {
                        val group = service.activeNotifications.singleOrNull { it.tag == MISSED }?.notification
                        if (group != null && group.extras.getStringArray(MISSED)?.toSet() == keys) break
                        delay(50)
                    }
                    service.activeNotifications.single { it.tag == MISSED }.notification
                }
            }
            notice.contentIntent.send(target, 0, null, null, null, null, options.toBundle())
        }
        fun visible(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        try {
            tap(2, seed, first)
            compose.waitUntil(5_000) { visible("Missed reminders ▾") && visible(seed.title) }
            tap(1, first, second)
            compose.waitUntil(5_000) { visible(second.title) && !visible(seed.title) }
            tap(1, second)
            compose.waitUntil(5_000) { visible("Todo details") && visible(second.title) }
        } finally {
            alerts.clear()
            alerts.refresh(state)
        }
    }

    @Test
    fun bridgeAndLiveRevocation() {
        requireFixture("live")
        launch().use {
            pair()
            command("attention")
            val warning = await { it.isSynced && it.isFresh && it.hasWarning }
            assertEquals(0, warning.local.pending)
            compose.onNodeWithText("Check Reminders on your Mac").assertIsDisplayed()
            compose.onNodeWithText("Synced with Mac").assertIsDisplayed()
        }
        await { it.hasWarning && !it.isFresh && !it.isSynced }
        // Cancel an overlapping background sync while there is no foreground owner.
        runBlocking {
            val worker = async { repository.syncOnce() }
            withTimeout(10_000) { repository.state.first { it.event == HostEvent.CONNECTED } }
            worker.cancelAndJoin()
        }
        await { it.event == HostEvent.OFFLINE && !it.isFresh }
        launch(identifier = MISSED).use {
            await { it.hasWarning && it.isFresh && it.isSynced }
            command("healthy")
            await { !it.hasWarning && it.isFresh && it.isSynced }
            command("revoke")
            await { it.event == HostEvent.REVOKED }
            val first = saveLocal("Unsent one")
            val second = saveLocal("Unsent two")
            openMissedGroups(first, second)
            repository.remove(first)
            repository.remove(second)
            val swipes = await { it.removing.size == 2 }.removing
            repository.undo(swipes.single { it.todo.id == first.id })
            await { it.removing.isEmpty() && second !in it.items && first in it.items }
            compose.onNodeWithText("Settings").performClick()
            compose.onNodeWithText("Pair again").assertIsDisplayed()
        }
    }

    @Test
    fun offlineRevocation() {
        requireFixture("offline")
        launch().use { pair() }
        await { !it.isFresh && !it.isSynced && it.event == HostEvent.OFFLINE }
        command("revoke")
        saveLocal("Unsent one")
        launch().use {
            await { it.event == HostEvent.REVOKED && it.local.pending == 1 }
        }
    }

    @Test
    fun reopensRevokedWithDraft() {
        requireFixture("restart")
        launch().use {
            val restored = await { it.isReady && it.event == HostEvent.REVOKED }
            assertTrue(restored.items.any { item -> item.title == "Unsent one" })
            assertTrue(restored.local.pending > 0)
            assertTrue(runBlocking { repository.syncOnce() })
            assertEquals("Pairing revoked", repository.state.value.status)
            val work = WorkManager.getInstance(target)
            for (name in listOf("periodic", "changes")) {
                val jobs = work.getWorkInfosForUniqueWork(name).get(5, TimeUnit.SECONDS)
                assertTrue("Revoked credential still has $name work", jobs.all { it.state.isFinished })
            }
        }
    }
}
