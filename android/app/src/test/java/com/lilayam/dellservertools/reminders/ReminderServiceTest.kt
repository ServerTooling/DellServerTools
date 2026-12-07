package com.lilayam.dellservertools.reminders

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.core.MemoryTextStore
import com.lilayam.dellservertools.core.reminders.ReminderBook
import com.lilayam.dellservertools.core.reminders.ReminderScheduler
import com.lilayam.dellservertools.core.reminders.ReminderStatus
import java.time.ZoneId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * Reminders on Android (Robolectric): alarms are set per reminder, exact when allowed and inexact when not, they come
 * back after a reboot and an app update, a firing alarm notifies once, and a denied notification permission is survived.
 */
@RunWith(AndroidJUnit4::class)
class ReminderServiceTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val nm = app.getSystemService(NotificationManager::class.java)
    private val store = MemoryTextStore()
    private val hour = 3_600_000L
    private var now = 1_796_644_800_000L
    private var n = 0

    private fun newService(): ReminderService {
        val clock = { now }
        val book = ReminderBook(store, clock) { "r${++n}" }
        val s = ReminderService(book, ReminderScheduler(book, AndroidAlarmBackend(app), clock),
            ReminderNotifier(app) { ZoneId.of("UTC") }, clock)
        ReminderService.install(s)
        return s
    }

    private lateinit var service: ReminderService

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        service = newService()
    }

    @After
    fun tearDown() = ReminderService.install(null)

    private fun scheduled() = shadowOf(alarms).scheduledAlarms
    private fun posted() = shadowOf(nm).allNotifications
    private fun broadcast(action: String, id: String? = null) =
        ReminderReceiver().onReceive(app, Intent(action).apply { id?.let { putExtra(ReminderReceiver.EXTRA_ID, it) } })

    @Test
    fun `adding sets an alarm at the time, deleting and finishing remove it`() {
        val r = service.add("Call", "", now + hour)
        assertEquals(1, scheduled().size)
        assertEquals(now + hour, scheduled().single().triggerAtTime)
        assertTrue(scheduled().single().allowWhileIdle)

        service.edit(r.id, "Call", "", now + 2 * hour)
        assertEquals(listOf(now + 2 * hour), scheduled().map { it.triggerAtTime })

        service.markDone(r.id)
        assertTrue(scheduled().isEmpty())
        service.markUndone(r.id)
        assertTrue("a done reminder reopened before its time is upcoming again", scheduled().size == 1)
        service.delete(r.id)
        assertTrue(scheduled().isEmpty())
    }

    @Test
    fun `an alarm notifies once with the title and a Done action, and the reminder stays open in the list`() {
        val r = service.add("Call the plumber", "about the tap", now + hour)
        now += hour
        broadcast(ReminderReceiver.ACTION_FIRE, r.id)
        broadcast(ReminderReceiver.ACTION_FIRE, r.id)
        val n = posted().single()
        assertEquals(ReminderNotifier.CHANNEL, n.channelId)
        assertEquals("Call the plumber", n.extras.getCharSequence("android.title").toString())
        assertEquals(1, n.actions.size)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, nm.getNotificationChannel(ReminderNotifier.CHANNEL).importance)
        assertEquals(ReminderStatus.DUE, service.book.get(r.id)!!.status(now))

        // The Done button.
        broadcast(ReminderReceiver.ACTION_DONE, r.id)
        assertTrue(posted().isEmpty())
        assertTrue(service.book.get(r.id)!!.done)
    }

    @Test
    fun `a reminder that fires late says so`() {
        val r = service.add("Pay rent", "", now + hour)
        now += hour + 2 * hour
        broadcast(ReminderReceiver.ACTION_FIRE, r.id)
        assertTrue(posted().single().extras.getCharSequence("android.text").toString().startsWith("Was due Today"))
    }

    @Test
    fun `after a reboot alarms are set again and what came due meanwhile is announced`() {
        service.add("later", "", now + 5 * hour)
        service.add("missed", "", now + hour)
        // The reboot: AlarmManager forgets everything, the stored list stays, the phone comes back later.
        shadowOf(alarms).scheduledAlarms.toList().forEach { alarms.cancel(it.operation!!) }
        now += 2 * hour
        service = newService()
        broadcast(Intent.ACTION_BOOT_COMPLETED)

        assertEquals(listOf(now + 3 * hour), scheduled().map { it.triggerAtTime })
        assertEquals("missed", posted().single().extras.getCharSequence("android.title").toString())
        // A second boot broadcast announces nothing twice.
        broadcast(Intent.ACTION_BOOT_COMPLETED)
        assertEquals(1, posted().size)
    }

    @Test
    fun `an app update and a clock change set the alarms again too`() {
        service.add("x", "", now + hour)
        for (action in listOf(Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)) {
            shadowOf(alarms).scheduledAlarms.toList().forEach { alarms.cancel(it.operation!!) }
            broadcast(action)
            assertEquals(action, 1, scheduled().size)
        }
    }

    @Test
    fun `without exact alarms an alarm is still scheduled, inexactly`() {
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertFalse(service.scheduler.exact())
        service.add("x", "", now + hour)
        assertEquals(1, scheduled().size)
        assertTrue(scheduled().single().allowWhileIdle)
        // Exact alarms allowed again: the receiver for that change schedules every alarm again.
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        broadcast(AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)
        assertTrue(service.scheduler.exact())
        assertEquals(1, scheduled().size)
    }

    @Test
    fun `a backend asked for an exact alarm that is not allowed falls back to an inexact one`() {
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(false)
        AndroidAlarmBackend(app).schedule("a", now + hour, exact = true)
        assertEquals(1, scheduled().size)
    }

    @Test
    fun `a denied notification permission still marks it due in the list and posts nothing`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val r = service.add("x", "", now + hour)
        now += hour
        broadcast(ReminderReceiver.ACTION_FIRE, r.id)
        assertTrue(posted().isEmpty())
        assertFalse(service.notifier.allowed())
        assertEquals(ReminderStatus.DUE, service.book.get(r.id)!!.status(now))
    }
}
