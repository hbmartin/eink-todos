package me.haroldmartin.einktodos

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.haroldmartin.todos.sync.HostEvent
import me.haroldmartin.todos.sync.NetworkSession
import me.haroldmartin.todos.sync.Pairing
import me.haroldmartin.todos.sync.endpoint
import me.haroldmartin.todos.sync.pairWithPin
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Optional test against the unmodified Swift host at 07875fc, via adb reverse. */
@RunWith(AndroidJUnit4::class)
class SwiftHostTest {
    @Test
    fun pairsAndRequiresMacUpgrade() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(target.packageName.endsWith(".sandbox") && arguments.containsKey("testPort"))
        val address = "127.0.0.1:${arguments.getString("testPort")}"
        val pin = checkNotNull(arguments.getString("testPin"))
        val pairing = Pairing(pairWithPin(address, "Android-test", pin))
        val store = PairStore(target)
        val temp = target.cacheDir.resolve("interop")
        try {
            store.write(pairing)
            val restored = checkNotNull(store.read())
            assertEquals(pairing.document, restored.document)
            val events = LinkedBlockingQueue<HostEvent>()
            NetworkSession(restored, temp.toPath(), { listOf(endpoint(address)) }) { event, _ ->
                events.offer(event)
            }.use {
                assertEquals(HostEvent.UPDATE_MAC, events.poll(12, TimeUnit.SECONDS))
            }
        } finally {
            store.forget()
            temp.deleteRecursively()
        }
    }
}
