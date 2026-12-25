package me.haroldmartin.einktodos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ResolutionQueueTest {
    @Test
    fun replacementWaitsForPreviousScanAndDiscardsItsQueue() {
        val queue = ResolutionQueue<String>()
        queue.add("resolving")
        queue.add("obsolete")
        assertEquals("resolving", queue.next())
        queue.reset()
        queue.add("replacement")
        assertNull(queue.next())
        queue.finished()
        assertEquals("replacement", queue.next())
        queue.finished()
        assertNull(queue.next())
    }
}
