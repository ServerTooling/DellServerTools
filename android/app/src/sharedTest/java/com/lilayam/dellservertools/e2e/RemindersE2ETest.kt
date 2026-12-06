package com.lilayam.dellservertools.e2e

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.core.MemoryTextStore
import com.lilayam.dellservertools.core.reminders.AlarmBackend
import com.lilayam.dellservertools.core.reminders.ReminderBook
import com.lilayam.dellservertools.core.reminders.ReminderScheduler
import com.lilayam.dellservertools.reminders.ReminderNotifier
import com.lilayam.dellservertools.reminders.ReminderService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The Reminders screen on the phone: create, list, edit, mark done, reopen and delete, and the permission notices. */
@RunWith(AndroidJUnit4::class)
class RemindersE2ETest : E2ETest() {
    private class FakeBackend : AlarmBackend {
        val alarms = linkedMapOf<String, Long>()
        @Volatile var exact = true
        override fun canScheduleExact() = exact
        override fun schedule(id: String, atMillis: Long, exact: Boolean) { alarms[id] = atMillis }
        override fun cancel(id: String) { alarms.remove(id) }
    }

    private val backend = FakeBackend()
    private var now = 1_796_644_800_000L // 2026-12-07 12:00 UTC
    private var notificationsOn = true
    private lateinit var service: ReminderService
    private var ids = 0

    @Before
    fun install() {
        val clock = { now }
        val book = ReminderBook(MemoryTextStore(), clock) { "r${++ids}" }
        val utc = { java.time.ZoneId.of("UTC") }
        val notifier = object : ReminderNotifier(context, utc) {
            override fun allowed() = notificationsOn
        }
        service = ReminderService(book, ReminderScheduler(book, backend, clock), notifier, clock, utc)
        ReminderService.install(service)
    }

    @After
    fun uninstall() = ReminderService.install(null)

    private fun has(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    private fun press(tag: String) {
        waitUntil { has(tag) }
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun openReminders() {
        launch()
        waitUntil { has("open-reminders") }
        compose.onNodeWithTag("open-reminders").performClick()
        waitUntil { has("reminders-list") }
    }

    private fun add(title: String, note: String = "", quick: Int = 0) {
        press("reminder-add")
        waitUntil { has("reminder-field-title") }
        type("reminder-field-title", title)
        if (note.isNotEmpty()) type("reminder-field-note", note)
        press("reminder-quick-$quick")
        press("reminder-save")
        waitUntil { !has("reminder-save") }
    }

    @Test
    fun createListEditMarkDoneReopenAndDelete() {
        openReminders()
        waitUntil { has("reminders-empty") }

        add("Call the plumber", "about the tap")
        waitUntil { has("reminder-row-r1") }
        assertEquals(mapOf("r1" to now + 3_600_000L), backend.alarms)
        compose.onNodeWithTag("reminder-when-r1").assertTextContains("Today 13:00", substring = true)

        // Edit the title and move it to tomorrow morning (quick pick 2 while "This evening" is offered).
        press("reminder-edit-r1")
        waitUntil { has("reminder-field-title") }
        type("reminder-field-title", "Call the boiler guy", replace = true)
        press("reminder-quick-2")
        press("reminder-save")
        waitUntil { !has("reminder-save") }
        compose.onNodeWithTag("reminder-when-r1").assertTextContains("Tomorrow 09:00", substring = true)
        assertEquals("Call the boiler guy", service.book.get("r1")!!.title)
        assertEquals(mapOf("r1" to now + 21 * 3_600_000L), backend.alarms)

        // Done: it leaves the upcoming list and its alarm goes; Reopen brings it back.
        press("reminder-done-r1")
        waitUntil { has("reminder-undone-r1") }
        assertTrue(backend.alarms.isEmpty())
        press("reminder-undone-r1")
        waitUntil { has("reminder-done-r1") }
        assertEquals(1, backend.alarms.size)

        press("reminder-delete-r1")
        waitUntil { has("reminders-empty") }
        assertTrue(backend.alarms.isEmpty())
    }

    @Test
    fun aBadDateAndAPastTimeAreExplainedAndNothingIsSaved() {
        openReminders()
        press("reminder-add")
        waitUntil { has("reminder-field-title") }
        type("reminder-field-title", "x")
        type("reminder-field-date", "tomorrow", replace = true)
        press("reminder-save")
        waitUntil { has("reminder-form-error") }
        compose.onNodeWithTag("reminder-form-error").assertTextContains("yyyy-MM-dd", substring = true)
        type("reminder-field-date", "2020-01-01", replace = true)
        press("reminder-save")
        compose.onNodeWithTag("reminder-form-error").assertTextContains("future", substring = true)
        assertTrue(service.book.all().isEmpty())
        press("reminder-cancel")
    }

    @Test
    fun aDueReminderShowsUnderDueAndNoticesExplainDeniedNotificationsAndInexactAlarms() {
        notificationsOn = false
        backend.exact = false
        val r = service.add("Pay rent", "", now + 3_600_000L)
        now += 2 * 3_600_000L
        service.fire(r.id)
        openReminders()
        waitUntil { has("reminder-row-${r.id}") }
        assertTrue(has("reminders-notifications-banner"))
        assertTrue(has("reminders-exact-banner"))
        compose.onNodeWithTag("reminder-when-${r.id}").assertTextContains("Today 13:00", substring = true)
        assertTrue(has("reminder-done-${r.id}"))
        press("reminder-done-${r.id}")
        waitUntil { has("reminder-undone-${r.id}") }
    }

    @Test
    fun noNoticesWhenEverythingIsAllowed() {
        openReminders()
        waitUntil { has("reminders-empty") }
        assertFalse(has("reminders-notifications-banner"))
        assertFalse(has("reminders-exact-banner"))
        compose.onNodeWithContentDescription("Back").performClick()
        waitUntil { has("open-reminders") }
    }
}
