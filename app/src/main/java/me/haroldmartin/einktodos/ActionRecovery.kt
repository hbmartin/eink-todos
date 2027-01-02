package me.haroldmartin.einktodos

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import me.haroldmartin.riso.RisoButton
import me.haroldmartin.riso.RisoButtonEmphasis
import me.haroldmartin.todos.sync.Change
import me.haroldmartin.todos.sync.InvalidCheckpointException
import me.haroldmartin.todos.sync.LocalState
import me.haroldmartin.todos.sync.Pairing
import me.haroldmartin.todos.sync.PendingAction
import me.haroldmartin.todos.sync.TodoItem
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException

internal enum class SavePause { CHECKPOINT, DIRECTORY, JOURNAL }
internal enum class StartupBlock { READ, DOCUMENT, STORAGE, CLEANUP }

// DocHandle.withDocument returns a future. Only a checkpoint decode failure
// authorizes offering Restore, even when discovered inside the first merge.
internal fun Throwable.isInvalidCheckpoint(): Boolean = when (this) {
    is InvalidCheckpointException -> true
    is ExecutionException, is CompletionException -> cause?.isInvalidCheckpoint() == true
    else -> false
}

internal fun ScreenState.blockOpen(pair: Pairing, failure: Throwable, retrying: Boolean = false) = copy(
    startupBlock = if (failure.isInvalidCheckpoint()) StartupBlock.DOCUMENT else StartupBlock.STORAGE,
    recoveryDocument = pair.document.toString(),
    message = if (retrying) "Could not restore. Check device storage and retry." else null,
)

internal enum class Operation { COMPLETE, REOPEN, REMOVE, UNDO }
internal data class ActionKey(val todo: String, val operation: Operation)

// An instruction to retry must still have a target, including an active Undo button.
internal fun ScreenState.withCurrentFailures(): ScreenState {
    if (failures.isEmpty()) return this
    val targets = items.associateBy { it.id }
    val current = failures.filterKeys { key ->
        val todo = targets[key.todo]
        val removal = removing.firstOrNull { it.todo.id == key.todo }
        val isUndoable = removal?.isUndoable == true
        // Even a repeated completion can still cancel a pending swipe.
        when (key.operation) {
            Operation.COMPLETE -> todo != null && (!todo.completed || isUndoable)
            Operation.REOPEN -> todo != null && (todo.completed || isUndoable)
            Operation.REMOVE -> todo != null && removal == null
            Operation.UNDO -> isUndoable
        }
    }
    return if (current.size == failures.size) this else copy(failures = current)
}

internal val ScreenState.recoveryNotice: String
    get() = when {
        review != null -> "Open the app to review pending changes."
        pause == SavePause.JOURNAL -> "Check pending changes. Open the app to retry."
        else -> "Local save interrupted. Open the app to retry."
    }

@Composable
internal fun RetryStartup(state: ScreenState, repository: TodoRepository) {
    val block = checkNotNull(state.startupBlock)
    var isRenewing by remember(block, state.recoveryDocument) { mutableStateOf(false) }
    if (isRenewing) {
        BackHandler { isRenewing = false }
        Column {
            RisoButton(onClick = { isRenewing = false }) { Text("Back") }
            PairScreen(repository, state)
        }
        return
    }
    Form {
        when (block) {
            StartupBlock.CLEANUP -> {
                Heading("Finish unpairing")
                Text("Could not finish removing private pairing data. Check device storage and retry before pairing.")
            }
            StartupBlock.READ -> {
                Heading("Could not open local data")
                Text("Your files are still on this device. Retry to open your saved pairing.")
            }
            StartupBlock.DOCUMENT -> {
                Heading("Could not open saved todos")
                Text("Your pairing and pending actions are still saved. Check device storage and retry.")
            }
            StartupBlock.STORAGE -> {
                Heading("Could not open saved todos")
                Text("Check available memory and device storage, then retry. Your pending actions are still saved.")
            }
        }
        RisoButton(onClick = repository::retryStartup) { Text("Retry") }
        if (state.hasRenewalTarget) {
            Text("Pair again with the same Mac document to keep your pending actions.")
            RisoButton(onClick = { isRenewing = true }) { Text("Pair again") }
        }
        when (block) {
            StartupBlock.DOCUMENT, StartupBlock.STORAGE -> RestoreControls(repository, block)
            StartupBlock.READ -> UnpairControls(repository)
            StartupBlock.CLEANUP -> Unit
        }
    }
}

@Composable
private fun RestoreControls(repository: TodoRepository, block: StartupBlock) {
    var isConfirming by remember(block) { mutableStateOf(false) }
    val isSeparate = block == StartupBlock.STORAGE
    val start = if (isSeparate) "Download another copy" else "Restore from Mac"
    val confirm = if (isSeparate) "Confirm download" else "Confirm restore"
    Column {
        if (isConfirming) {
            if (isSeparate) {
                Text("If the file still won’t open, keep it on this device and use a new copy from your Mac?")
            } else {
                Text("Keep a private copy of the unreadable file and fetch your lists from the Mac?")
            }
            Text("Edits saved only in the original may be lost. Pending actions will wait for the lists to arrive.")
            RisoButton(onClick = { repository.restoreFromMac(block) }) { Text(confirm) }
            RisoButton(onClick = { isConfirming = false }) { Text("Cancel") }
        } else {
            RisoButton(onClick = { isConfirming = true }) { Text(start) }
            UnpairControls(repository)
        }
    }
}

