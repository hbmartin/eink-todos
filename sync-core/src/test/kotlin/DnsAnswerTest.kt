package me.haroldmartin.todos.sync

import java.net.InetAddress
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DnsAnswerTest {
    private val answer = DnsAnswer(listOf(InetAddress.getLoopbackAddress()), session = 0, completedAt = 0)
    private val timeout = SECONDS.toNanos(3)
    private val expiry = SECONDS.toNanos(35)
    private val graceEnd = expiry + timeout

    private fun eligible(at: Long, start: Long = expiry - 1) = answer.eligible(at, start, 0, timeout)

    @Test fun graceRequiresAFreshAnswerAtWaitStartAndEndsAtExactlyOneTimeout() {
        assertFalse(answer.expired(expiry - 1))
        assertTrue(answer.expired(expiry))
        assertFalse(eligible(expiry, start = expiry))
        assertTrue(eligible(graceEnd - 1))
        assertFalse(eligible(graceEnd))
        assertFalse(eligible(graceEnd + 1))
    }

    @Test fun firstUseAtTheEndOfGraceStartsExactlyOneReuseWindow() {
        val firstUse = graceEnd - 1
        val reuseEnd = firstUse + SECONDS.toNanos(2)
        assertTrue(eligible(firstUse))
        answer.use(firstUse, session = 0)
        assertTrue(eligible(graceEnd))
        answer.use(graceEnd, session = 1)
        assertTrue(eligible(reuseEnd - 1))
        assertFalse(eligible(reuseEnd))
        assertFalse(eligible(reuseEnd + 1))
    }
}
