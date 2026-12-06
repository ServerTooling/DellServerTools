package com.lilayam.dellservertools.ui

import android.Manifest
import android.app.AlarmManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.lilayam.dellservertools.core.reminders.Reminder
import com.lilayam.dellservertools.core.reminders.ReminderStatus
import com.lilayam.dellservertools.core.reminders.ReminderTimes
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.BlueprintFonts
import com.lilayam.dellservertools.ui.theme.BlueprintText
import com.lilayam.dellservertools.ui.theme.Button
import com.lilayam.dellservertools.ui.theme.Card
import com.lilayam.dellservertools.ui.theme.OutlinedButton
import com.lilayam.dellservertools.ui.theme.ScreenHeader
import com.lilayam.dellservertools.ui.theme.SectionLabel
import kotlinx.coroutines.delay

/** Reminders stored on this phone, with alarms that work offline and survive a reboot. */
@Composable
fun RemindersScreen(vms: AppViewModels) {
    val vm: RemindersViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { vm.refresh() }

    // The list, the clock and the system's switches are re-read every half minute, so a reminder moves to "Due" on
    // its own and a switch flipped in settings shows when the user comes back.
    LaunchedEffect(Unit) {
        while (true) {
            vm.refresh()
            delay(30_000)
        }
    }

    Column(Modifier.fillMaxSize()) {
        ScreenHeader(title = "Reminders", eyebrow = "On this phone", onBack = { vms.servers.back() }) {
            IconButton(onClick = { openForm(vm, null) }, modifier = Modifier.testTag("reminder-add")) { Icon(Icons.Filled.Add, "Add a reminder") }
        }
        LazyColumn(
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize().testTag("reminders-list"),
        ) {
            if (!state.notificationsAllowed) item(key = "reminders/notifications") {
                Card(Modifier.fillMaxWidth().testTag("reminders-notifications-banner")) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Notifications are off, so a reminder can't alert you. It will still show here when it is due.", style = BlueprintText.meta)
                        Button(onClick = {
                            if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                            else context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }, modifier = Modifier.testTag("reminders-allow-notifications")) { Text("Allow notifications") }
                    }
                }
            }
            if (!state.exactAlarms) item(key = "reminders/exact") {
                Card(Modifier.fillMaxWidth().testTag("reminders-exact-banner")) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Exact alarms are not allowed, so reminders may arrive a few minutes late.", style = BlueprintText.meta)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            OutlinedButton(onClick = {
                                context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }, modifier = Modifier.testTag("reminders-allow-exact")) { Text("Allow exact alarms") }
                        }
                    }
                }
            }
            if (state.reminders.isEmpty()) item(key = "reminders/empty") {
                Text("No reminders yet. Tap + to add one.", style = BlueprintText.meta, modifier = Modifier.testTag("reminders-empty"))
            }
            val due = state.reminders.filter { it.status(state.now) == ReminderStatus.DUE }
            val upcoming = state.reminders.filter { it.status(state.now) == ReminderStatus.UPCOMING }
            val done = state.reminders.filter { it.status(state.now) == ReminderStatus.DONE }
            section("due", "Due", due, state, vm)
            section("upcoming", "Upcoming", upcoming, state, vm)
            section("done", "Done", done, state, vm)
        }
    }
    state.form?.let { ReminderFormDialog(it, state, vm) }
}

private fun openForm(vm: RemindersViewModel, r: Reminder?) {
    val zone = vm.zoneId()
    val at = r?.dueAt ?: (vm.now() + 3_600_000L)
    vm.openForm(r, ReminderTimes.dateText(at, zone), ReminderTimes.timeText(at, zone))
}

private fun androidx.compose.foundation.lazy.LazyListScope.section(
    key: String, label: String, list: List<Reminder>, state: RemindersUiState, vm: RemindersViewModel,
) {
    if (list.isEmpty()) return
    item(key = "reminders/$key-label") { SectionLabel("$label [${list.size}]") }
    items(list, key = { "reminders/$key/${it.id}" }) { r -> ReminderRow(r, state, vm) }
}

@Composable
private fun ReminderRow(r: Reminder, state: RemindersUiState, vm: RemindersViewModel) {
    val zone = vm.zoneId()
    Card(Modifier.fillMaxWidth().testTag("reminder-row-${r.id}")) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(r.title, style = BlueprintText.name)
            Text(ReminderTimes.describe(r.dueAt, state.now, zone), style = BlueprintText.meta, modifier = Modifier.testTag("reminder-when-${r.id}"))
            if (r.note.isNotBlank()) Text(r.note, fontFamily = BlueprintFonts.mono, fontSize = 12.sp, color = Blueprint.colors.muted)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                if (r.done) {
                    OutlinedButton(onClick = { vm.markUndone(r.id) }, modifier = Modifier.testTag("reminder-undone-${r.id}")) { Text("Reopen") }
                } else {
                    Button(onClick = { vm.markDone(r.id) }, modifier = Modifier.testTag("reminder-done-${r.id}")) { Text("Done") }
                }
                OutlinedButton(onClick = { openForm(vm, r) }, modifier = Modifier.testTag("reminder-edit-${r.id}")) { Text("Edit") }
                OutlinedButton(onClick = { vm.delete(r.id) }, modifier = Modifier.testTag("reminder-delete-${r.id}")) { Text("Delete") }
            }
        }
    }
}

@Composable
private fun ReminderFormDialog(form: ReminderForm, state: RemindersUiState, vm: RemindersViewModel) {
    val zone = vm.zoneId()
    val picks = remember(form.id, state.now) { ReminderTimes.quickPicks(vm.now(), zone) }
    AlertDialog(
        onDismissRequest = { vm.closeForm() },
        title = { Text(if (form.id == null) "New reminder" else "Edit reminder") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(form.title, { vm.edit(form.copy(title = it)) }, label = { Text("What") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("reminder-field-title"))
                OutlinedTextField(form.note, { vm.edit(form.copy(note = it)) }, label = { Text("Note (optional)") },
                    modifier = Modifier.fillMaxWidth().testTag("reminder-field-note"))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(form.date, { vm.edit(form.copy(date = it)) }, label = { Text("Date (yyyy-MM-dd)") }, singleLine = true,
                        modifier = Modifier.weight(1f).testTag("reminder-field-date"))
                    OutlinedTextField(form.time, { vm.edit(form.copy(time = it)) }, label = { Text("Time (HH:mm)") }, singleLine = true,
                        modifier = Modifier.weight(1f).testTag("reminder-field-time"))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    picks.forEachIndexed { i, (label, at) ->
                        AssistChip(
                            onClick = { vm.edit(form.copy(date = ReminderTimes.dateText(at, zone), time = ReminderTimes.timeText(at, zone))) },
                            label = { Text(label, fontSize = 11.sp) }, modifier = Modifier.testTag("reminder-quick-$i"),
                        )
                    }
                }
                state.error?.let { Text(it, color = Blueprint.colors.badText, modifier = Modifier.testTag("reminder-form-error")) }
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.save(ReminderTimes.parse(form.date, form.time, zone)) }, modifier = Modifier.testTag("reminder-save")) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = { vm.closeForm() }, modifier = Modifier.testTag("reminder-cancel")) { Text("Cancel") } },
    )
}
