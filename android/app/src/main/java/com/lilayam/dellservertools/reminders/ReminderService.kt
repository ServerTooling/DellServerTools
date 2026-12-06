package com.lilayam.dellservertools.reminders

import android.content.Context
import com.lilayam.dellservertools.core.JsonFileStore
import com.lilayam.dellservertools.core.reminders.AlarmBackend
import com.lilayam.dellservertools.core.reminders.Reminder
import com.lilayam.dellservertools.core.reminders.ReminderBook
import com.lilayam.dellservertools.core.reminders.ReminderScheduler
import java.io.File

/**
 * The reminders of this phone: the stored list ([ReminderBook]), its alarms ([ReminderScheduler]) and its notifications.
 * Everything is on the device, so reminders work offline. The screen, the alarm receiver and the boot receiver all go
 * through one process-wide instance so they never overwrite each other's changes.
 */
class ReminderService(
    val book: ReminderBook,
    val scheduler: ReminderScheduler,
    val notifier: ReminderNotifier,
    val clock: () -> Long = System::currentTimeMillis,
    /** The zone typed and shown times are in; injected so tests don't depend on the machine's. */
    val zone: () -> java.time.ZoneId = { java.time.ZoneId.systemDefault() },
) {
    fun add(title: String, note: String, dueAt: Long): Reminder = book.add(title, note, dueAt).also { scheduler.update(it) }

    fun edit(id: String, title: String, note: String, dueAt: Long): Reminder =
        book.edit(id, title, note, dueAt).also { scheduler.update(it); notifier.cancel(id) }

    fun delete(id: String) {
        book.delete(id)
        scheduler.remove(id)
        notifier.cancel(id)
    }

    fun markDone(id: String) {
        book.markDone(id)?.let { scheduler.update(it) }
        notifier.cancel(id)
    }

    fun markUndone(id: String) {
        book.markUndone(id)?.let { scheduler.update(it) }
    }

    /** Its alarm went off: announces it once, whatever calls this twice. */
    fun fire(id: String) {
        val r = book.markFired(id) ?: return
        notifier.post(r, late = clock() - r.dueAt > LATE_MS, now = clock())
    }

    /**
     * After a reboot, an app update, or a clock or time zone change: every alarm again, and what came due while the
     * phone could not alarm is announced now.
     */
    fun resync() {
        scheduler.resync().forEach { fire(it.id) }
    }

    companion object {
        /** An alarm this much after its time counts as late in the notification's text. */
        const val LATE_MS = 5 * 60_000L

        @Volatile
        private var instance: ReminderService? = null

        fun get(context: Context): ReminderService = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext, AndroidAlarmBackend(context.applicationContext)).also { instance = it }
        }

        fun create(context: Context, backend: AlarmBackend, clock: () -> Long = System::currentTimeMillis): ReminderService {
            val book = ReminderBook(JsonFileStore(File(context.filesDir, "reminders.json")), clock)
            return ReminderService(book, ReminderScheduler(book, backend, clock), ReminderNotifier(context), clock)
        }

        /** Tests install their own (an in-memory book, a fake clock). */
        fun install(service: ReminderService?) {
            instance = service
        }
    }
}
