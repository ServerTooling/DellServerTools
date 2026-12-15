package com.lilayam.dellservertools.desktop.reminders

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.reminders.Reminder
import com.lilayam.dellservertools.core.reminders.ReminderStatus
import com.lilayam.dellservertools.core.reminders.ReminderTimes

/** Reminders stored on this computer; the tray announces them while the app runs (the Android RemindersScreen). */
@Composable
fun RemindersScreen(controller: ReminderController, onBack: () -> Unit) {
    val state by controller.state.collectAsState()
    // Re-read on entry; while the app runs the controller's own tick keeps the list and the clock current (a loop with
    // delay() here would never let Compose's UI tests go idle).
    LaunchedEffect(controller) { controller.refresh() }
    val zone = controller.zone()
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onBack, modifier = Modifier.testTag("back")) { Text("Back") }
            Column(Modifier.weight(1f)) {
                Text("Reminders", style = MaterialTheme.typography.headlineSmall)
                Text("On this computer", style = MaterialTheme.typography.labelMedium)
            }
            Button(onClick = { openForm(controller, null) }, modifier = Modifier.testTag("reminder-add")) { Text("Add") }
        }
        LazyColumn(
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize().testTag("reminders-list"),
        ) {
            if (state.missed.isNotEmpty()) item(key = "reminders/missed") {
                Card(Modifier.fillMaxWidth().testTag("reminders-missed-banner")) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("MISSED WHILE THE APP WAS CLOSED [${state.missed.size}]", style = MaterialTheme.typography.labelLarge)
                        Text("These came due while the app was not running, so no notification could appear at the time:", fontSize = 12.sp)
                        state.missed.forEach { Text("${it.title} (${ReminderTimes.describe(it.dueAt, state.now, zone)})", fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
                        OutlinedButton(onClick = controller::dismissMissed, modifier = Modifier.testTag("reminders-dismiss-missed")) { Text("Dismiss") }
                    }
                }
            }
            item(key = "reminders/info") {
                Text(if (controller.wakesWhenClosed) {
                    "Reminders alert from the system tray. When the app is closed, Windows starts it at the reminder's time " +
                        "(a Task Scheduler task for you, no admin rights). If the computer was off, you see them here next time."
                } else {
                    "Reminders alert from the system tray while this app is running. Close it and they wait; you see them here next time."
                },
                    fontSize = 12.sp, modifier = Modifier.testTag("reminders-info"))
            }
            if (state.reminders.isEmpty()) item(key = "reminders/empty") { Text("No reminders yet. Press Add.", modifier = Modifier.testTag("reminders-empty")) }
            section("due", "DUE", state.reminders.filter { it.status(state.now) == ReminderStatus.DUE }, state, controller)
            section("upcoming", "UPCOMING", state.reminders.filter { it.status(state.now) == ReminderStatus.UPCOMING }, state, controller)
            section("done", "DONE", state.reminders.filter { it.status(state.now) == ReminderStatus.DONE }, state, controller)
        }
    }
    state.form?.let { FormDialog(it, state, controller) }
}

private fun openForm(controller: ReminderController, r: Reminder?) {
    val at = r?.dueAt ?: (controller.clock() + 3_600_000L)
    controller.openForm(r, ReminderTimes.dateText(at, controller.zone()), ReminderTimes.timeText(at, controller.zone()))
}

private fun androidx.compose.foundation.lazy.LazyListScope.section(
    key: String, label: String, list: List<Reminder>, state: RemindersUiState, controller: ReminderController,
) {
    if (list.isEmpty()) return
    item(key = "reminders/$key-label") { Text("$label [${list.size}]", style = MaterialTheme.typography.labelLarge) }
    items(list, key = { "reminders/$key/${it.id}" }) { r -> ReminderCard(r, state, controller) }
}

@Composable
private fun ReminderCard(r: Reminder, state: RemindersUiState, controller: ReminderController) {
    Card(Modifier.fillMaxWidth().testTag("reminder-row-${r.id}")) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(r.title, style = MaterialTheme.typography.titleMedium)
            Text(ReminderTimes.describe(r.dueAt, state.now, controller.zone()) + if (r.missed) " · missed while closed" else "",
                style = MaterialTheme.typography.labelMedium, modifier = Modifier.testTag("reminder-when-${r.id}"))
            if (r.note.isNotBlank()) Text(r.note, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                if (r.done) OutlinedButton(onClick = { controller.markUndone(r.id) }, modifier = Modifier.testTag("reminder-undone-${r.id}")) { Text("Reopen") }
                else Button(onClick = { controller.markDone(r.id) }, modifier = Modifier.testTag("reminder-done-${r.id}")) { Text("Done") }
                OutlinedButton(onClick = { openForm(controller, r) }, modifier = Modifier.testTag("reminder-edit-${r.id}")) { Text("Edit") }
                OutlinedButton(onClick = { controller.delete(r.id) }, modifier = Modifier.testTag("reminder-delete-${r.id}")) { Text("Delete") }
            }
        }
    }
}

@Composable
private fun FormDialog(form: ReminderForm, state: RemindersUiState, controller: ReminderController) {
    val zone = controller.zone()
    val picks = remember(form.id, state.now) { ReminderTimes.quickPicks(controller.clock(), zone) }
    AlertDialog(
        onDismissRequest = controller::closeForm,
        title = { Text(if (form.id == null) "New reminder" else "Edit reminder") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(form.title, { controller.edit(form.copy(title = it)) }, label = { Text("What") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("reminder-field-title"))
                OutlinedTextField(form.note, { controller.edit(form.copy(note = it)) }, label = { Text("Note (optional)") },
                    modifier = Modifier.fillMaxWidth().testTag("reminder-field-note"))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(form.date, { controller.edit(form.copy(date = it)) }, label = { Text("Date (yyyy-MM-dd)") }, singleLine = true,
                        modifier = Modifier.weight(1f).testTag("reminder-field-date"))
                    OutlinedTextField(form.time, { controller.edit(form.copy(time = it)) }, label = { Text("Time (HH:mm)") }, singleLine = true,
                        modifier = Modifier.weight(1f).testTag("reminder-field-time"))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    picks.forEachIndexed { i, (label, at) ->
                        AssistChip(
                            onClick = { controller.edit(form.copy(date = ReminderTimes.dateText(at, zone), time = ReminderTimes.timeText(at, zone))) },
                            label = { Text(label, fontSize = 11.sp) }, modifier = Modifier.testTag("reminder-quick-$i"),
                        )
                    }
                }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("reminder-form-error")) }
            }
        },
        confirmButton = {
            TextButton(onClick = { controller.save(ReminderTimes.parse(form.date, form.time, zone)) }, modifier = Modifier.testTag("reminder-save")) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = controller::closeForm, modifier = Modifier.testTag("reminder-cancel")) { Text("Cancel") } },
    )
}
