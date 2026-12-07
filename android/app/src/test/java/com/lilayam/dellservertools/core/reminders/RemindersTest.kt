package com.lilayam.dellservertools.core.reminders

import com.lilayam.dellservertools.core.MemoryTextStore
import java.time.ZoneId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class RemindersTest {
    private val ny = ZoneId.of("America/New_York")
    private val utc = ZoneId.of("UTC")
    private val hour = 3_600_000L

    // 2026-12-07 12:00 UTC = 07:00 in New York.
    private var now = 1_796_644_800_000L
    private val store = MemoryTextStore()
    private var n = 0
    private val book = ReminderBook(store, { now }, { "r${++n}" })

    @Test
    fun `add, list, edit, mark done and delete`() {
        val a = book.add("  Call   the plumber ", "  about the tap ", now + 2 * hour)
        val b = book.add("Water plants", "", now + hour)
        assertEquals("Call the plumber", a.title)
        assertEquals("about the tap", a.note)
        assertEquals(listOf("r2", "r1"), book.all().map { it.id }, "soonest first")

        val edited = book.edit("r1", "Call the plumber", "tap and boiler", now + 2 * hour)
        assertEquals("tap and boiler", edited.note)
        assertEquals(a.dueAt, edited.dueAt)

        assertTrue(book.markDone("r2")!!.done)
        assertEquals(listOf("r1", "r2"), book.all().map { it.id }, "done ones go last")
        assertEquals(listOf("r1"), book.pending().map { it.id })
        assertFalse(book.markUndone("r2")!!.done)

        assertTrue(book.delete("r1"))
        assertFalse(book.delete("r1"))
        assertEquals(listOf("r2"), book.all().map { it.id })
        assertEquals(b.dueAt, book.get("r2")!!.dueAt)
    }

    @Test
    fun `it survives a restart with a new book on the same store sees everything`() {
        book.add("Keep me", "note", now + hour)
        val again = ReminderBook(store, { now }, { "x" })
        assertEquals("Keep me", again.all().single().title)
    }

    @Test
    fun `garbage or a missing store is an empty list`() {
        assertTrue(book.all().isEmpty())
        store.write("not json")
        assertTrue(book.all().isEmpty())
        store.write("""{"reminders":[{"nope":1},{"id":"a","title":"ok","dueAt":5}]}""")
        assertEquals(listOf("a"), book.all().map { it.id })
    }

    @Test
    fun `a list that can't be read is never written over`() {
        book.add("Keep me", "", now + hour)
        val saved = store.text
        var locked = true // e.g. antivirus holding the file for a moment
        val flaky = object : com.lilayam.dellservertools.core.TextStore {
            override fun read(): String? = if (locked) throw java.io.IOException("locked") else store.read()
            override fun write(text: String) = store.write(text)
        }
        val b = ReminderBook(flaky, { now }, { "new" })
        assertThrows<ReminderException> { b.add("Another", "", now + hour) }
        assertThrows<ReminderException> { b.edit("r1", "Changed", "", now + hour) }
        assertNull(b.markFired("r1"))
        assertFalse(b.delete("r1"))
        b.acknowledgeMissed()
        assertEquals(saved, store.text)

        store.write("not json") // a hand-edited file: kept for the user to fix, not replaced
        locked = false
        assertThrows<ReminderException> { b.add("Another", "", now + hour) }
        assertEquals("not json", store.text)
    }

    @Test
    fun `validation says what is wrong`() {
        assertEquals("Give the reminder a title.", assertThrows<ReminderException> { book.add("  ", "", now + hour) }.message)
        assertEquals("Pick a time in the future.", assertThrows<ReminderException> { book.add("x", "", now) }.message)
        assertTrue(assertThrows<ReminderException> { book.add("x".repeat(121), "", now + hour) }.message!!.contains("120"))
        assertTrue(assertThrows<ReminderException> { book.add("x", "n".repeat(501), now + hour) }.message!!.contains("500"))
        assertEquals("That reminder is gone.", assertThrows<ReminderException> { book.edit("zzz", "x", "", now + hour) }.message)
    }

    @Test
    fun `the list is capped`() {
        repeat(ReminderRules.MAX_REMINDERS) { book.add("r", "", now + hour) }
        assertTrue(assertThrows<ReminderException> { book.add("one more", "", now + hour) }.message!!.contains("200"))
    }

    @Test
    fun `due and fired follow the injected clock, and firing happens once`() {
        book.add("A", "", now + hour)
        assertTrue(book.due().isEmpty())
        now += 2 * hour
        assertEquals(listOf("r1"), book.due().map { it.id })
        assertEquals(ReminderStatus.DUE, book.get("r1")!!.status(now))
        assertEquals(now, book.markFired("r1")!!.firedAt)
        assertNull(book.markFired("r1"), "already announced")
        assertTrue(book.due().isEmpty())
        assertEquals(ReminderStatus.DUE, book.get("r1")!!.status(now), "stays open until done")
    }

    @Test
    fun `changing the time makes a fired or done reminder upcoming again`() {
        book.add("A", "", now + hour)
        now += 2 * hour
        book.markFired("r1")
        book.markDone("r1")
        val moved = book.edit("r1", "A", "", now + hour)
        assertFalse(moved.done)
        assertNull(moved.firedAt)
        assertEquals(ReminderStatus.UPCOMING, moved.status(now))
    }

    @Test
    fun `missed ones are listed until acknowledged or done`() {
        book.add("A", "", now + hour)
        book.add("B", "", now + hour)
        now += 2 * hour
        book.markFired("r1", missed = true)
        book.markFired("r2", missed = true)
        assertEquals(2, book.missed().size)
        book.markDone("r2")
        assertEquals(listOf("r1"), book.missed().map { it.id })
        book.acknowledgeMissed()
        assertTrue(book.missed().isEmpty())
        assertEquals(ReminderStatus.DUE, book.get("r1")!!.status(now))
    }

    @Test
    fun `typed times are read in the given zone, strictly`() {
        assertEquals(1_796_644_800_000L, ReminderTimes.parse("2026-12-07", "7:00", ny))
        assertEquals(1_796_644_800_000L, ReminderTimes.parse("2026-12-07", "12:00", utc))
        assertNull(ReminderTimes.parse("2026-02-30", "09:00", utc))
        assertNull(ReminderTimes.parse("2026-12-07", "25:00", utc))
        assertNull(ReminderTimes.parse("tomorrow", "09:00", utc))
        assertEquals("2026-12-07", ReminderTimes.dateText(now, ny))
        assertEquals("07:00", ReminderTimes.timeText(now, ny))
    }

    @Test
    fun `daylight saving moves a gap time forward and keeps 9 oclock at 9 oclock`() {
        // 2026-03-08 02:30 does not exist in New York; it resolves to 03:30 EDT.
        val gap = ReminderTimes.parse("2026-03-08", "2:30", ny)!!
        assertEquals("03:30", ReminderTimes.timeText(gap, ny))
        val before = ReminderTimes.parse("2026-03-07", "9:00", ny)!!
        val after = ReminderTimes.parse("2026-03-09", "9:00", ny)!!
        assertEquals(47 * hour, after - before)
    }

    @Test
    fun `describe says today, tomorrow and dates, with the year only when it differs`() {
        assertEquals("Today 07:30", ReminderTimes.describe(now + hour / 2, now, ny))
        assertEquals("Tomorrow 07:00", ReminderTimes.describe(now + 24 * hour, now, ny))
        assertEquals("Yesterday 07:00", ReminderTimes.describe(now - 24 * hour, now, ny))
        assertEquals("Fri Dec 11, 07:00", ReminderTimes.describe(now + 96 * hour, now, ny))
        assertEquals("Sat Jan 2 2027, 07:00", ReminderTimes.describe(now + 26 * 24 * hour, now, ny))
        // The same instant is another day in another zone.
        assertEquals("Today 23:00", ReminderTimes.describe(now + 11 * hour, now, utc))
        assertEquals("Today 18:00", ReminderTimes.describe(now + 11 * hour, now, ny))
    }

    @Test
    fun `quick picks drop this evening once it is too close`() {
        assertEquals(listOf("In 1 hour", "This evening", "Tomorrow morning"), ReminderTimes.quickPicks(now, ny).map { it.first })
        val late = now + 11 * hour // 18:00 in New York
        assertEquals(listOf("In 1 hour", "Tomorrow morning"), ReminderTimes.quickPicks(late, ny).map { it.first })
        assertEquals("09:00", ReminderTimes.timeText(ReminderTimes.quickPicks(now, ny).last().second, ny))
    }
}
