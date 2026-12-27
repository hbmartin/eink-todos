package me.haroldmartin.einktodos

import android.app.ActivityManager
import android.app.UiAutomation
import android.content.Intent
import android.content.res.Configuration
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.runBlocking
import me.haroldmartin.todos.sync.HostEvent
import me.haroldmartin.todos.sync.TodoItem
import me.haroldmartin.todos.sync.applyCommand
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val WAIT = 30_000L

/** Widgets and notifications open over the list that the person was browsing. */
@RunWith(AndroidJUnit4::class)
class NavigationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var phone: Sandbox
    private lateinit var call: TodoItem
    private lateinit var post: TodoItem

    @Before fun open() {
        phone = Sandbox()
        call = phone.add("Call", phone.home)
        post = phone.add("Post", phone.home)
        phone.add("Invoice")
        phone.mac.applyCommand(listOf("complete", phone.add("Report").id))
        phone.install()
        phone.start()
    }

    @After fun close() {
        instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_UNFREEZE)
        activities(Stage.RESUMED, Stage.PAUSED, Stage.STOPPED).forEach { it.finish() }
        instrumentation.waitForIdleSync()
        if (::phone.isInitialized) phone.close()
    }

    private fun activities(vararg stages: Stage): List<MainActivity> {
        val found = mutableListOf<MainActivity>()
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            stages.forEach { stage ->
                found += monitor.getActivitiesInStage(stage).filterIsInstance<MainActivity>()
            }
        }
        return found
    }

    private fun isShown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun awaitText(text: String) = compose.waitUntil("“$text” is shown", WAIT) { isShown(text) }
    private fun click(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
    private fun press(text: String) = compose.onNodeWithText(text).performClick()
    private fun field(index: Int) = compose.onAllNodes(hasSetTextAction())[index]

    private fun back() {
        val activity = activities(Stage.RESUMED).single()
        instrumentation.runOnMainSync { activity.onBackPressedDispatcher.onBackPressed() }
    }

    private fun intent() = Intent(phone.target, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    private fun tapWidget(todo: TodoItem) =
        phone.target.startActivity(intent().setIdentifier(todo.id).putExtra(OPEN_ITEM, todo.id))
    private fun tapNotification(vararg todos: TodoItem) = phone.target.missed(*todos).contentIntent.tap(phone.target)

    private fun browseCompletedWork() {
        phone.target.startActivity(intent())
        awaitText("All lists ▾")
        press("All lists ▾")
        awaitText("Choose a list")
        press("Work")
        awaitText("Work ▾")
        press("Completed")
        expectCompletedWork()
    }

    private fun expectCompletedWork() {
        compose.waitUntil("Completed todos in Work are shown", WAIT) { isShown("Work ▾") && isShown("Report") }
        for (other in listOf("Invoice", "Call", "Post", "Todo details")) assertTrue(other, !isShown(other))
    }

    private fun awaitDetails(todo: TodoItem) =
        compose.waitUntil("Details of ${todo.title} are shown", WAIT) { isShown("Todo details") && isShown(todo.title) }

    @Test fun pageButtonsKeepListPositionAndAllowTouchScrolling() {
        repeat(50) { phone.add("Paging todo ${it + 1}") }
        phone.sync()
        val lastIndex = phone.await { it.items.count { todo -> todo.title.startsWith("Paging todo ") } == 50 }
            .items.count { !it.completed } - 1
        phone.target.startActivity(intent())
        awaitText("Page buttons")
        val previous = compose.onNodeWithText("Previous")
        val next = compose.onNodeWithText("Next")
        previous.assertDoesNotExist()
        next.assertDoesNotExist()

        press("Page buttons")
        previous.assertIsNotEnabled()
        next.assertIsEnabled().performClick()
        previous.assertIsEnabled()

        press("Page buttons")
        previous.assertDoesNotExist()
        press("Page buttons")
        previous.assertIsEnabled().performClick()
        previous.assertIsNotEnabled()

        val list = compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText("Paging todo ", substring = true)))
        list.performTouchInput { swipeUp() }
        previous.assertIsEnabled()
        list.performScrollToIndex(lastIndex)
        next.assertIsNotEnabled()
    }

    @Test fun singleAndGroupedRemindersReturnToTheFilteredList() {
        browseCompletedWork()
        tapNotification(call)
        awaitDetails(call)
        back()
        expectCompletedWork()

        tapNotification(call, post)
        awaitText("Missed reminders ▾")
        press("Call")
        awaitDetails(call)
        back()
        awaitText("Missed reminders ▾")
        back()
        expectCompletedWork()

        // One Back is enough after several launches without edits.
        tapNotification(call)
        awaitDetails(call)
        tapNotification(call, post)
        awaitText("Missed reminders ▾")
        tapNotification(post)
        awaitDetails(post)
        back()
        expectCompletedWork()
    }

    @Test fun repeatedWidgetTapsKeepEditsAndTheList() {
        browseCompletedWork()
        repeat(3) {
            tapWidget(call)
            awaitDetails(call)
        }
        tapWidget(post)
        awaitDetails(post)
        back()
        expectCompletedWork()

        // A changed editor stays beneath the next reminder and is not opened twice.
        tapWidget(call)
        awaitDetails(call)
        field(0).performTextReplacement("Call home")
        tapWidget(post)
        awaitDetails(post)
        repeat(2) {
            tapWidget(call)
            awaitText("Call home")
        }
        back()
        expectCompletedWork()
    }

    private fun rotate() {
        val previous = activities(Stage.RESUMED).single()
        val isPortrait = previous.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        val turn = if (isPortrait) UiAutomation.ROTATION_FREEZE_90 else UiAutomation.ROTATION_FREEZE_0
        assertTrue(instrumentation.uiAutomation.setRotation(turn))
        compose.waitUntil("The activity is recreated", WAIT) {
            activities(Stage.RESUMED).singleOrNull()?.let { it !== previous } == true
        }
        instrumentation.waitForIdleSync()
    }

    @Test fun rotationAndRecentsKeepTheOpenReminderAndTheList() {
        browseCompletedWork()
        tapWidget(call)
        awaitDetails(call)
        rotate()
        awaitDetails(call)
        back()
        expectCompletedWork()

        tapWidget(post)
        awaitDetails(post)
        val activity = activities(Stage.RESUMED).single()
        instrumentation.runOnMainSync { activity.moveTaskToBack(true) }
        compose.waitUntil("The app is in the background", WAIT) { activities(Stage.RESUMED).isEmpty() }
        phone.target.getSystemService(ActivityManager::class.java).appTasks.first().moveToFront()
        compose.waitUntil("The app is open again", WAIT) { activities(Stage.RESUMED).isNotEmpty() }
        awaitDetails(post)
        back()
        expectCompletedWork()
    }

    @Test fun quickAddReturnsToTheFilteredList() {
        browseCompletedWork()
        repeat(2) {
            phone.target.startActivity(intent().setIdentifier(phone.home).putExtra(QUICK_ADD, phone.home))
            awaitText("Add todo")
        }
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("Stamps")
        press("Save")
        phone.await { state -> state.items.any { it.title == "Stamps" && it.listId == phone.home } }
        expectCompletedWork()
    }

    @Test fun widgetRecoveryNoticeOpensTheAppWithoutAnAdd() {
        phone.target.startActivity(intent())
        awaitText("All lists ▾")
        phone.interruptSave("Bread")
        awaitText("Retry local save")
        val activity = activities(Stage.RESUMED).single()
        val before = activity.intent
        phone.target.tapWidgetLine("Local save interrupted", phone.work)
        compose.waitUntil("The tap arrives", WAIT) { activity.intent !== before }
        phone.isCheckpointBroken = false
        press("Retry local save")
        awaitText("All lists ▾")
        assertTrue(!isShown("Add todo"))

        phone.target.tapWidgetLine("＋ Add", phone.work)
        awaitText("Add todo")
    }

    @Test fun conflictingDraftAsksForAVersionBeforeItCanBeSaved() {
        runBlocking {
            val item = TodoItem("", phone.work, "Call dentist", "Bring card 👩‍💻")
            assertEquals(SaveResult.SAVED, phone.repository.save(checkNotNull(phone.repository.edit(item)), item))
        }
        val dentist = phone.state.items.single { it.title == "Call dentist" }
        phone.sync()
        phone.target.startActivity(intent())
        awaitText("Call dentist")
        press("Call dentist")
        awaitDetails(dentist)
        field(0).performTextReplacement("Call doctor")
        field(1).performTextReplacement("Bring card 👩‍💻 today")
        tapWidget(call)
        awaitDetails(call)
        phone.mac.applyCommand(listOf("edit", dentist.id, "Call surgeon"))
        phone.mac.applyCommand(listOf("notes", dentist.id, "Please Bring card 👩‍💻"))
        phone.removeWork()
        phone.await { it.local.drafts.orphaned.isNotEmpty() }
        back()

        // Notes combine. Android's own regular expressions must keep the emoji whole.
        awaitText("Mac: Call surgeon")
        assertTrue(isShown("This device: Call doctor"))
        click("Home")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        click("Use title from Mac")
        compose.onNodeWithText("Save").performScrollTo().assertIsEnabled()
        click("Save")
        val saved = phone.await { state -> state.items.any { it.title == "Call surgeon" && it.listId == phone.home } }
            .items.single { it.title.startsWith("Call ") }
        assertEquals("Please Bring card 👩‍💻 today", saved.notes)
        phone.sync()
        assertTrue(phone.state.local.drafts.orphaned.isEmpty())
        assertEquals(1, phone.state.items.count { it.title.startsWith("Call ") })
    }

    private fun saveCoveredDraft() {
        tapWidget(call)
        awaitDetails(call)
        field(0).performTextReplacement("Call home")
        tapNotification(call, post)
        awaitText("Missed reminders ▾")
        compose.onNodeWithText("Call").performTouchInput { swipeLeft() }
        awaitText("Undo")
        back()
        awaitText("Call home")
        click("Save")
        awaitText("Keep and save")
        assertTrue(phone.state.removing.isEmpty())
    }

    @Test fun saveDuringUndoKeepsTheDraftPastExpiryAndRotation() {
        saveCoveredDraft()
        rotate()
        awaitText("Keep and save")
        click("Keep and save")
        phone.await { state -> state.items.any { it.title == "Call home" } }
        Thread.sleep(6_100)
        phone.sync()
        assertEquals("Call home", phone.state.items.single { it.id == call.id }.title)
        assertEquals(1, phone.state.local.pending)
    }

    @Test fun deleteInConfirmationDiscardsDraftOnce() {
        saveCoveredDraft()
        click("Delete")
        phone.await { state -> state.items.none { it.id == call.id } }
        assertTrue(phone.state.removing.isEmpty())
        assertEquals(1, phone.state.local.pending)
    }

    @Test fun backFromConfirmationKeepsEditingWithoutATimer() {
        saveCoveredDraft()
        click("Back to editing")
        awaitText("Call home")
        assertTrue(phone.state.removing.isEmpty())
        assertEquals("Call", phone.state.items.single { it.id == call.id }.title)
        click("Save")
        phone.await { state -> state.items.any { it.title == "Call home" } }
    }

    @Test fun canCancelOrConfirmUnpairWhileRecoveryIsBlocked() {
        phone.kill()
        phone.actions.appendBytes(byteArrayOf(0))
        phone.start()
        phone.target.startActivity(intent())
        awaitText("Check pending changes")
        click("Unpair")
        click("Cancel")
        assertTrue(phone.state.isPaired && phone.actions.exists())
        click("Unpair")
        click("Confirm unpair")
        phone.await { !it.isPaired }
        assertTrue(!phone.actions.exists())
    }

    @Test fun damagedJournalOffersOnlyExplicitChanges() {
        phone.repository.remove(call)
        phone.await { it.removing.isNotEmpty() }
        phone.interruptSave("Bread")
        assertTrue(runBlocking { phone.repository.complete(post.id, true) })
        phone.kill()
        phone.actions.appendBytes(byteArrayOf(0, 1))
        phone.isCheckpointBroken = false
        phone.start()
        phone.target.startActivity(intent())
        awaitText("Check pending changes")
        phone.target.tapWidgetLine("Check pending changes. Open", phone.work)
        click("Retry local save")
        awaitText("Review pending changes")
        phone.target.tapWidgetLine("Open the app to review", phone.work)
        compose.onNodeWithText("Finish recovery").assertIsNotEnabled()
        click("Back")
        awaitText("Retry local save")
        click("Retry local save")
        awaitText("Review pending changes")
        compose.onAllNodesWithText("Skip")[0].performScrollTo().performClick()
        click("Mark complete")
        click("Finish recovery")
        val saved = phone.await { !it.isSaveBlocked }
        assertTrue(saved.items.single { it.id == post.id }.completed)
        assertTrue(saved.items.any { it.id == call.id })
        assertEquals(2, saved.local.pending)
    }

    @Test fun widgetKeepsRecoveryInstructionsAfterAnError() {
        phone.target.startActivity(intent())
        awaitText("All lists ▾")
        tapWidget(call)
        awaitDetails(call)
        field(0).performTextReplacement("Call draft")
        phone.isJournalBroken = true
        phone.repository.remove(post)
        phone.await { it.failures.isNotEmpty() }
        phone.isJournalBroken = false
        phone.interruptSave("Bread")
        awaitText("Retry local save")
        press("Retry local save")
        phone.await { it.message?.startsWith("Still unable") == true }
        val activity = activities(Stage.RESUMED).single()
        val before = activity.intent
        phone.target.tapWidgetLine("Local save interrupted. Open", phone.work)
        compose.waitUntil(WAIT) { activity.intent !== before }
        assertTrue(phone.state.failures.isNotEmpty())
        phone.isCheckpointBroken = false
        press("Retry local save")
        awaitText("Save")
        awaitText("Call draft")
        assertTrue(!isShown("Add todo"))
    }

    @Test fun failedCleanupBlocksPairingUntilRetry() {
        val blocker = phone.target.noBackupFilesDir.resolve("actions.archive-blocked")
        blocker.mkdir()
        val child = blocker.resolve("file").also { it.createNewFile() }
        try {
            phone.repository.unpair()
            phone.await { !it.isPaired }
            phone.target.startActivity(intent())
            compose.waitUntil(WAIT) { isShown("Pair with your Mac") || isShown("Retry") }
            assertTrue(isShown("Retry"))
            assertTrue(!isShown("Pair device"))
            click("Retry")
            phone.awaitStorage()
            assertEquals(StartupBlock.CLEANUP, phone.state.startupBlock)
            assertTrue(!isShown("Pair with your Mac"))
            child.delete()
            click("Retry")
            awaitText("Pair with your Mac")
            assertTrue(!blocker.exists())
        } finally {
            child.delete()
            blocker.delete()
        }
    }

    @Test fun lateCorruptionOffersRestoreBeforeReconnectingAndKeepsPendingActions() {
        phone.interruptSave("Bread")
        assertTrue(runBlocking { phone.repository.complete(call.id, true) })
        phone.kill()
        phone.isCheckpointBroken = false
        val file = phone.directory.resolve("local")
        val broken = byteArrayOf(1, 2)
        file.writeBytes(broken)
        val journal = phone.actions.readBytes()
        phone.isOriginalUnreadable = true
        phone.start()
        phone.target.startActivity(intent())
        awaitText("Download another copy")
        click("Download another copy")
        click("Confirm download")
        phone.await { it.isPaired }
        phone.isOriginalUnreadable = false
        phone.sync()
        assertEquals(StartupBlock.DOCUMENT, phone.state.startupBlock)
        assertEquals(NetworkMode.OFF, phone.state.copy(event = HostEvent.OFFLINE).networkMode(true))
        awaitText("Restore from Mac")
        click("Restore from Mac")
        click("Cancel")
        phone.repository.retry()
        phone.awaitStorage()
        assertEquals(StartupBlock.DOCUMENT, phone.state.startupBlock)
        assertTrue(file.readBytes().contentEquals(broken) && phone.actions.readBytes().contentEquals(journal))
        click("Restore from Mac")
        click("Confirm restore")
        phone.awaitStorage()
        assertEquals(null, phone.state.startupBlock)
        assertTrue(phone.directory.listFiles()!!.single { it.name.startsWith("local.unreadable-") }
            .readBytes().contentEquals(broken))
        assertTrue(!phone.directory.resolve("local.download").exists())
        phone.sync()
        phone.isOriginalUnreadable = true
        phone.start()
        assertEquals(StartupBlock.STORAGE, phone.state.startupBlock)
        phone.isOriginalUnreadable = false
        phone.start()
        assertTrue(phone.state.items.single { it.id == call.id }.completed)
        assertEquals(1, phone.state.local.pending)
    }

    @Test fun brokenSelectorRequiresConsentAndResumesWithoutChoosingAnOlderFile() {
        phone.kill()
        val original = phone.directory.resolve("local")
        val prior = original.readBytes()
        val selector = phone.directory.resolve("local.download")
        selector.writeBytes(byteArrayOf(1))
        phone.start()
        phone.target.startActivity(intent())
        awaitText("Download another copy")
        click("Retry")
        phone.awaitStorage()
        assertEquals(StartupBlock.STORAGE, phone.state.startupBlock)
        click("Download another copy")
        click("Cancel")
        assertTrue(selector.readBytes().contentEquals(byteArrayOf(1)))
        click("Download another copy")
        click("Confirm download")
        phone.awaitStorage()
        assertTrue(phone.state.isPaired && !phone.state.local.initialized)
        phone.start()
        assertTrue(phone.state.isPaired && !phone.state.local.initialized)
        val added = phone.add("New on Mac")
        phone.sync()
        phone.start()
        assertTrue(phone.state.items.any { it.id == added.id })
        assertTrue(prior.contentEquals(original.readBytes()))
    }

    @Test fun persistentReadFailureCanUseASeparateCopyWithoutUnpairing() {
        phone.interruptSave("Bread")
        assertTrue(runBlocking { phone.repository.complete(call.id, true) })
        phone.kill()
        phone.isCheckpointBroken = false
        val file = phone.directory.resolve("local")
        val original = file.readBytes()
        val journal = phone.actions.readBytes()
        phone.isOriginalUnreadable = true
        phone.start()
        phone.target.startActivity(intent())
        awaitText("Could not open saved todos")
        assertTrue(isShown("Download another copy"))
        click("Retry")
        phone.awaitStorage()
        click("Download another copy")
        click("Cancel")
        assertTrue(original.contentEquals(file.readBytes()) && journal.contentEquals(phone.actions.readBytes()))
        click("Download another copy")
        click("Confirm download")
        phone.await { it.isPaired }
        assertTrue(!phone.state.local.initialized)
        assertTrue(original.contentEquals(file.readBytes()) && journal.contentEquals(phone.actions.readBytes()))
        phone.start()
        assertTrue(phone.state.isPaired && !phone.state.local.initialized)
        phone.sync()
        phone.start()
        assertTrue(phone.state.items.single { it.id == call.id }.completed)
        assertEquals(1, phone.state.local.pending)
        phone.repository.unpair()
        phone.await { !it.isPaired }
        phone.pair()
        assertTrue(phone.state.items.single { it.id == call.id }.completed)
        assertTrue(original.contentEquals(file.readBytes()))
    }

    @Test fun keyLossOffersPairAgainWithoutDiscardingTheJournal() {
        phone.repository.remove(call)
        phone.await { it.removing.isNotEmpty() }
        phone.kill()
        phone.loseKey()
        val journal = phone.actions.readBytes()
        phone.start()
        phone.target.startActivity(intent())
        awaitText("Could not open local data")
        assertTrue(isShown("Pair again"))
        click("Pair again")
        awaitText("Pair with your Mac")
        back()
        awaitText("Could not open local data")
        assertTrue(journal.contentEquals(phone.actions.readBytes()))
        click("Pair again")
        field(0).performTextReplacement("test.invalid")
        field(1).performTextReplacement("012345")
        click("Pair device")
        phone.await { it.isPaired }
        assertEquals(call.id, phone.state.removing.single().todo.id)
        assertEquals(1, phone.pinAttempts)
    }

    @Test fun unreadableDocumentAllowsConfirmedUnpairEvenAfterRestoreFails() {
        phone.kill()
        val local = phone.directory.resolve("local")
        val broken = byteArrayOf(0)
        local.writeBytes(broken)
        phone.start()
        phone.target.startActivity(intent())
        awaitText("Could not open saved todos")
        assertTrue(isShown("Unpair"))
        click("Restore from Mac")
        phone.openFailure = java.io.IOException("Temporary read failure")
        click("Confirm restore")
        phone.awaitStorage()
        awaitText("Unpair")
        click("Unpair")
        click("Cancel")
        assertTrue(PairStore(phone.target).read() != null && phone.actions.exists())
        click("Unpair")
        click("Confirm unpair")
        awaitText("Pair with your Mac")
        assertEquals(null, PairStore(phone.target).read())
        assertTrue(!phone.actions.exists() && local.readBytes().contentEquals(broken))
    }

    @Test fun pendingWidgetTargetShowsMacStatusDuringRestoreAndOpensAfterSync() {
        phone.kill()
        phone.directory.resolve("local").writeBytes(byteArrayOf(0))
        phone.start()
        tapWidget(call)
        awaitText("Restore from Mac")
        click("Restore from Mac")
        click("Confirm restore")
        awaitText("Settings")
        assertTrue(!isShown("Opening reminder…"))
        awaitText("Pairing revoked")
        press("Settings")
        awaitText("Pair again")
        press("Back")
        phone.sync()
        awaitDetails(call)
    }

    @Test fun unreadableDocumentCanBeRestoredWithoutDiscardingActions() {
        phone.interruptSave("Bread")
        assertTrue(runBlocking { phone.repository.complete(call.id, true) })
        phone.kill()
        phone.isCheckpointBroken = false
        val credential = phone.target.noBackupFilesDir.resolve("pairing")
        val saved = credential.readBytes()
        val journal = phone.actions.readBytes()
        val local = phone.directory.resolve("local")
        val broken = byteArrayOf(1, 2, 3)
        local.writeBytes(broken)
        phone.start()
        phone.target.startActivity(intent())
        awaitText("Retry")
        assertTrue(isShown("Unpair"))
        click("Retry")
        phone.awaitStorage()
        click("Restore from Mac")
        click("Cancel")
        assertTrue(local.readBytes().contentEquals(broken))
        click("Restore from Mac")
        click("Confirm restore")
        phone.await { it.isPaired && it.startupBlock == null }
        assertTrue(!local.exists() && !phone.state.local.initialized)
        assertTrue(credential.readBytes().contentEquals(saved))
        assertTrue(phone.actions.readBytes().contentEquals(journal))
        val backup = phone.directory.listFiles()!!.single { it.name.startsWith("local.unreadable-") }
        assertTrue(backup.readBytes().contentEquals(broken))
        phone.sync()
        assertTrue(phone.state.items.single { it.id == call.id }.completed)
        phone.start()
        assertTrue(phone.state.items.single { it.id == call.id }.completed)
        assertEquals(1, phone.state.local.pending)
        assertTrue(backup.readBytes().contentEquals(broken))
    }

    @Test fun unreadablePairingCanBeDiscardedOnlyAfterConfirmation() {
        phone.repository.remove(call)
        phone.await { it.removing.isNotEmpty() }
        phone.kill()
        val credential = phone.target.noBackupFilesDir.resolve("pairing")
        val journal = phone.actions.readBytes()
        credential.writeBytes(byteArrayOf(0))
        phone.start()
        phone.target.startActivity(intent())
        awaitText("Could not open local data")
        assertTrue(isShown("Unpair"))
        click("Retry")
        phone.awaitStorage()
        click("Unpair")
        click("Cancel")
        assertTrue(credential.exists() && phone.actions.readBytes().contentEquals(journal))
        assertTrue(!isShown("Pair device"))
        click("Unpair")
        click("Confirm unpair")
        awaitText("Pair with your Mac")
        assertTrue(!credential.exists() && !phone.actions.exists())
        phone.install()
        phone.now += 10_000
        phone.start()
        assertTrue(phone.state.items.any { it.id == call.id })
    }

    @Test fun directoryPauseOffersRetryAndConfirmedUnpair() {
        phone.isJournalDirectoryBroken = true
        phone.start()
        assertEquals(SavePause.DIRECTORY, phone.state.pause)
        phone.target.startActivity(intent())
        awaitText("Retry local save")
        assertTrue(isShown("Unpair"))
        click("Unpair")
        click("Cancel")
        assertTrue(phone.state.isPaired && phone.actions.exists())
        click("Unpair")
        click("Confirm unpair")
        awaitText("Pair with your Mac")
        assertTrue(!phone.actions.exists())
    }
}
