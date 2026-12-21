package com.lilayam.dellservertools.desktop.logs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.rememberControllerScope

/** Grafana Loki for this app's own log and the Linux PCs' agents, set up once here (Android's LogsScreen). */
@Composable
fun LogsScreen(services: Services, onBack: () -> Unit) {
    val scope = rememberControllerScope()
    val controller = remember { LogsController(scope, services) }
    val state by controller.state.collectAsState()
    var url by remember { mutableStateOf(state.url) }
    var user by remember { mutableStateOf(state.user) }
    var token by remember { mutableStateOf("") }
    LaunchedEffect(controller) { controller.refreshPcs() }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onBack, modifier = Modifier.testTag("back")) { Text("Back") }
            Column(Modifier.weight(1f)) {
                Text("Logs", style = MaterialTheme.typography.headlineSmall)
                Text("Grafana Loki", style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(onClick = controller::refreshPcs, modifier = Modifier.testTag("logs-refresh")) { Text("Refresh") }
        }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("logs-busy"))
        state.message?.let {
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(it, modifier = Modifier.weight(1f).testTag("logs-message"))
                OutlinedButton(onClick = controller::clearMessage) { Text("OK") }
            }
        }
        LazyColumn(
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize().widthIn(max = 900.dp).testTag("logs-list"),
        ) {
            item(key = "status") {
                Card(Modifier.fillMaxWidth().testTag("logs-status")) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("This computer", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                            Badge(
                                when {
                                    !state.configured -> "OFF"
                                    state.lastError != null -> "ERROR"
                                    else -> "SENDING"
                                },
                                Modifier.testTag("logs-computer-badge"),
                            )
                        }
                        Text(
                            "Errors you see, crashes and what background checks did, sent as " +
                                "{service=\"dellservertools-app\"}. Never passwords, tokens or logins.",
                            fontSize = 12.sp,
                        )
                        Text(
                            buildString {
                                append("${state.waiting} waiting")
                                if (state.lastOk > 0) append(" - last sent ${LogsTime.format(state.lastOk)}")
                            },
                            fontSize = 12.sp, modifier = Modifier.testTag("logs-computer-status"),
                        )
                        state.lastError?.let {
                            Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.testTag("logs-computer-error"))
                        }
                        if (state.configured) {
                            OutlinedButton(onClick = { controller.sendNow() }, enabled = !state.busy, modifier = Modifier.testTag("logs-send-now")) {
                                Text("Send now")
                            }
                        }
                    }
                }
            }
            if (state.pcs.isNotEmpty()) {
                item(key = "pcs-label") { Text("LINUX PCS [${state.pcs.size}]", style = MaterialTheme.typography.labelLarge) }
                items(state.pcs, key = { "pc/${it.profileId}" }) { pc ->
                    Card(Modifier.fillMaxWidth().testTag("logs-pc-${pc.profileId}")) {
                        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(pc.name, style = MaterialTheme.typography.titleMedium)
                                Text(pc.status, fontSize = 12.sp, modifier = Modifier.testTag("logs-pc-status-${pc.profileId}"))
                            }
                            Badge(when (pc.ok) { true -> "ON"; false -> "CHECK"; null -> "OFF" })
                        }
                    }
                }
            }
            item(key = "form-label") { Text("LOKI", style = MaterialTheme.typography.labelLarge) }
            item(key = "form") {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = url, onValueChange = { url = it.trim() }, singleLine = true,
                            label = { Text("Loki URL") }, placeholder = { Text("https://logs-prod-000.grafana.net") },
                            modifier = Modifier.fillMaxWidth().testTag("logs-url"),
                        )
                        OutlinedTextField(
                            value = user, onValueChange = { user = it.trim() }, singleLine = true, label = { Text("User") },
                            supportingText = { Text("Grafana Cloud's number for Loki; empty sends the token as a bearer token.") },
                            modifier = Modifier.fillMaxWidth().testTag("logs-user"),
                        )
                        OutlinedTextField(
                            value = token, onValueChange = { token = it.trim() }, singleLine = true, label = { Text("Token") },
                            placeholder = { Text(if (state.tokenSet) "Saved; leave empty to keep" else "Not set") },
                            supportingText = { Text("A Grafana Cloud access policy token with logs:write. Kept encrypted (Windows DPAPI, or your Linux login keyring).") },
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth().testTag("logs-token"),
                        )
                        state.formError?.let {
                            Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.testTag("logs-form-error"))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { controller.save(url, user, token); token = "" }, enabled = !state.busy && url.isNotBlank(),
                                modifier = Modifier.testTag("logs-save")) { Text("Save and send") }
                            if (state.configured) {
                                OutlinedButton(onClick = controller::turnOff, enabled = !state.busy, modifier = Modifier.testTag("logs-off")) {
                                    Text("Turn off")
                                }
                            }
                        }
                        Text(
                            "Saving also sets up every Linux PC above. A GitHub runner manager has its own Logs section in " +
                                "its settings, with a button that copies these.",
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Badge(text: String, modifier: Modifier = Modifier) {
    val color = when (text) {
        "ERROR", "CHECK" -> MaterialTheme.colorScheme.error
        "SENDING", "ON" -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.outline
    }
    Text(text, color = color, style = MaterialTheme.typography.labelLarge, modifier = modifier)
}
