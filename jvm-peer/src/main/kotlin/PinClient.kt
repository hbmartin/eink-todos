import java.net.URI
import javax.jmdns.JmDNS

fun selectMac(): String = JmDNS.create().use { dns ->
    val services = dns.list("_todos-sync._tcp.local.", 4500).filter { it.inetAddresses.isNotEmpty() }
    require(services.isNotEmpty()) { "No Mac found. Supply HOST[:PORT] to pin." }
    services.forEachIndexed { i, service -> System.err.println("${i + 1}. ${service.name}") }
    System.err.print("Mac number: ")
    val service = services[readln().toInt() - 1]
    URI("wss", null, service.inetAddresses.first().hostAddress, service.port, "/", null, null).toString()
}
