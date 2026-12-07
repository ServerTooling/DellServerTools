package com.lilayam.dellservertools.desktop.reminders

import com.lilayam.dellservertools.core.MemoryTextStore
import com.lilayam.dellservertools.core.reminders.ReminderBook
import com.lilayam.dellservertools.core.reminders.ReminderTimes
import com.lilayam.dellservertools.desktop.claude.DesktopAlert
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReminderControllerTest {
    private val hour = 3_600_000L
    private var now = 1_796_644_800_000L // 2026-12-07 12:00 UTC
    private val store = MemoryTextStore()
    private val utc = ZoneId.of("UTC")
    private var ids = 0
    private fun book() = ReminderBook(store, { now }, { "r${++ids}" })
    private val alerts = mutableListOf<DesktopAlert>()
    private val notify: (DesktopAlert) -> Unit = { alerts += it }

    private fun controller(b: ReminderBook = book()) = ReminderController(b, { now }, { utc })

    @Test
    fun `a reminder is announced once when its time comes while the app runs`() {
        val c = controller()
        c.openForm(null, "2026-12-07", "13:00")
        c.edit(c.state.value.form!!.copy(title = "Stand up"))
        c.save(ReminderTimes.parse("2026-12-07", "13:00", utc))
        assertEquals(listOf("Stand up"), c.state.value.reminders.map { it.title })

        c.tick(notify)
        assertTrue(alerts.isEmpty())
        now += hour
        c.tick(notify)
        c.tick(notify)
        assertEquals(1, alerts.size)
        assertEquals(DesktopAlert.Kind.REMINDER, alerts.single().kind)
        assertEquals("Stand up", alerts.single().title)
        assertTrue(c.state.value.missed.isEmpty(), "announced on time is not missed")
    }

    @Test
    fun `reminders that came due while the app was closed are announced once at start and kept as missed`() {
        val b = book()
        b.add("Pay rent", "", now + hour)
        b.add("Water plants", "", now + 2 * hour)
        b.add("Later", "", now + 10 * hour)
        now += 3 * hour // the app was closed for three hours
        val c = controller(b)
        c.catchUp(notify)
        assertEquals(1, alerts.size)
        assertEquals("2 reminders came due while the app was closed", alerts.single().title)
        assertEquals(listOf("Pay rent", "Water plants"), c.state.value.missed.map { it.title })

        // Starting again announces nothing twice, and the notice stays until dismissed.
        c.catchUp(notify)
        assertEquals(1, alerts.size)
        assertEquals(2, c.state.value.missed.size)
        c.dismissMissed()
        assertTrue(c.state.value.missed.isEmpty())
        // They stay in the list as due until marked done.
        assertEquals(2, c.state.value.reminders.count { it.firedAt != null && !it.done })
        // The one that was not due yet still fires on time.
        now += 8 * hour
        c.tick(notify)
        assertEquals("Later", alerts.last().title)
    }

    @Test
    fun `one missed reminder is named in the notification`() {
        val b = book()
        b.add("Call mum", "", now + hour)
        now += 2 * hour
        controller(b).catchUp(notify)
        assertEquals("Missed reminder: Call mum", alerts.single().title)
    }

    @Test
    fun `marking a missed reminder done takes it off the missed notice`() {
        val b = book()
        val r = b.add("x", "", now + hour)
        now += 2 * hour
        val c = controller(b)
        c.catchUp(notify)
        c.markDone(r.id)
        assertTrue(c.state.value.missed.isEmpty())
        c.markUndone(r.id)
        assertFalse(c.state.value.reminders.single().done)
    }

    @Test
    fun `form validation keeps the form open with a message`() {
        val c = controller()
        c.openForm(null, "2026-12-07", "13:00")
        c.save(null)
        assertTrue(c.state.value.error!!.contains("yyyy-MM-dd"))
        c.edit(c.state.value.form!!.copy(title = "x"))
        c.save(now - hour)
        assertEquals("Pick a time in the future.", c.state.value.error)
        assertTrue(c.state.value.reminders.isEmpty())
        c.closeForm()
        assertNull(c.state.value.form)
    }

    @Test
    fun `edit and delete`() {
        val b = book()
        val r = b.add("old", "", now + hour)
        val c = controller(b)
        c.refresh()
        c.openForm(b.get(r.id), "2026-12-07", "13:00")
        c.edit(c.state.value.form!!.copy(title = "new"))
        c.save(r.dueAt)
        assertEquals("new", c.state.value.reminders.single().title)
        c.delete(r.id)
        assertTrue(c.state.value.reminders.isEmpty())
    }
}
