import me.haroldmartin.todos.sync.*
import org.automerge.repo.DocHandle
import org.automerge.repo.Repo
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import javax.jmdns.JmDNS

private fun addresses(pairing: Pairing) = when {
    System.getenv("TODOS_ENDPOINT") != null -> listOf(endpoint(System.getenv("TODOS_ENDPOINT")))
    pairing.remembered != null -> listOfNotNull(pairing.remembered)
    else -> JmDNS.create().use { dns ->
        dns.list("_todos-sync._tcp.local.", 4500)
            .filter { it.getPropertyString("fp") == pairing.fingerprint.take(12) }
            .flatMap { service -> service.inetAddresses.map {
                java.net.URI("wss", null, it.hostAddress, service.port, "/", null, null)
            } }
    }
}

private fun confirm(handle: DocHandle, status: SyncStatus) {
    val deadline = System.nanoTime() + SECONDS.toNanos(10)
    while (System.nanoTime() < deadline) {
        if (handle.withDocument { status.synced(it.heads) }.get(5, SECONDS)) return
        Thread.sleep(100)
    }
    error("Mac has not confirmed these document heads")
}

fun main(args: Array<String>) {
    val file = Path.of(System.getenv("TODOS_PAIR_FILE") ?: System.getProperty("user.home") + "/.todos-sync")
    if (args.first() == "pair" || args.first() == "pin") {
        val value = if (args.first() == "pin") {
            val manual = args.getOrNull(1) ?: System.getenv("TODOS_ENDPOINT")
            val address = manual ?: selectMac()
            val pin = System.console()?.readPassword("PIN: ")?.concatToString() ?: readln()
            pairWithPin(address, args.getOrNull(2) ?: "JVM", pin, remember = manual != null)
        } else args.getOrNull(1) ?: readln()
        Pairing(value)
        val temp = Files.createTempFile(file.toAbsolutePath().parent, ".pair", ".tmp",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        Files.writeString(temp, value)
        Files.move(temp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        return
    }
    val pairing = Pairing(Files.readString(file).trim())
    do {
        runCommand(pairing, args)
        if (args.first() != "watch") return
        System.err.println("Host disconnected. Reconnecting…")
        Thread.sleep(1000)
    } while (true)
}

private fun runCommand(pairing: Pairing, args: Array<String>) {
    HostDialer(pairing, { addresses(pairing) }, requireFeatures = false).use { dialer ->
      Repo.load().use { repo ->
        val status = SyncStatus(pairing.document)
        val connection = repo.dial(status.observe(dialer))
        connection.onEstablished().get(15, SECONDS)
        val handle = repo.find(pairing.document).get(20, SECONDS).orElseThrow()
        fun show() = handle.withDocument { doc ->
            doc.keys(doc.map(org.automerge.ObjectId.ROOT, "lists")).get().forEach { println("list\t$it") }
            doc.items().forEach(::println)
        }.get(5, SECONDS)
        when (args.first()) {
            "list" -> show()
            "sync" -> {
                confirm(handle, status)
                println("synced")
                show()
            }
            "watch" -> {
                val events = LinkedBlockingQueue<Boolean>()
                handle.addChangeListener { events.offer(true) }
                show()
                while (connection.isConnected) {
                    if (events.poll(1, SECONDS) == true) show()
                }
            }
            else -> {
                val id = handle.withDocument { it.applyCommand(args.toList()) }.get(5, SECONDS)
                confirm(handle, status)
                println(id)
            }
        }
    }
  }
}
