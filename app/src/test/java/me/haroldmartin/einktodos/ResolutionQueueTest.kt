package me.haroldmartin.einktodos

import me.haroldmartin.todos.sync.HostEvent
import org.junit.Assert.*
import org.junit.Test

class ResolutionQueueTest {
    private val queue = ResolutionQueue<String> { it }

    @Test
    fun replacementWaitsForPreviousScanAndDiscardsItsQueue() {
        queue.add("resolving")
        queue.add("obsolete")
        val old = checkNotNull(queue.next())
        queue.reset()
        queue.add("replacement")
        assertNull(queue.next())
        assertFalse(queue.finished(old))
        val replacement = checkNotNull(queue.next())
        assertEquals("replacement", replacement.value)
        assertTrue(queue.finished(replacement))
        assertNull(queue.next())
    }

    @Test
    fun timeoutReleasesSlotAndLateCallbacksCannotReleaseNewerAttempt() {
        queue.add("hung")
        val hung = checkNotNull(queue.next())
        queue.reset()
        queue.add("new")
        queue.add("last")
        assertTrue(queue.release(hung))
        val next = checkNotNull(queue.next())
        assertFalse(queue.release(hung))
        assertFalse(queue.finished(hung))
        assertNull(queue.next())
        assertTrue(queue.finished(next))
        assertEquals("last", queue.next()?.value)
    }

    @Test
    fun lossRetiresQueuedAndInflightEntriesEvenWhenNameReturns() {
        queue.add("Mac")
        val old = checkNotNull(queue.next())
        queue.add("gone")
        queue.lost("gone")
        queue.lost("Mac")
        queue.add("Mac")
        assertFalse(queue.finished(old))
        assertEquals("Mac", queue.next()?.value)
    }

    @Test
    fun busyBackendDoesNotStarveOtherServices() {
        queue.add("busy")
        queue.add("other")
        repeat(3) { index ->
            val active = checkNotNull(queue.next())
            assertTrue(queue.finished(active))
            assertEquals(index < 2, queue.retry(active))
        }
        assertEquals("other", queue.next()?.value)
    }

    @Test
    fun networkChangeWhileRevokedKeepsDiscoveryWithoutDialing() {
        val state = ScreenState(isPaired = true, event = HostEvent.REVOKED)
        assertEquals(NetworkMode.DISCOVER, state.networkMode(true))
        assertEquals(NetworkMode.OFF, state.copy(isAccessMissing = true).networkMode(true))
        assertEquals(NetworkMode.DISCOVER, state.networkMode(true))
        assertEquals(NetworkMode.OFF, state.networkMode(false))
        assertEquals(NetworkMode.SYNC, state.copy(event = HostEvent.OFFLINE).networkMode(true))
    }
}
