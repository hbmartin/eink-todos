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
        assertTrue(queue.timedOut(hung))
        val next = checkNotNull(queue.next())
        assertFalse(queue.timedOut(hung))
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
    fun slowServiceTakesAnotherTurnAfterTheOthers() {
        queue.add("slow")
        queue.add("other")
        val slow = checkNotNull(queue.next())
        assertTrue(queue.timedOut(slow))
        assertTrue(queue.finished(checkNotNull(queue.next())))
        val again = checkNotNull(queue.next())
        assertEquals("slow", again.value)
        assertEquals(1, again.service.timeouts)
        assertTrue(queue.finished(again))
        assertFalse(queue.finished(slow))
        assertNull(queue.next())
    }

    @Test
    fun lateFailureCannotEndTheRetry() {
        queue.add("slow")
        val first = checkNotNull(queue.next())
        assertTrue(queue.timedOut(first))
        val retry = checkNotNull(queue.next())
        queue.failed(first)
        assertNull(queue.next())
        assertTrue(queue.finished(retry))
    }

    @Test
    fun lateAnswerAlsoEndsTheRetry() {
        queue.add("slow")
        queue.add("other")
        val first = checkNotNull(queue.next())
        assertTrue(queue.timedOut(first))
        assertTrue(queue.finished(checkNotNull(queue.next())))
        val retry = checkNotNull(queue.next())
        assertTrue(queue.finished(first))
        assertFalse(queue.timedOut(retry))
        assertFalse(queue.finished(retry))
        assertNull(queue.next())
    }

    @Test
    fun answerAfterTheDeadlineCountsOnceUnlessTheServiceIsLost() {
        queue.add("slow")
        val slow = checkNotNull(queue.next())
        assertTrue(queue.timedOut(slow))
        assertTrue(queue.finished(slow))
        assertFalse(queue.finished(slow))
        assertNull(queue.next())

        queue.add("gone")
        val gone = checkNotNull(queue.next())
        assertTrue(queue.timedOut(gone))
        queue.lost("gone")
        assertFalse(queue.finished(gone))
        assertNull(queue.next())
    }

    @Test
    fun busyServicesWaitUntilTheHungRequestFreesItsSlot() {
        queue.add("hung")
        queue.add("other")
        val hung = checkNotNull(queue.next())
        assertTrue(queue.timedOut(hung))
        repeat(10) { index ->
            val other = checkNotNull(queue.next())
            assertEquals("other", other.value)
            assertTrue(queue.busy(other))
            assertEquals(index + 1, other.service.busyReplies)
            // Finding another service must not cut the delay short.
            queue.add("new")
            assertNull(queue.next())
            queue.resume(other)
        }
        assertTrue(queue.busy(checkNotNull(queue.next())))
        queue.failed(hung)
        assertEquals("other", queue.next()?.value)
    }

    @Test
    fun definiteFailureEndsTheAttempt() {
        queue.add("broken")
        queue.add("other")
        val broken = checkNotNull(queue.next())
        queue.failed(broken)
        assertFalse(queue.finished(broken))
        assertTrue(queue.finished(checkNotNull(queue.next())))
        assertNull(queue.next())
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
