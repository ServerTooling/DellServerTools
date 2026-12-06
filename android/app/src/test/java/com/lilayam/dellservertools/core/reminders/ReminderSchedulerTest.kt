package com.lilayam.dellservertools.core.reminders

import com.lilayam.dellservertools.core.MemoryTextStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReminderSchedulerTest {
    private class FakeBackend(var exactAllowed: Boolean = true) : AlarmBackend {
        val alarms = linkedMapOf<String, Pair<Long, Boolean>>()
        override fun canScheduleExact() = exactAllowed
        override fun schedule(id: String, atMillis: Long, exact: Boolean) { alarms[id] = atMillis to exact }
        override fun cancel(id: String) { alarms.remove(id) }
    }

    private val hour = 3_600_000L
    private var now = 1_000_000_000_000L
    private val store = MemoryTextStore()
    private var n = 0
    private val book = ReminderBook(store, { now }, { "r${++n}" })
    private val backend = FakeBackend()
    private val scheduler = ReminderScheduler(book, backend) { now }

    @Test
    fun `an alarm per pending reminder, moved, removed and not set for done ones`() {
        val a = book.add("A", "", now + hour)
        scheduler.update(a)
        assertEquals(mapOf("r1" to (now + hour to true)), backend.alarms)

        val moved = book.edit("r1", "A", "", now + 2 * hour)
        scheduler.update(moved)
        assertEquals(now + 2 * hour, backend.alarms.getValue("r1").first)

        scheduler.update(book.markDone("r1")!!)
        assertTrue(backend.alarms.isEmpty())

        val b = book.add("B", "", now + hour)
        scheduler.update(b)
        book.delete("r2")
        scheduler.remove("r2")
        assertTrue(backend.alarms.isEmpty())
    }

    @Test
    fun `without exact alarms the alarm is inexact and the UI can tell`() {
        backend.exactAllowed = false
        assertFalse(scheduler.exact())
        scheduler.update(book.add("A", "", now + hour))
        assertFalse(backend.alarms.getValue("r1").second)
    }

    @Test
    fun `resync after a reboot sets every future alarm again`() {
        book.add("future", "", now + hour)
        book.add("later", "", now + 2 * hour)
        backend.alarms.clear() // the reboot lost them
        assertTrue(scheduler.resync().isEmpty())
        assertEquals(setOf("r1", "r2"), backend.alarms.keys)
    }

    @Test
    fun `resync keeps alarms for the future and drops them for fired and done`() {
        book.add("future", "", now + 5 * hour)
        book.add("fired", "", now + hour)
        book.add("done", "", now + hour)
        now += 2 * hour
        book.markFired("r2")
        book.markDone("r3")
        backend.alarms.clear()
        val overdue = scheduler.resync()
        assertTrue(overdue.isEmpty(), "fired and done ones are not announced again")
        assertEquals(setOf("r1"), backend.alarms.keys)
    }

    @Test
    fun `resync returns exactly the pending overdue reminders`() {
        book.add("a", "", now + hour)
        book.add("b", "", now + 3 * hour)
        now += 2 * hour
        val overdue = scheduler.resync()
        assertEquals(listOf("r1"), overdue.map { it.id })
        assertEquals(setOf("r2"), backend.alarms.keys)
    }
}
