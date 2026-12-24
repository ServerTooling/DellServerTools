package com.lilayam.dellservertools.desktop.reminders

import com.lilayam.dellservertools.core.MemoryTextStore
import com.lilayam.dellservertools.core.reminders.ReminderBook
import com.lilayam.dellservertools.desktop.claude.DesktopAlert
import com.lilayam.dellservertools.desktop.waitFor
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Windows' stand-in for alarms: one Task Scheduler wake-up, always at the next pending reminder. */
class ReminderWakeTest {
    private val hour = 3_600_000L
    private var now = 1_796_644_800_000L // 2026-12-07 12:00 UTC
    private val utc = ZoneId.of("UTC")
    private var ids = 0
    private val book = ReminderBook(MemoryTextStore(), { now }, { "r${++ids}" })
    private val wakes = CopyOnWriteArrayList<Long?>()
    private val c = ReminderController(book, { now }, { utc }, wake = { wakes += it })

    @Test
    fun `the wake-up follows the next pending reminder and goes away with the last one`() {
        c.refresh()
        waitFor("no wake-up") { wakes == listOf<Long?>(null) }
        val a = book.add("Later", "", now + 2 * hour)
        val b = book.add("Sooner", "", now + hour)
        c.refresh()
        waitFor("sooner") { wakes.last() == now + hour }
        val before = wakes.size
        c.refresh()
        Thread.sleep(200)
        assertEquals(before, wakes.size, "an unchanged next reminder must not run PowerShell again")
        c.markDone(b.id)
        waitFor("later") { wakes.last() == now + 2 * hour }
        c.delete(a.id)
        waitFor("removed") { wakes.last() == null }
    }

    @Test
    fun `started by Task Scheduler, a reminder due just now is on time, an old one is missed`() {
        val alerts = mutableListOf<DesktopAlert>()
        book.add("Old", "", now + hour)
        book.add("Now", "", now + 3 * hour)
        now += 3 * hour + 60_000
        c.catchUp(ReminderController.WOKEN_GRACE_MS) { alerts += it }
        assertEquals(listOf("Now", "Missed reminder: Old"), alerts.map { it.title })
        assertEquals(listOf("Old"), c.state.value.missed.map { it.title })
    }

    @Test
    fun `the PowerShell registers one task for this user, in local time on every Windows language`() {
        val scripts = mutableListOf<String>()
        val w = TaskSchedulerWake("C:\\Users\\owner\\AppData\\Local\\DellServerTools\\DellServerTools.exe", { ZoneId.of("America/Chicago") }, { scripts += it })
        w.set(now)
        w.set(null)
        val s = scripts[0]
        assertTrue(s.contains("ParseExact('2026-12-07T06:00:00', 'yyyy-MM-ddTHH:mm:ss', [Globalization.CultureInfo]::InvariantCulture)"), s)
        assertTrue(s.contains("-Argument '--reminder-wake'") && s.contains("-StartWhenAvailable") && s.contains("Register-ScheduledTask -TaskName 'Benchyard reminder'"), s)
        assertTrue(!s.contains("-RunLevel Highest") && !s.contains("-User"), "never needs admin rights")
        // Removing a task that isn't there (no reminders yet) is not a failure.
        for (name in listOf("Benchyard reminder", "Dell Server Tools reminder")) {
            assertTrue(scripts[1].contains("Get-ScheduledTask -TaskName '$name' -ErrorAction SilentlyContinue | " +
                "Unregister-ScheduledTask -Confirm:\$false"), scripts[1])
        }
        // Scheduling also removes the task of the app's earlier name, and does so before registering the new one.
        val old = s.indexOf("Get-ScheduledTask -TaskName 'Dell Server Tools reminder'")
        assertTrue(old in 0 until s.indexOf("Register-ScheduledTask"), s)
        // Both report their own outcome: exit 0 when done, else 1 with the reason on stderr.
        scripts.forEach { assertTrue(it.startsWith("\$ErrorActionPreference = 'Stop'; try { ") &&
            it.endsWith("; exit 0 } catch { [Console]::Error.WriteLine(\$_.Exception.Message); exit 1 }"), it) }
    }

    @Test
    fun `a failure names PowerShell's exit code and reason`() {
        assertEquals("PowerShell exited with 1: Access is denied.", TaskSchedulerWake.failure(1, "Access is denied.\r\n"))
        assertEquals("PowerShell exited with 1: (no output)", TaskSchedulerWake.failure(1, ""))
    }

    @Test
    fun `Linux sets one persistent systemd user timer and replaces it`() {
        val runs = CopyOnWriteArrayList<List<String>>()
        val w = SystemdWake("/home/u/.local/share/benchyard/current/bin/DellServerTools", { utc }, run = { runs += it; 0 })
        w.set(now + hour)
        // Only timers: the service may be the app a reminder woke, and stopping it would kill that app.
        assertEquals(listOf("systemctl", "--user", "stop", "benchyard-reminder-*.timer"), runs[0])
        val schedule = runs[1]
        assertTrue("--unit=benchyard-reminder-${(now + hour) / 1000}" in schedule)
        assertTrue("--on-calendar=2026-12-07 13:00:00" in schedule)
        assertTrue("--timer-property=Persistent=true" in schedule)
        assertEquals(listOf("/home/u/.local/share/benchyard/current/bin/DellServerTools", TaskSchedulerWake.WAKE_ARG), schedule.takeLast(2))
        runs.clear()
        w.set(null)
        assertEquals(1, runs.size, "no reminder left: the timer is only stopped")
    }
}