internal data class ReviewItem(val todo: TodoItem, val list: String, val choices: List<PendingAction>)

// One explicit outcome per saved item. A missing record could have canceled any
// operation, so even a valid earlier delete cannot be selected by default.
internal class ActionReview(local: LocalState, candidates: List<PendingAction>) {
    private val lists = local.snapshot.lists.associate { it.id to it.name }
    private val todos = (local.snapshot.items.filter { it.listId in lists } + local.drafts.orphaned)
        .associateBy { it.id }
    val items = candidates.groupBy { it.todo }.mapNotNull { (id, actions) ->
        val todo = todos[id] ?: return@mapNotNull null
        val changes = actions.filter { action ->
            when (action.change) {
                Change.DELETE -> true
                Change.COMPLETE -> !todo.completed && todo.listId in lists
                Change.REOPEN -> todo.completed && todo.listId in lists
            }
        }.distinctBy { it.change }
        if (changes.isEmpty()) null else ReviewItem(todo, lists[todo.listId] ?: "Needs a list", changes)
    }

    fun accepts(selected: Set<String>): Boolean =
        items.asSequence()
            .flatMap { it.choices }
            .filter { it.id in selected }
            .distinctBy { it.todo }
            .count() == selected.size
}

@Composable
internal fun PausedSave(state: ScreenState, repository: TodoRepository) {
    Column {
        Removals(state, repository)
        Form {
            if (state.pause == SavePause.JOURNAL) {
                Heading("Check pending changes")
                Text("Some changes could not be verified. Editing and sync are paused. Retry to review them.")
            } else {
                Heading("Local save interrupted")
                if (state.pause == SavePause.DIRECTORY) {
                    Text("Editing and sync are paused. Saved completions will apply after you retry.")
                } else {
                    Text("Your last change may already be on this device. Editing and sync are paused.")
                }
            }
            RisoButton(onClick = repository::retryLocalSave) { Text("Retry local save") }
            if (state.pause == SavePause.JOURNAL || state.pause == SavePause.DIRECTORY) {
                UnpairControls(repository)
            }
        }
    }
}

@Composable
internal fun UnpairControls(repository: TodoRepository) {
    var isConfirming by remember { mutableStateOf(false) }
    if (isConfirming) {
        Text("Unpair and discard pending actions and their recovery copies? Saved document files stay on this device.")
        RisoButton(onClick = repository::unpair) { Text("Confirm unpair") }
        RisoButton(onClick = { isConfirming = false }) { Text("Cancel") }
    } else {
        RisoButton(onClick = { isConfirming = true }) { Text("Unpair") }
    }
}

@Composable
internal fun ReviewActions(review: ActionReview, repository: TodoRepository) {
    var answers by rememberSaveable(review) { mutableStateOf(emptyMap<String, String>()) }
    val back = { repository.closeReview(review) }
    BackHandler(onBack = back)
    Form {
        Heading("Review pending changes")
        Text("Some changes could not be read. Only the changes you choose will be applied.")
        if (review.items.isEmpty()) Text("No pending changes could be matched to saved todos.")
        review.items.forEach { item ->
            Rule()
            Heading(item.todo.title)
            Text(item.list + if (item.todo.completed) " · Completed" else " · Open")
            val id = item.todo.id
            item.choices.forEach { action ->
                val label = when (action.change) {
                    Change.COMPLETE -> "Mark complete"
                    Change.REOPEN -> "Reopen"
                    Change.DELETE -> "Delete"
                }
                ReviewOption(label, answers[id] == action.id) { answers = answers + (id to action.id) }
            }
            ReviewOption("Skip", answers[id] == "") { answers = answers + (id to "") }
        }
        Rule()
        Text("A private copy of the damaged file will stay on this device until you unpair.")
        RisoButton(
            enabled = review.items.all { it.todo.id in answers },
            onClick = { repository.finishReview(review, answers.values.filter { it.isNotEmpty() }.toSet()) },
            modifier = Modifier.fillMaxWidth(),
            emphasis = RisoButtonEmphasis.Strong,
        ) { Text("Finish recovery") }
        ListOption("Back", select = back)
    }
}

@Composable
private fun ReviewOption(label: String, selected: Boolean, choose: () -> Unit) {
    RisoButton(
        onClick = choose,
        modifier = Modifier.fillMaxWidth(),
        emphasis = if (selected) RisoButtonEmphasis.Strong else RisoButtonEmphasis.Standard,
    ) { Text(if (selected) "✓ $label" else label) }
}
