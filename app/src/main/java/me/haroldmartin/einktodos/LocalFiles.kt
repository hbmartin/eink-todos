package me.haroldmartin.einktodos

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.core.content.edit
import me.haroldmartin.todos.sync.ActionJournal
import me.haroldmartin.todos.sync.InvalidCheckpointException
import me.haroldmartin.todos.sync.Pairing
import me.haroldmartin.todos.sync.Replica
import me.haroldmartin.todos.sync.ReplicaLocation
import me.haroldmartin.todos.sync.pairWithPin
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

private const val PAIRING_ID = "pairing-id"
internal const val REVOKED = "revoked"

/** Device tests replace these to interrupt a save or move the clock. */
@Suppress("AvoidMutableCollections") // java.nio.file.Path
internal data class Storage(
    val now: () -> Long = System::currentTimeMillis,
    val enroll: (String, String) -> Pairing = { address, pin -> Pairing(pairWithPin(address, Build.MODEL, pin)) },
    val pairStore: (Context) -> PairStore = { PairStore(it) },
    val replica: (Path) -> Replica = { Replica(it) },
    val journal: (Path, Pairing, String) -> ActionJournal = { file, pair, id ->
        ActionJournal(file, pair.document.toString(), id)
    },
)

/** All pairing files are accessed on the repository's serial dispatcher. */
@Suppress("AvoidMutableCollections") // java.nio.file.Path
internal class LocalFiles(private val app: Context, private val storage: Storage) {
    val preferences: SharedPreferences = app.getSharedPreferences("sync", Context.MODE_PRIVATE)
    val store by lazy { storage.pairStore(app) }
    private val journalPath get() = app.noBackupFilesDir.resolve("actions").toPath()

    fun path(pair: Pairing, name: String): Path =
        app.noBackupFilesDir.resolve(pair.document.toString().removePrefix("automerge:")).resolve(name).toPath()

    fun open(pair: Pairing, recovery: StartupBlock?): Replica {
        val location = ReplicaLocation(path(pair, "local"))
        if (recovery == StartupBlock.STORAGE) {
            // Separate consent to start a download without touching the old checkpoint.
            return runCatching { storage.replica(location.current()) }.getOrElse {
                location.separateCopy(storage.replica)
            }
        }
        val file = location.current()
        // Even after confirmation, keep the original if a transient read failure cleared.
        return try {
            storage.replica(file)
        } catch (invalid: InvalidCheckpointException) {
            if (recovery != StartupBlock.DOCUMENT) throw invalid
            val backup = file.resolveSibling("local.unreadable-" + UUID.randomUUID())
            Files.move(file, backup, StandardCopyOption.ATOMIC_MOVE)
            FileChannel.open(file.parent).use { it.force(true) }
            storage.replica(file)
        }
    }

    fun recoveryDocument(): String? = runCatching {
        preferences.getString(PAIRING_ID, null)?.let { ActionJournal.recoveryDocument(journalPath, it) }
    }.getOrNull()

    fun pairingProblem(local: Replica?, recovery: String?): String? {
        if (recovery != null && recovery != recoveryDocument()) {
            return "Could not verify the saved pairing. The PIN was not sent. Go back and retry."
        }
        val verified = runCatching { store.verifyKey(renewing = local != null || recovery != null) }
        return when {
            verified.isFailure -> {
                "Android could not use the pairing key. The PIN was not sent. Check device security and retry."
            }
            runCatching { local?.saveForPairing() }.isFailure -> {
                "Could not save your local edits. The PIN was not sent. Check device storage and retry."
            }
            else -> {
                null
            }
        }
    }

    fun enroll(address: String, pin: String, expectedDocument: String?): Pairing {
        val pair = storage.enroll(address.trim(), pin)
        require(expectedDocument == null || expectedDocument == pair.document.toString())
        store.write(pair)
        preferences.edit { remove(REVOKED).remove("last") }
        return pair
    }

    @SuppressLint("UseKtx") // Check the result of commit.
    fun cleanUnpaired(fresh: Boolean) {
        store.clearKey()
        ActionJournal.forget(journalPath)
        val reset = preferences.edit().clear()
        if (fresh) reset.putString(PAIRING_ID, UUID.randomUUID().toString())
        check(reset.commit())
    }

    fun loadJournal(pair: Pairing) = storage.journal(journalPath, pair, pairingId()).apply {
        confirm(pairingSaved = isPairingIdSaved())
    }

    // Accepted actions belong to one pairing. A new pairing for the same document gets a new ID.
    private fun pairingId() = preferences.getString(PAIRING_ID, null)
        ?: UUID.randomUUID().toString().also { preferences.edit(commit = true) { putString(PAIRING_ID, it) } }

    // A failed write leaves the new value in memory. Committing it again writes only what the disk still lacks.
    // The KTX function drops the result.
    @SuppressLint("UseKtx")
    fun isPairingIdSaved() = preferences.edit().putString(PAIRING_ID, pairingId()).commit()
}
