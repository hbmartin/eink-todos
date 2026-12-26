import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import javax.jmdns.JmDNS
import me.haroldmartin.todos.sync.*
import org.automerge.repo.DocHandle
import org.automerge.repo.Repo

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
        } else {
            require(args.size == 1) { "Read the pairing link from standard input" }
            System.console()?.readPassword("Pairing link: ")?.concatToString() ?: readln()
        }
        require(runCatching { Pairing(value) }.isSuccess) { "Invalid pairing link" }
        val temp = Files.createTempFile(file.toAbsolutePath().parent, ".pair", ".tmp",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        Files.writeString(temp, value)
        Files.move(temp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        return
    }
    val pairing = Pairing(Files.readString(file).trim())
    if (args.first() == "watch") watch { runCommand(pairing, args) }
    else runCommand(pairing, args)
}

internal fun watch(pause: (Long) -> Unit = Thread::sleep, attempt: () -> Unit) {
    var delay = 1000L
    while (true) {
        try {
            attempt()
            delay = 1000L
        } catch (error: Exception) {
            val cause = if (error is ExecutionException) error.cause else error
            if (cause !is IOException && cause !is TimeoutException) throw error
        }
        System.err.println("Host disconnected. Reconnecting…")
        pause(delay)
        delay = minOf(delay * 2, 30_000L)
    }
}

private fun runCommand(pairing: Pairing, args: Array<String>) {
    val stopped = CompletableFuture<HostEvent>()
    val strict = System.getenv("TODOS_REQUIRE_FEATURES") == "1"
    HostDialer(pairing, { addresses(pairing) }, requireFeatures = strict) { event, _ ->
        if (event in setOf(HostEvent.REJECTED, HostEvent.REVOKED, HostEvent.UPDATE_MAC)) stopped.complete(event)
    }.use { dialer ->
        Repo.load().use { repo ->
            val status = SyncStatus(pairing.document)
            val connection = repo.dial(status.observe(dialer))
            fun <T> await(task: CompletableFuture<T>, seconds: Long): T {
                CompletableFuture.anyOf(stopped, task).get(seconds, SECONDS)
                check(!stopped.isDone) { "Host stopped sync: ${stopped.get()}" }
                return task.get()
            }
            await(connection.onEstablished(), 15)
            val handle = await(repo.find(pairing.document), 20).orElseThrow()
            fun show() = handle.withDocument { doc ->
                val snapshot = doc.snapshot()
                snapshot.lists.forEach { println("list\t${it.id}") }
                snapshot.rows().forEach(::println)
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
                    while (connection.isConnected && !stopped.isDone) {
                        if (events.poll(1, SECONDS) == true) show()
                    }
                    check(!stopped.isDone) { "Host stopped sync: ${stopped.get()}" }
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
