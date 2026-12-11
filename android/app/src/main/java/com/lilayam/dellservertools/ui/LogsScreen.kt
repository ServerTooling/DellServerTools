package com.lilayam.dellservertools.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.BlueprintText
import com.lilayam.dellservertools.ui.theme.Button
import com.lilayam.dellservertools.ui.theme.Card
import com.lilayam.dellservertools.ui.theme.OutlinedButton
import com.lilayam.dellservertools.ui.theme.ScreenHeader
import com.lilayam.dellservertools.ui.theme.SectionLabel
import com.lilayam.dellservertools.ui.theme.StatusBadge
import com.lilayam.dellservertools.ui.theme.Tone

/** Grafana Loki for the app's own log and the Linux PCs' agents, set up once here. */
@Composable
fun LogsScreen(vms: AppViewModels) {
    val vm: LogsViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    var url by rememberSaveable { mutableStateOf(state.url) }
    var user by rememberSaveable { mutableStateOf(state.user) }
    var token by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(state.message) {
        state.message?.let {
            vms.servers.showMessage(it)
            vm.clearMessage()
        }
    }

    Column(Modifier.fillMaxSize()) {
        ScreenHeader(title = "Logs", eyebrow = "Grafana Loki", onBack = { vms.servers.back() }) {
            IconButton(onClick = { vm.refreshPcs() }, modifier = Modifier.testTag("logs-refresh")) { Icon(Icons.Filled.Refresh, "Refresh") }
        }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("logs-busy"))
        LazyColumn(
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize().testTag("logs-list"),
        ) {
            item(key = "status") {
                Card(Modifier.fillMaxWidth().testTag("logs-status")) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("This phone", style = BlueprintText.name, modifier = Modifier.weight(1f))
                            StatusBadge(
                                when {
                                    !state.configured -> "OFF"
                                    state.lastError != null -> "ERROR"
                                    else -> "SENDING"
                                },
                                when {
                                    !state.configured -> Tone.NEUTRAL
                                    state.lastError != null -> Tone.BAD
                                    else -> Tone.OK
                                },
                                Modifier.testTag("logs-phone-badge"),
                            )
                        }
                        Text(
                            "Errors you see, crashes and what background checks did, sent as " +
                                "{service=\"dellservertools-app\"}. Never passwords, tokens or logins.",
                            style = BlueprintText.meta,
                        )
                        Text(
                            buildString {
                                append("${state.waiting} waiting")
                                if (state.lastOk > 0) append(" · last sent ${LogsTime.format(state.lastOk)}")
                            },
                            style = BlueprintText.meta, modifier = Modifier.testTag("logs-phone-status"),
                        )
                        state.lastError?.let {
                            Text(it, color = Blueprint.colors.badText, style = BlueprintText.meta, modifier = Modifier.testTag("logs-phone-error"))
                        }
                        if (state.configured) {
                            OutlinedButton(onClick = { vm.sendNow() }, enabled = !state.busy, modifier = Modifier.testTag("logs-send-now")) {
                                Text("Send now")
                            }
                        }
                    }
                }
            }
            item(key = "form-label") { SectionLabel("Loki") }
            item(key = "form") {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = url, onValueChange = { url = it.trim() }, singleLine = true,
                            label = { Text("Loki URL") },
                            placeholder = { Text("https://logs-prod-000.grafana.net") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            modifier = Modifier.fillMaxWidth().testTag("logs-url"),
                        )
                        OutlinedTextField(
                            value = user, onValueChange = { user = it.trim() }, singleLine = true,
                            label = { Text("User") },
                            supportingText = { Text("Grafana Cloud's number for Loki; empty sends the token as a bearer token.") },
                            modifier = Modifier.fillMaxWidth().testTag("logs-user"),
                        )
                        OutlinedTextField(
                            value = token, onValueChange = { token = it.trim() }, singleLine = true,
                            label = { Text("Token") },
                            placeholder = { Text(if (state.tokenSet) "Saved; leave empty to keep" else "Not set") },
                            supportingText = { Text("A Grafana Cloud access policy token with logs:write. Kept encrypted on this phone.") },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth().testTag("logs-token"),
                        )
                        state.formError?.let {
                            Text(it, color = Blueprint.colors.badText, style = BlueprintText.meta, modifier = Modifier.testTag("logs-form-error"))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { vm.save(url, user, token); token = "" },
                                enabled = !state.busy && url.isNotBlank(),
                                modifier = Modifier.testTag("logs-save"),
                            ) { Text("Save and send") }
                            if (state.configured) {
                                OutlinedButton(onClick = { vm.turnOff() }, enabled = !state.busy, modifier = Modifier.testTag("logs-off")) {
                                    Text("Turn off")
                                }
                            }
                        }
                        Text(
                            "Saving also sets up every Linux PC below. A GitHub runner manager has its own Logs section in " +
                                "its settings, with a button that copies these.",
                            style = BlueprintText.meta,
                        )
                    }
                }
            }
            if (state.pcs.isNotEmpty()) {
                item(key = "pcs-label") { SectionLabel("Linux PCs [${state.pcs.size}]") }
                items(state.pcs, key = { "pc/${it.profileId}" }) { pc ->
                    Card(Modifier.fillMaxWidth().testTag("logs-pc-${pc.profileId}")) {
                        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(pc.name, style = BlueprintText.name)
                                Text(pc.status, style = BlueprintText.meta, modifier = Modifier.testTag("logs-pc-status-${pc.profileId}"))
                            }
                            StatusBadge(
                                when (pc.ok) { true -> "ON"; false -> "CHECK"; null -> "OFF" },
                                when (pc.ok) { true -> Tone.OK; false -> Tone.WARN; null -> Tone.NEUTRAL },
                            )
                        }
                    }
                }
            }
        }
    }
}
