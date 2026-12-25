package me.haroldmartin.todos.sync

import com.fasterxml.jackson.dataformat.cbor.CBORFactory
import org.automerge.Document
import org.automerge.ObjectId
import org.automerge.ObjectType
import org.automerge.repo.Repo
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Date
import java.util.UUID
import kotlin.test.*

class ReplicaTest {
    private val work = UUID.randomUUID().toString()
    private val home = UUID.randomUUID().toString()

    private fun seed() = Document().also { doc ->
        doc.startTransaction().use { tx ->
            tx.set(ObjectId.ROOT, "schemaVersion", 1)
            val lists = tx.set(ObjectId.ROOT, "lists", ObjectType.MAP)
            for (id in listOf(work, home)) {
                val row = tx.set(lists, id, ObjectType.MAP)
                tx.set(row, "name", if (id == work) "Work" else "Home")
                tx.set(row, "createdAt", Date())
                tx.set(row, "ext", ObjectType.MAP)
            }
            tx.set(ObjectId.ROOT, "todos", ObjectType.MAP)
            tx.commit()
        }
    }

    @Test fun checkpointBeforeCloseAndUnlinkRecovery() {
        val directory = Files.createTempDirectory("replica")
        val path = directory.resolve("phone")
        val remote = seed()
        try {
            Repo.load().use { repo ->
                val status = SyncStatus(repo.create().get().url)
                val value = TodoItem("", work, "Send invoice", "𝄞", priority = Priority.HIGH)
                Replica(path).use { local ->
                    local.merge(remote, status)
                    local.save(local.edit(value), value)
                    val item = local.state.snapshot.items.single()
                    local.complete(item.id, true)
                    local.complete(item.id, true)
                    assertEquals(2, local.state.pending)
                    Replica(path).use { restored ->
                        assertEquals(local.state, restored.state)
                        remote.startTransaction().use { tx ->
                            tx.delete(tx.map(ObjectId.ROOT, "lists"), work)
                            tx.commit()
                        }
                        restored.merge(remote, status)
                        val draft = restored.state.drafts.orphaned.single()
                        assertEquals(item.copy(completed = true), draft)
                        restored.save(restored.edit(draft), draft.copy(listId = home))
                        assertTrue(restored.state.drafts.orphaned.isEmpty())
                        restored.merge(remote, status)
                        restored.merge(remote, status)
                        val saved = remote.snapshot().items.single()
                        assertEquals(home, saved.listId)
                        assertTrue(saved.completed)
                        assertEquals("𝄞", saved.notes)
                        assertEquals(Priority.HIGH, saved.priority)
                    }
                }
            }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun recoverOnlyUndeliveredAppAndWidgetAdditions() {
        val directory = Files.createTempDirectory("offline")
        val path = directory.resolve("phone")
        val remote = seed()
        val previous = remote.applyCommand(listOf("add", work, "Previously delivered"))
        val due = DueDate.parse("2027-03-14T13:00[America/Phoenix]")
        try {
            Repo.load().use { repo ->
                val status = SyncStatus(repo.create().get().url)
                Replica(path).use { phone ->
                    phone.merge(remote, status)
                    for (title in listOf("From app", "From widget")) {
                        val todo = TodoItem("", work, title, due = due)
                        phone.save(phone.edit(todo), todo)
                    }
                    assertEquals(2, phone.state.pending)
                }
                remote.startTransaction().use { tx ->
                    tx.delete(tx.map(ObjectId.ROOT, "lists"), work)
                    tx.delete(tx.map(ObjectId.ROOT, "todos"), previous)
                    tx.commit()
                }
                Replica(path).use { phone ->
                    phone.merge(remote, status)
                    assertTrue(remote.snapshot().items.isEmpty())
                }
                Replica(path).use { phone ->
                    val drafts = phone.state.drafts.orphaned
                    assertEquals(setOf("From app", "From widget"), drafts.map { it.title }.toSet())
                    for (draft in drafts) {
                        val edit = phone.edit(draft)
                        val moved = draft.copy(listId = home)
                        phone.save(edit, moved)
                        assertFails { phone.save(edit, moved) }
                    }
                    repeat(3) { phone.merge(remote, status) }
                    assertEquals(2, remote.snapshot().items.size)
                    assertTrue(remote.snapshot().items.all { it.listId == home && it.due == due })
                    assertTrue(phone.state.drafts.orphaned.isEmpty())
                }
            }
        } finally {
            remote.free()
            directory.toFile().deleteRecursively()
        }
    }

    @Test fun idempotentCompletionAndReopen() {
        val document = seed()
        try {
            val id = document.applyCommand(listOf("add", work, "One"))
            document.applyCommand(listOf("complete", id))
            val heads = document.heads.toList()
            document.applyCommand(listOf("complete", id))
            assertEquals(heads, document.heads.toList())
            document.applyCommand(listOf("reopen", id))
            document.applyCommand(listOf("move", id, home))
            val item = document.snapshot().items.single()
            assertEquals(home, item.listId)
            assertFalse(item.completed)
            assertFails { document.applyCommand(listOf("move", id, "bad")) }
            document.startTransaction().use { tx ->
                tx.set(tx.map(ObjectId.ROOT, "todos"), "invalid", "bad")
                tx.commit()
            }
            assertEquals(listOf(item), document.snapshot().items)
            assertEquals(1, document.snapshot().invalidRows)
        } finally { document.free() }
    }

    @Test fun alertHistoryAndTimeZones() {
        val date = LocalDate.of(2026, 3, 8)
        val utc = ZoneId.of("UTC")
        val first = DueDate(date, LocalTime.of(9, 0), "America/Phoenix")
        val second = DueDate(date, LocalTime.of(9, 0))
        val now = first.deadline(utc)!!
        val items = listOf(first, second, DueDate(date), first, first).mapIndexed { i, d ->
            TodoItem(i.toString(), work, "Item", due = d, completed = i == 4)
        }
        assertEquals(now - 7 * 3600000, second.deadline(utc))
        assertEquals(now, schedule(items, now - 1, emptySet(), utc).next)
        assertEquals(0, schedule(items, now, null, utc).missed.size)
        val late = schedule(items, now, emptySet(), utc)
        assertEquals(3, late.missed.size)
        assertTrue(schedule(items, now, late.delivered, utc).missed.isEmpty())
        assertEquals(1, schedule(items.take(1), now, emptySet(), utc).missed.size)
    }

    @Test fun macFeatureNegotiation() {
        assertEquals(HostEvent.UPDATE_MAC, upgradeResult(101, null, null, true))
        assertEquals(HostEvent.UPDATE_MAC, upgradeResult(101, "reminders-v1", null, true))
        assertEquals(HostEvent.UPDATE_MAC, upgradeResult(101, "revocation-v1", null, true))
        assertEquals(HostEvent.CONNECTED, upgradeResult(101, FEATURES, null, true))
        assertEquals(HostEvent.REJECTED, upgradeResult(403, null, null, true))
        assertEquals(HostEvent.REVOKED, upgradeResult(403, null, "1", true))
        assertEquals(HostEvent.OFFLINE, upgradeResult(0, null, null, true))
        assertEquals(47321, endpoint("my-mac").port)
        assertEquals(47322, endpoint("my-mac:47322").port)
        assertFails { endpoint("ws://my-mac") }
        fun message(state: String): ByteArray {
            val buffer = ByteArrayOutputStream()
            CBORFactory().createGenerator(buffer).use {
                it.writeStartObject()
                it.writeStringField("type", "todos-bridge-v1")
                it.writeStringField("documentId", "doc")
                it.writeStringField("state", state)
                it.writeEndObject()
            }
            return buffer.toByteArray()
        }
        assertEquals(HostEvent.ATTENTION, bridgeMessage(message("attention"), "automerge:doc"))
        assertEquals(HostEvent.HEALTHY, bridgeMessage(message("healthy"), "automerge:doc"))
        assertFails { bridgeMessage(message("healthy"), "automerge:other") }
        assertFails { readHeads(byteArrayOf(0x42, 2, 1)) }
    }
}
