package com.lilayam.dellservertools.desktop.reminders

import com.lilayam.dellservertools.core.TextStore
import com.lilayam.dellservertools.core.reminders.Reminder
import com.lilayam.dellservertools.core.reminders.ReminderBook
import com.lilayam.dellservertools.core.reminders.ReminderException
import com.lilayam.dellservertools.desktop.claude.DesktopAlert
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class ReminderForm(val id: String?, val title: String, val note: String, val date: String, val time: String)

data class RemindersUiState(
    val reminders: List<Reminder> = emptyList(),
    val now: Long = 0,
    /** Reminders that came due while the app was closed, shown until the user dismisses the notice. */
    val missed: List<Reminder> = emptyList(),
    val form: ReminderForm? = null,
    val error: String? = null,
)

/**
 * The computer's reminders (stored on it, working offline). The tray announces one when its time comes while the app
 * runs ([start]). While it is closed, [wake] (Task Scheduler) starts it at the next reminder's time, as Android's alarms
 * do; ones that still came due unseen (the computer was off) are announced once at the next start, and the Reminders
 * screen says so ([RemindersUiState.missed]) until dismissed. The clock and zone are injected for tests.
 */
class ReminderController(
    private val book: ReminderBook,
    val clock: () -> Long = System::currentTimeMillis,
    val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val wake: ReminderWake? = null,
) {
    /** The wake-up last handed to [wake], so an unchanged next reminder doesn't run PowerShell again. */
    private var wakeAt: Long? = Long.MIN_VALUE
    private val wakeLock = Any()

    /** True when a closed app is started for reminders (Windows' Task Scheduler); the screen says which applies. */
    val wakesWhenClosed: Boolean get() = wake != null
    private val _state = MutableStateFlow(RemindersUiState())
    val state: StateFlow<RemindersUiState> = _state.asStateFlow()
    private var job: Job? = null

    constructor(
        store: TextStore,
        clock: () -> Long = System::currentTimeMillis,
        zone: () -> ZoneId = { ZoneId.systemDefault() },
        wake: ReminderWake? = null,
    ) : this(ReminderBook(store, clock), clock, zone, wake)

    fun refresh() {
        _state.update { it.copy(reminders = book.all(), now = clock(), missed = book.missed()) }
        syncWake()
    }

    /** Moves the Task Scheduler wake-up to the next pending reminder (or removes it), off the caller's thread. */
    private fun syncWake() {
        val w = wake ?: return
        val now = clock()
        val next = book.pending().filter { it.dueAt > now }.minOfOrNull { it.dueAt }
        synchronized(wakeLock) {
            if (next == wakeAt) return
            wakeAt = next
        }
        Thread { synchronized(wakeLock) { if (wakeAt == next) w.set(next) } }.apply { isDaemon = true }.start()
    }

    /**
     * Announces everything that came due since the app last ran, as one "missed" notice, then keeps announcing each
     * reminder when its time comes. [notify] shows a tray notification.
     */
    fun start(scope: CoroutineScope, notify: (DesktopAlert) -> Unit, periodMs: Long = 15_000, woken: Boolean = false) {
        job?.cancel()
        catchUp(if (woken) WOKEN_GRACE_MS else 0, notify)
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(periodMs)
                tick(notify)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /**
     * At start: the pending reminders already due are marked missed and announced together. Started by Task Scheduler
     * for a reminder ([graceMs] > 0), the ones that came due just now are announced as on time instead.
     */
    fun catchUp(notify: (DesktopAlert) -> Unit) = catchUp(0, notify)

    fun catchUp(graceMs: Long, notify: (DesktopAlert) -> Unit) {
        val now = clock()
        val (onTime, overdue) = book.due().partition { graceMs > 0 && now - it.dueAt <= graceMs }
        onTime.forEach { d -> book.markFired(d.id)?.let { r -> notify(DesktopAlert(DesktopAlert.Kind.REMINDER, r.title, r.note, "")) } }
        val late = overdue.mapNotNull { book.markFired(it.id, missed = true) }
        if (late.isNotEmpty()) {
            val text = late.joinToString("\n") { it.title }
            notify(DesktopAlert(DesktopAlert.Kind.REMINDER,
                if (late.size == 1) "Missed reminder: ${late[0].title}" else "${late.size} reminders came due while the app was closed",
                text, ""))
        }
        refresh()
    }

    /** One look at the clock: each reminder whose time has come is announced once. */
    fun tick(notify: (DesktopAlert) -> Unit) {
        book.due().forEach { d ->
            book.markFired(d.id)?.let { r -> notify(DesktopAlert(DesktopAlert.Kind.REMINDER, r.title, r.note, "")) }
        }
        refresh()
    }

    fun openForm(r: Reminder?, date: String, time: String) =
        _state.update { it.copy(form = ReminderForm(r?.id, r?.title.orEmpty(), r?.note.orEmpty(), date, time), error = null) }

    fun edit(form: ReminderForm) = _state.update { it.copy(form = form, error = null) }

    fun closeForm() = _state.update { it.copy(form = null, error = null) }

    /** Saves the open form; [dueAt] null means its date or time could not be read. */
    fun save(dueAt: Long?) {
        val f = _state.value.form ?: return
        if (dueAt == null) {
            _state.update { it.copy(error = "Enter the date as yyyy-MM-dd and the time as HH:mm, for example 2026-12-24 and 09:30.") }
            return
        }
        try {
            if (f.id == null) book.add(f.title, f.note, dueAt) else book.edit(f.id, f.title, f.note, dueAt)
            _state.update { it.copy(form = null, error = null) }
            refresh()
        } catch (e: ReminderException) {
            _state.update { it.copy(error = e.message) }
        }
    }

    fun delete(id: String) { book.delete(id); refresh() }

    fun markDone(id: String) { book.markDone(id); refresh() }

    fun markUndone(id: String) { book.markUndone(id); refresh() }

    fun dismissMissed() { book.acknowledgeMissed(); refresh() }

    companion object {
        /** How late Windows may start the app for a reminder and still have it count as on time (start-up, sleep). */
        const val WOKEN_GRACE_MS = 10 * 60_000L
    }
}
