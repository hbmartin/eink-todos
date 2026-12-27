package me.haroldmartin.todos.sync

import org.automerge.repo.DocHandle
import org.automerge.repo.Repo
import org.automerge.repo.RepoConfig
import org.automerge.repo.storage.FileSystemStorage
import java.net.URI
import java.nio.file.Path
import java.util.Optional
import java.util.concurrent.CompletableFuture

/** The caller serializes pump(), local mutations and close() on its own IO dispatcher. */
class NetworkSession(
    private val pairing: Pairing,
    directory: Path,
    addresses: () -> List<URI>,
    localDnsProvider: () -> LocalNameDns?,
    report: (HostEvent, URI) -> Unit,
) : AutoCloseable {
    constructor(
        pairing: Pairing,
        directory: Path,
        addresses: () -> List<URI>,
        localDns: LocalNameDns? = null,
        report: (HostEvent, URI) -> Unit,
    ) : this(pairing, directory, addresses, { localDns }, report)

    private val repo = Repo.load(RepoConfig.builder().storage(FileSystemStorage(directory)).build())
    private val status = SyncStatus(pairing.document)
    @Volatile private var caughtUp = false
    private val dialer = HostDialer(
        pairing, addresses, prefer = URI::isLocalName, localDnsProvider = localDnsProvider,
    ) { event, uri ->
        if (event != HostEvent.HEALTHY && event != HostEvent.ATTENTION) {
            // The event can reach pump() before the transport close callback.
            status.reset()
            caughtUp = false
        }
        report(event, uri)
    }
    private val connection = repo.dial(status.observe(dialer))
    private var lookup: CompletableFuture<Optional<DocHandle>>? = null

    fun pump(replica: Replica): Boolean {
        if (!connection.isConnected) return false
        val future = lookup ?: repo.find(pairing.document).also { lookup = it }
        if (!future.isDone) return false
        val handle = future.get().orElse(null)
        if (handle == null) {
            lookup = null
            return false
        }
        return handle.withDocument { remote ->
            if (!remote.get(org.automerge.ObjectId.ROOT, "schemaVersion").isPresent) false
            else {
                // A cached Repo handle can be available before the Mac has sent
                // its list removals. Wait for that baseline before publishing edits.
                if (status.synced(remote.heads)) caughtUp = true
                caughtUp && replica.merge(remote, status)
            }
        }.get()
    }

    override fun close() {
        dialer.close()
        connection.close()
        repo.close()
    }
}
