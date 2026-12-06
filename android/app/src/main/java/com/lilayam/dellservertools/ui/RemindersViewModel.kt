package com.lilayam.dellservertools.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.lilayam.dellservertools.core.reminders.Reminder
import com.lilayam.dellservertools.core.reminders.ReminderException
import com.lilayam.dellservertools.reminders.ReminderService
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class RemindersUiState(
    val reminders: List<Reminder> = emptyList(),
    /** The time the statuses were worked out at; the screen refreshes it every minute. */
    val now: Long = 0,
    /** Alarms are exact; false means they can come a few minutes late. */
    val exactAlarms: Boolean = true,
    /** Notifications can be shown; false means a reminder only shows in this list. */
    val notificationsAllowed: Boolean = true,
    /** The add/edit form: null = closed, else the reminder being edited (id null = a new one). */
    val form: ReminderForm? = null,
    val error: String? = null,
)

data class ReminderForm(val id: String?, val title: String, val note: String, val date: String, val time: String)

/** The phone's reminders (all on the device): list, add, edit, delete, mark done. */
class RemindersViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(RemindersUiState())
    val state: StateFlow<RemindersUiState> = _state.asStateFlow()

    /** Tests swap it (an in-memory book, a fixed clock and zone). */
    var service: ReminderService = ReminderService.get(app)

    fun zoneId(): ZoneId = service.zone()

    fun now(): Long = service.clock()

    /** Re-reads the list and the system's permissions (the user may have changed them in settings). */
    fun refresh() = _state.update {
        it.copy(
            reminders = service.book.all(), now = now(), exactAlarms = service.scheduler.exact(),
            notificationsAllowed = service.notifier.allowed(),
        )
    }

    fun openForm(r: Reminder?, date: String, time: String) = _state.update {
        it.copy(form = ReminderForm(r?.id, r?.title.orEmpty(), r?.note.orEmpty(), date, time), error = null)
    }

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
            if (f.id == null) service.add(f.title, f.note, dueAt) else service.edit(f.id, f.title, f.note, dueAt)
            _state.update { it.copy(form = null, error = null) }
            refresh()
        } catch (e: ReminderException) {
            _state.update { it.copy(error = e.message) }
        }
    }

    fun delete(id: String) {
        service.delete(id)
        refresh()
    }

    fun markDone(id: String) {
        service.markDone(id)
        refresh()
    }

    fun markUndone(id: String) {
        service.markUndone(id)
        refresh()
    }
}
