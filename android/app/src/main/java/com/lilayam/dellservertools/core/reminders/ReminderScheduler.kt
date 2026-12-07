package com.lilayam.dellservertools.core.reminders

/** What the platform offers for waking the app at a time (Android's AlarmManager). */
interface AlarmBackend {
    /** Whether an exact alarm is allowed right now (the user can switch it off in system settings). */
    fun canScheduleExact(): Boolean

    /** One alarm per reminder [id]: scheduling again replaces it. [exact] false asks for an inexact one. */
    fun schedule(id: String, atMillis: Long, exact: Boolean)

    fun cancel(id: String)
}

/**
 * Keeps one alarm per pending reminder. Exact when the system allows it, inexact otherwise (a few minutes late is
 * better than never). It never announces anything itself: [resync] returns the reminders already due (after a reboot,
 * an app update or a clock change) for the caller to announce now.
 */
class ReminderScheduler(
    private val book: ReminderBook,
    private val backend: AlarmBackend,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** True when alarms are scheduled exactly; the UI says so when they are not. */
    fun exact(): Boolean = backend.canScheduleExact()

    /** Sets, moves or removes the alarm of one reminder after it changed. */
    fun update(r: Reminder) {
        if (r.pending && r.dueAt > clock()) backend.schedule(r.id, r.dueAt, backend.canScheduleExact()) else backend.cancel(r.id)
    }

    fun remove(id: String) = backend.cancel(id)

    /**
     * Schedules every pending reminder again (alarms are lost on reboot and app update, and move with the clock) and
     * returns the pending ones whose time has already passed.
     */
    fun resync(): List<Reminder> {
        val now = clock()
        val exact = backend.canScheduleExact()
        val overdue = mutableListOf<Reminder>()
        for (r in book.all()) {
            when {
                !r.pending -> backend.cancel(r.id)
                r.dueAt <= now -> { backend.cancel(r.id); overdue += r }
                else -> backend.schedule(r.id, r.dueAt, exact)
            }
        }
        return overdue
    }
}
