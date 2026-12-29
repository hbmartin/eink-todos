package me.haroldmartin.todos.sync

import java.net.InetAddress
import java.util.concurrent.TimeUnit.SECONDS

// Keep an unused result through the repository's maximum 30 second retry delay.
private val unusedLifetime = SECONDS.toNanos(35)
private val reuseLifetime = SECONDS.toNanos(2)

/** A worker or shared lookup can expire without exhausting a caller's own deadline. */
internal sealed interface DnsResult {
    data object Expired : DnsResult
    class Denied(val cause: SecurityException) : DnsResult
    class Failed(val cause: Throwable) : DnsResult
}

/** Answer age, route and first use are always read or updated under the network resolver's lock. */
internal class DnsAnswer(
    val addresses: List<InetAddress>,
    val session: Long,
    private val completedAt: Long,
) : DnsResult {
    private var usedAt: Long? = null
    private var usedBySession: Long? = null
    private var invalidated = false
    val isUsed get() = usedAt != null

    fun use(at: Long, session: Long) {
        if (isUsed) return
        usedAt = at
        usedBySession = session
    }

    fun wasUsedBefore(route: Long) = usedBySession?.let { it < route } == true

    fun invalidate() {
        invalidated = true
    }

    fun expired(at: Long): Boolean {
        if (invalidated) return true
        usedAt?.let { return at - it >= reuseLifetime }
        return at - completedAt >= unusedLifetime
    }

    // No caller can take this answer again, whenever its wait began. The fallback grace lasts at most one timeout.
    fun spent(at: Long, timeoutNanos: Long) = expired(if (isUsed) at else at - timeoutNanos)

    // Only an unused answer that was fresh at the start of this wait gets the bounded fallback grace.
    // The grace never extends a used answer or gives an expired answer priority for a reserved worker.
    fun eligible(at: Long, waitStartedAt: Long, route: Long, timeoutNanos: Long): Boolean {
        if (wasUsedBefore(route)) return false
        if (isUsed) return !expired(at)
        return !expired(waitStartedAt) && !expired(at - timeoutNanos)
    }
}
