package me.haroldmartin.einktodos

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Parcel
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.haroldmartin.todos.sync.HostEvent
import me.haroldmartin.todos.sync.LocalNameDns
import me.haroldmartin.todos.sync.NetworkSession
import me.haroldmartin.todos.sync.Pairing
import me.haroldmartin.todos.sync.Replica
import me.haroldmartin.todos.sync.SyncStatus
import me.haroldmartin.todos.sync.TodoItem
import me.haroldmartin.todos.sync.endpoint
import org.automerge.Document
import org.automerge.ObjectId
import org.automerge.ObjectType
import org.automerge.repo.Repo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Date
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class LaunchTest {
    @get:Rule
    val composeTestRule = createEmptyComposeRule()

    private val target get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun retainedPageConsumesLaunchExtrasOnce() {
        val browser = BrowserModel()
        val missed = Intent().putExtra(MISSED, arrayOf("a"))
        browser.receive(missed)
        browser.show(checkNotNull(browser.pending), 1, null)
        val page = browser.page(1)
        assertEquals(MISSED, page.listId)
        assertEquals(false, missed.hasExtra(MISSED))
        page.filter = Filter.ALL
        page.select("home")
        browser.receive(missed)
        assertEquals(null, browser.pending)
        assertEquals(Filter.ALL, browser.page(1).filter)
        assertEquals("home", browser.page(1).listId)
        page.open(me.haroldmartin.todos.sync.EditSession(TodoItem("a", "home", "Call"), null))
        assertEquals(null, browser.page(2).editor)

        val quick = Intent().putExtra(QUICK_ADD, "home")
        val widget = BrowserModel()
        widget.receive(quick)
        assertEquals(false, quick.hasExtra(QUICK_ADD))
        val session = me.haroldmartin.todos.sync.EditSession(TodoItem("", "home", ""), null)
        widget.show(checkNotNull(widget.pending), 1, session)
        assertEquals(PageKind.QUICK_ADD, widget.page(1).kind)
    }

    @Test
    fun recentsDoesNotReplayTheLastTap() {
        val browser = BrowserModel()
        val quick = Intent().putExtra(QUICK_ADD, "home")
        browser.receive(Intent(quick).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        assertEquals(null, browser.pending)
        browser.receive(quick)
        assertEquals("home", browser.pending?.quickList)
    }

    @Test
    fun launchesToPairing() {
        val intent = Intent(target, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use {
            composeTestRule.waitUntil(10_000) { target.todos.state.value.isReady }
            composeTestRule.onNodeWithText("E-ink Todos").assertIsDisplayed()
            composeTestRule.onNodeWithText("Pair with your Mac").assertIsDisplayed()
            if (target.networkAllowed()) {
                composeTestRule.onNodeWithText("Pair device").assertIsNotEnabled()
            } else {
                composeTestRule.onNodeWithText("Allow local network").assertIsDisplayed()
            }
        }
    }

    @Test
    fun freshDiscoveryLeadsAndIpOrVpnFallbackPreservesVerifiedName() {
        val testPreferences = "routes-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(target) {
            override fun checkSelfPermission(permission: String) = PackageManager.PERMISSION_GRANTED
            override fun getSharedPreferences(name: String, mode: Int) = target.getSharedPreferences(testPreferences, mode)
        }
        try {
            Repo.load().use { repo ->
                val document = repo.create().get().url
                fun pair(fingerprint: String) = Pairing(
                    "todos-sync://pair?fingerprint=$fingerprint&secret=${"0".repeat(64)}&document=$document",
                )
                val pair = pair("a".repeat(64))
                val files = LocalFiles(isolated, Storage())
                val name = endpoint("study-mac.local:47321")
                val ip = endpoint("192.0.2.20:47321")
                val vpn = endpoint("mac.example.com:47321")
                files.rememberRoute(pair, ip)
                files.rememberRoute(pair, name)
                assertEquals(listOf(name, ip), LocalFiles(isolated, Storage()).candidates(pair, emptyList(), ""))

                files.rememberRoute(pair, ip)
                assertEquals(listOf(name, ip, vpn), files.candidates(pair, emptyList(), vpn.authority))

                files.rememberRoute(pair, vpn)
                val moved = endpoint("study-mac.local:47322")
                val mac = Mac(name = "Studio", fingerprint = "a".repeat(12), endpoints = listOf(ip), namedEndpoint = moved)
                assertEquals(listOf(moved, name, vpn, ip), files.candidates(pair, listOf(mac), ""))
                assertEquals(listOf(vpn), files.candidates(pair("b".repeat(64)), listOf(mac), ""))

                files.preferences.saveVpnAddress(vpn.host)
                val replacement = endpoint("new-vpn.example.com:47322")
                files.preferences.saveVpnAddress(replacement.authority)
                val reloaded = LocalFiles(isolated, Storage())
                assertEquals(listOf(name, replacement), reloaded.candidates(pair, emptyList(), reloaded.preferences.vpnAddress))

                files.rememberRoute(pair, ip)
                files.rememberRoute(pair, replacement)
                files.preferences.saveVpnAddress("")
                assertEquals(listOf(name, ip), reloaded.candidates(pair, emptyList(), reloaded.preferences.vpnAddress))

                files.preferences.saveVpnAddress(name.authority)
                files.preferences.saveVpnAddress("")
                assertEquals(listOf(ip), reloaded.candidates(pair, emptyList(), reloaded.preferences.vpnAddress))
            }
        } finally {
            target.deleteSharedPreferences(testPreferences)
        }
    }

    @Test
    fun restoresNativeDocumentAndDoesNotToggleRepeatedCompletion() {
        val file = target.cacheDir.resolve(UUID.randomUUID().toString())
        val id = UUID.randomUUID().toString()
        val seed = Document()
        try {
            seed.startTransaction().use { tx ->
                tx.set(ObjectId.ROOT, "schemaVersion", 1)
                val lists = tx.set(ObjectId.ROOT, "lists", ObjectType.MAP)
                val list = tx.set(lists, id, ObjectType.MAP)
                tx.set(list, "name", "Travel")
                tx.set(list, "createdAt", Date())
                tx.set(list, "ext", ObjectType.MAP)
                tx.set(ObjectId.ROOT, "todos", ObjectType.MAP)
                tx.commit()
            }
            Repo.load().use { repo ->
                val status = SyncStatus(repo.create().get().url)
                Replica(file.toPath()).use { local ->
                    local.merge(seed, status)
                    val item = TodoItem("", id, "Pack 🎒")
                    local.save(local.edit(item), item)
                }
            }
            Replica(file.toPath()).use { local ->
                val item = local.state.snapshot.items.single()
                assertEquals("Pack 🎒", item.title)
                repeat(2) { local.complete(item.id, true) }
                assertEquals(2, local.state.pending)
            }
        } finally {
            seed.free()
            file.delete()
        }
    }

    private fun networkWithId(id: Int): Network {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeInt(id)
            parcel.setDataPosition(0)
            Network.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private fun dnsNetworks(default: Int, vararg others: Int) =
        DnsNetworks(networkWithId(default), (others.toList() + default).map { networkWithId(it) }.toSet())

    @Test fun localDnsIsReusedUntilTheDefaultNetworkChanges() {
        var active = dnsNetworks(51)
        val dns = NetworkLocalDns { active }
        val first = dns.current()
        active = dnsNetworks(51)
        assertSame(first, dns.current())
        active = dnsNetworks(52)
        val second = dns.current()
        try {
            assertNotSame(first, second)
            assertSame(second, dns.current())
        } finally {
            second.close()
        }
    }

    @Test fun localDnsIsReplacedWhenTheWifiUnderAVpnChanges() {
        val vpn = 60
        val vpnWifi = setOf(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_WIFI)
        var active = dnsNetworks(vpn, 51).copy(transports = vpnWifi)
        val dns = NetworkLocalDns { active }
        val office = dns.current()
        active = dnsNetworks(vpn, 51).copy(transports = vpnWifi)
        assertSame(office, dns.current())
        active = dnsNetworks(vpn, 52).copy(transports = vpnWifi)
        val home = dns.current()
        try {
            assertNotSame(office, home)
        } finally {
            home.close()
        }
    }

    @Test fun aDeniedCapabilitiesReadKeepsTheResolverUntilAReportedVpnTransportChanges() {
        val wifi = setOf(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_WIFI)
        val cellular = setOf(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_CELLULAR)
        val initial = dnsNetworks(60, 51, 52).copy(transports = wifi)
        var active = initial
        val dns = NetworkLocalDns { active }
        val first = dns.current()
        active = dnsNetworks(initial.default, initial.all) { throw SecurityException("Network capabilities unavailable") }
        assertTrue(active.isVpnOrUnknown)
        assertSame(first, dns.current())

        active = initial.copy(transports = cellular)
        dns.current().use { next -> assertNotSame(first, next) }
    }

    @Test fun aSlowVpnLookupSurvivesAnAutomaticRedial() {
        val directory = Files.createTempDirectory(target.cacheDir.toPath(), "vpn-dns")
        val release = CountDownLatch(1)
        val backupStarted = CountDownLatch(1)
        val releaseBackup = CountDownLatch(1)
        val calls = AtomicInteger()
        val events = LinkedBlockingQueue<HostEvent>()
        val loopback = InetAddress.getByName("127.0.0.1")
        try {
            LocalNameDns {
                if (calls.incrementAndGet() == 1) {
                    release.await()
                    listOf(loopback)
                } else {
                    backupStarted.countDown()
                    releaseBackup.await()
                    emptyList()
                }
            }.use { resolver ->
                val snapshot = dnsNetworks(60, 51, 52).copy(transports = setOf(NetworkCapabilities.TRANSPORT_VPN))
                val dns = NetworkLocalDns(createResolver = { resolver }) { snapshot }
                Repo.load().use { repo ->
                    val document = repo.create().get().url
                    val credential = "0".repeat(64)
                    val pair = Pairing("todos-sync://pair?fingerprint=$credential&secret=$credential&document=$document")
                    ServerSocket(0, 1, loopback).use { server ->
                        server.soTimeout = 5_000
                        val candidates = { listOf(endpoint("moving-mac.local:${server.localPort}")) }
                        NetworkSession(pair, directory, candidates, localDnsProvider = dns::current) { event, _ ->
                            events.offer(event)
                        }.use {
                            assertEquals(HostEvent.OFFLINE, events.poll(6, SECONDS))
                            assertTrue(backupStarted.await(5, SECONDS))
                            release.countDown()
                            server.accept().use { assertEquals(2, calls.get()) }
                        }
                    }
                }
            }
        } finally {
            release.countDown()
            releaseBackup.countDown()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun lostNetworkRemovesItsPublishedAddress() {
        // Supply real NSD event types in the two network callback orders.
        fun info(id: Int) = NsdServiceInfo().apply {
            serviceName = "Studio"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) network = networkWithId(id)
        }
        val queue = macResolutionQueue()
        val old = info(1)
        val next = info(2)
        val mac = Mac("Studio", "fp", listOf(java.net.URI("wss://192.168.1.10:47321/")))
        queue.add(old)
        queue.finished(checkNotNull(queue.next()), mac)
        assertEquals(listOf(mac), queue.macs.value)
        queue.add(next)
        val attempt = checkNotNull(queue.next())
        queue.lost(old)
        queue.failed(attempt)
        assertEquals(emptyList<Mac>(), queue.macs.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val moved = mac.copy(endpoints = listOf(java.net.URI("wss://192.168.2.10:47321/")))
            queue.add(next)
            queue.finished(checkNotNull(queue.next()), moved)
            queue.lost(old)
            assertEquals(listOf(moved), queue.macs.value)
        }
    }
}
