package me.haroldmartin.einktodos

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.core.content.edit
import me.haroldmartin.todos.sync.ActionJournal
import me.haroldmartin.todos.sync.Pairing
import me.haroldmartin.todos.sync.Replica
import me.haroldmartin.todos.sync.ReplicaLocation
import me.haroldmartin.todos.sync.endpoint
import me.haroldmartin.todos.sync.isLocalName
import me.haroldmartin.todos.sync.pairWithPin
import java.io.IOException
import java.net.URI
import java.nio.file.Path
import java.util.UUID

private const val PAIRING_ID = "pairing-id"
private const val LAST_ROUTE = "last"
private const val LAST_LOCAL_NAME = "last-local-name"
private const val LAST_LOCAL_FINGERPRINT = "last-local-fingerprint"
private const val VPN_ADDRESS = "vpn"
private const val DISCOVERY_FINGERPRINT_LENGTH = 12
internal const val REVOKED = "revoked"

private fun String?.toRoute() = this?.takeIf { it.isNotBlank() }?.let { runCatching { endpoint(it) }.getOrNull() }

internal val SharedPreferences.vpnAddress get() = getString(VPN_ADDRESS, "").orEmpty()

internal fun SharedPreferences.saveVpnAddress(value: String) = edit {
    val previous = vpnAddress.toRoute()
    putString(VPN_ADDRESS, value)
    if (previous != null && previous != value.toRoute()) {
        if (previous == getString(LAST_ROUTE, null).toRoute()) remove(LAST_ROUTE)
        if (previous == getString(LAST_LOCAL_NAME, null).toRoute()) {
            remove(LAST_LOCAL_NAME)
            remove(LAST_LOCAL_FINGERPRINT)
        }
    }
}

internal sealed interface PairingCheck {
    data class Ready(val key: PairingKey, val document: String?) : PairingCheck
    data class Blocked(val message: String) : PairingCheck
}

/** Device tests replace these to interrupt a save or move the clock. */
@Suppress("AvoidMutableCollections") // java.nio.file.Path
internal data class Storage(
    val now: () -> Long = System::currentTimeMillis,
    val enroll: (List<URI>, String) -> Pairing = { routes, pin -> Pairing(pairWithPin(routes, Build.MODEL, pin)) },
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
        return if (recovery == StartupBlock.DOCUMENT) {
            location.restore(storage.replica)
        } else {
            location.open(allowDownload = recovery == StartupBlock.STORAGE, storage.replica)
        }
    }

    fun recoveryDocument(): String? = runCatching {
        preferences.getString(PAIRING_ID, null)?.let { ActionJournal.recoveryDocument(journalPath, it) }
    }.getOrNull()

    fun checkPairing(local: Replica?, expected: String?): PairingCheck {
        if (local == null && expected != null && expected != recoveryDocument()) {
            return PairingCheck.Blocked("Could not verify the saved pairing. The PIN was not sent. Go back and retry.")
        }
        val verified = runCatching { store.verifyKey(renewing = expected != null) }
        return when {
            verified.exceptionOrNull() is IOException -> PairingCheck.Blocked(
                "Android could not access pairing storage. The PIN was not sent. Check device storage and retry.",
            )
            verified.isFailure -> PairingCheck.Blocked(
                "Android could not use the pairing key. The PIN was not sent. Check device security and retry.",
            )
            runCatching { local?.saveForPairing() }.isFailure -> PairingCheck.Blocked(
                "Could not save your local edits. The PIN was not sent. Check device storage and retry.",
            )
            else -> PairingCheck.Ready(verified.getOrThrow(), expected)
        }
    }

    fun enroll(address: String, pin: String, ready: PairingCheck.Ready, nearby: Mac?): Pairing {
        val selected = nearby?.takeIf { it.endpoint.authority == address }
        val routes = listOf(endpoint(address.trim())) + selected?.endpoints.orEmpty()
        val pair = storage.enroll(routes, pin)
        require(ready.document == null || ready.document == pair.document.toString())
        store.write(pair, ready.key)
        preferences.edit { remove(REVOKED).remove(LAST_ROUTE).remove(LAST_LOCAL_NAME).remove(LAST_LOCAL_FINGERPRINT) }
        return pair
    }

    fun candidates(pair: Pairing, macs: List<Mac>, vpn: String): List<URI> {
        if (!app.networkAllowed()) return emptyList()
        val nearby = macs.filter { it.fingerprint == pair.fingerprint.take(DISCOVERY_FINGERPRINT_LENGTH) }
        val savedFingerprint = preferences.getString(LAST_LOCAL_FINGERPRINT, null)
        val last = preferences.getString(LAST_ROUTE, null).toRoute()?.takeIf {
            !it.isLocalName || savedFingerprint == null || savedFingerprint == pair.fingerprint
        }
        val savedName = preferences.getString(LAST_LOCAL_NAME, null).toRoute()?.takeIf {
            it.isLocalName && savedFingerprint == pair.fingerprint
        }
        return buildList {
            addAll(nearby.mapNotNull { it.namedEndpoint })
            savedName?.let { add(it) }
            last?.let { add(it) }
            nearby.forEach { addAll(it.endpoints) }
            vpn.toRoute()?.let { add(it) }
            pair.remembered?.let { add(it) }
        }
    }

    fun rememberRoute(pair: Pairing, uri: URI) {
        if (uri == preferences.vpnAddress.toRoute()) return
        preferences.edit {
            if (uri.isLocalName) {
                putString(LAST_LOCAL_NAME, uri.toString())
                putString(LAST_LOCAL_FINGERPRINT, pair.fingerprint)
            } else {
                putString(LAST_ROUTE, uri.toString())
            }
        }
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
