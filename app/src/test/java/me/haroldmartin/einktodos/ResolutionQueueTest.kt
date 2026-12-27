package me.haroldmartin.einktodos

import java.net.Inet6Address
import java.net.InetAddress
import me.haroldmartin.todos.sync.HostEvent
import org.junit.Assert.*
import org.junit.Test

class ResolutionQueueTest {
    private val queue = ResolutionQueue<String> { it }

    @Test
    fun discoveredHostnameUsesAdvertisedPortAndKeepsScopedAddresses() {
        val ipv4 = InetAddress.getByName("192.0.2.21")
        val linkLocal = Inet6Address.getByAddress(null, InetAddress.getByName("fe80::1").address, 4)
        val mac = checkNotNull(discoveredMac("Studio display name", "fp", "studio-mac", 47322, listOf(linkLocal, ipv4)))
        assertEquals("studio-mac.local:47322", mac.endpoint.authority)
        assertEquals(listOf("192.0.2.21:47322", "[fe80:0:0:0:0:0:0:1%4]:47322"), mac.endpoints.map { it.authority })
    }

    @Test
    fun discoveryWithoutHostnameUsesResolvedIp() {
        val ip = InetAddress.getByName("192.0.2.21")
        val mac = checkNotNull(discoveredMac("Studio", "fp", null, 47322, listOf(ip)))
        assertNull(mac.namedEndpoint)
        assertEquals("192.0.2.21:47322", mac.endpoint.authority)
        assertNull(discoveredMac("Studio", "fp", null, 47322, emptyList()))
    }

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

    private data class Found(val name: String, val address: String, val network: String = "wifi")

    private val macs = ResolutionQueue<Found>(network = { it.network }, key = { it.name })
    private val old = Found("Studio", "10.0.0.2")
    private val moved = Found("Studio", "192.168.1.2")

    @Test
    fun lateAnswerCannotReplaceANewerAddress() {
        macs.add(old)
        val stale = checkNotNull(macs.next())
        macs.add(moved)
        assertNull(macs.next())
        assertTrue(macs.timedOut(stale))
        val fresh = checkNotNull(macs.next())
        assertEquals(moved, fresh.value)
        assertTrue(macs.finished(fresh))
        assertFalse(macs.finished(stale))
        assertNull(macs.next())
    }

    @Test
    fun replacedRecordIsStaleWheneverItsAnswerArrives() {
        // The old answer arrives first, while its own lookup still holds the slot.
        macs.add(old)
        val active = checkNotNull(macs.next())
        macs.add(moved)
        assertFalse(macs.finished(active))
        assertTrue(macs.finished(checkNotNull(macs.next())))

        // The old record waits for another turn when the Mac is found again.
        macs.reset()
        macs.add(old)
        val waiting = checkNotNull(macs.next())
        assertTrue(macs.timedOut(waiting))
        macs.add(moved)
        val fresh = checkNotNull(macs.next())
        assertFalse(macs.finished(waiting))
        assertTrue(macs.finished(fresh))
        assertNull(macs.next())
    }

    @Test
    fun repeatedDiscoveryKeepsTheNewestRecordAndItsLongerDeadline() {
        macs.add(old)
        val first = checkNotNull(macs.next())
        assertTrue(macs.timedOut(first))
        repeat(3) { macs.add(moved) }
        val retry = checkNotNull(macs.next())
        assertEquals(moved, retry.value)
        assertEquals(1, retry.service.timeouts)
        assertTrue(macs.timedOut(retry))
        val last = checkNotNull(macs.next())
        assertSame(retry.service, last.service)
        assertEquals(2, last.service.timeouts)
        // A slow reply to an earlier attempt still counts, because the record is current.
        assertTrue(macs.finished(retry))
        assertFalse(macs.finished(last))
        assertFalse(macs.finished(first))
        assertNull(macs.next())
        // A new discovery after success starts again with the normal deadline.
        macs.add(moved)
        assertEquals(0, macs.next()?.service?.timeouts)
    }

    @Test
    fun busyRetryUsesTheNewestRecord() {
        macs.add(old)
        val busy = checkNotNull(macs.next())
        assertTrue(macs.busy(busy))
        macs.add(moved)
        assertNull(macs.next())
        macs.resume(busy)
        val fresh = checkNotNull(macs.next())
        assertEquals(moved, fresh.value)
        macs.add(old)
        // A replaced record does not hold the slot for a retry of its own.
        assertFalse(macs.busy(fresh))
        assertEquals(old, macs.next()?.value)
        assertFalse(macs.finished(busy))
        assertFalse(macs.finished(fresh))
    }

    @Test
    fun scanResetAndLossRejectEveryEarlierLookup() {
        macs.add(old)
        val before = checkNotNull(macs.next())
        assertTrue(macs.timedOut(before))
        macs.reset()
        macs.add(moved)
        val after = checkNotNull(macs.next())
        assertFalse(macs.finished(before))
        assertTrue(macs.lost(moved))
        assertFalse(macs.finished(after))
        macs.add(old)
        assertFalse(macs.finished(after))
        assertTrue(macs.finished(checkNotNull(macs.next())))
    }

    @Test
    fun losingTheOldNetworkKeepsTheMacFoundOnTheNewOne() {
        macs.add(old)
        assertTrue(macs.finished(checkNotNull(macs.next())))
        macs.add(moved.copy(network = "home"))
        assertFalse(macs.lost(old))
        assertTrue(macs.finished(checkNotNull(macs.next())))
        assertTrue(macs.lost(moved.copy(network = "home")))
        // Before Android 13 the platform does not name the network.
        assertTrue(queue.lost("unknown"))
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

    private fun Found.result() = Mac(name, "fp", listOf(java.net.URI("wss://$address:47321/")))

    @Test fun oldPublishedEndpointIsLostEvenIfTheNewNetworkFails() {
        for (timeout in listOf(false, true)) {
            macs.reset()
            macs.add(old)
            macs.finished(checkNotNull(macs.next()), old.result())
            assertEquals(old.result(), macs.macs.value.single())
            macs.add(moved.copy(network = "new"))
            val replacement = checkNotNull(macs.next())
            assertFalse(macs.lost(old))
            assertTrue(macs.macs.value.isEmpty())
            if (timeout) assertTrue(macs.timedOut(replacement)) else macs.failed(replacement)
            assertTrue(macs.macs.value.isEmpty())
        }
    }

    @Test fun newerPublicationSurvivesOldNetworkLossAndLateAnswer() {
        macs.add(old)
        val stale = checkNotNull(macs.next())
        assertTrue(macs.timedOut(stale))
        val fresh = moved.copy(network = "new")
        macs.add(fresh)
        macs.finished(checkNotNull(macs.next()), fresh.result())
        macs.lost(old)
        assertFalse(macs.finished(stale, old.result()))
        assertEquals(listOf(fresh.result()), macs.macs.value)
        macs.reset()
        assertTrue(macs.macs.value.isEmpty())
    }
}
