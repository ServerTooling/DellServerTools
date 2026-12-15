package com.lilayam.dellservertools.desktop.runners

import com.lilayam.dellservertools.core.proxmox.PoolSummary
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.proxmox.RunnerAction
import com.lilayam.dellservertools.core.proxmox.RunnerSetting
import com.lilayam.dellservertools.core.proxmox.RunnersSettings
import com.lilayam.dellservertools.core.proxmox.SettingsGroup
import com.lilayam.dellservertools.desktop.ExternalLinks
import com.lilayam.dellservertools.desktop.FingerprintDialog
import com.lilayam.dellservertools.desktop.SecretGate
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.claude.ClaudeAccess
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.desktop.rememberControllerScope

private val tabs = listOf("Overview", "Actions", "Settings")

/** The pve-runners service on this Proxmox host, or a GitHub runner manager on a PC (the Android RunnersScreen). */
@Composable
fun RunnersScreen(
    services: Services,
    profile: ServerProfile,
    onBack: () -> Unit,
    onEdit: () -> Unit = {},
    openUrl: (String) -> Boolean = { ExternalLinks.open(it) },
) {
    androidx.compose.runtime.CompositionLocalProvider(LocalAppLoki provides { services.logs.store.load() }) {
        RunnersScreenBody(services, profile, onBack, onEdit, openUrl)
    }
}

/** The app's own Logs settings, for the runner manager's "Use the app's Logs settings" button. */
private val LocalAppLoki = androidx.compose.runtime.staticCompositionLocalOf<() -> com.lilayam.dellservertools.core.logs.LokiSettings?> { { null } }

@Composable
private fun RunnersScreenBody(
    services: Services,
    profile: ServerProfile,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    openUrl: (String) -> Boolean,
) {
    if (profile.type == ServerType.RUNNER_MANAGER) {
        val client = remember(profile) { ClaudeAccess.managerClient(services, profile) }
        if (client == null) {
            LaunchedEffect(profile.id) { onEdit() }
            return
        }
        val scope = rememberControllerScope()
        val controller = remember(profile.id) { RunnersController(scope, services.trust, openUrl) }
        val status = controller.state.collectAsState().value.status
        LaunchedEffect(profile.id, status != null) { if (status != null) services.runnerWatch.startWatching(profile.id) }
        DisposableEffect(controller) {
            controller.connect(client)
            controller.startAutoRefresh()
            onDispose { }
        }
        RunnersContent(profile, null, controller, onBack)
        return
    }
    SecretGate(services, profile, onBack) { secret ->
        val scope = rememberControllerScope()
        val controller = remember(profile.id) { RunnersController(scope, services.trust, openUrl) }
        val status = controller.state.collectAsState().value.status
        // pve-runners answered: the failure alerts may watch this host from now on.
        LaunchedEffect(profile.id, status != null) { if (status != null) services.runnerWatch.startWatching(profile.id) }
        DisposableEffect(controller) {
            controller.connect(profile, secret)
            controller.startAutoRefresh()
            onDispose { }
        }
        RunnersContent(profile, secret, controller, onBack)
    }
}

@Composable
internal fun RunnersContent(profile: ServerProfile, secret: String?, controller: RunnersController, onBack: () -> Unit) {
    val name = if (profile.type == ServerType.RUNNER_MANAGER) "gh-runner-manager" else "pve-runners"
    val state by controller.state.collectAsState()
    var tab by remember { mutableStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onBack, modifier = Modifier.testTag("back")) { Text("Back") }
            Column(Modifier.weight(1f)) {
                Text("Runners", style = MaterialTheme.typography.headlineSmall)
                val sub = listOfNotNull(state.settings?.hostId, state.status?.version).joinToString(" · ")
                Text(if (sub.isNotEmpty()) "$name · $sub" else name, style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(onClick = { controller.reload() }, modifier = Modifier.testTag("runners-refresh")) { Text("Refresh") }
        }
        state.message?.let {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(it, modifier = Modifier.weight(1f).testTag("runners-message"))
                TextButton(onClick = controller::clearMessage) { Text("OK") }
            }
        }
        TabRow(selectedTabIndex = tab) {
            tabs.forEachIndexed { i, title ->
                Tab(selected = tab == i, onClick = { tab = i }, modifier = Modifier.testTag("runners-tab-$title"),
                    text = { Text(if (i == 1 && state.anyRunning) "$title •" else title) })
            }
        }
        if (state.loading || state.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
        val settings = state.settings
        when {
            settings == null && state.error != null -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(state.error!!, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("runners-error"))
                OutlinedButton(
                    onClick = { if (secret != null) controller.connect(profile, secret) else controller.reload() },
                    modifier = Modifier.testTag("runners-retry"),
                ) { Text("Retry") }
            }
            settings == null -> Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp))
                Text("Connecting to $name…")
            }
            tab == 0 -> OverviewTab(state, settings)
            tab == 1 -> ActionsTab(state.actions, controller)
            else -> SettingsTab(state, settings, controller)
        }
    }
    state.certPrompt?.let {
        FingerprintDialog("Proxmox certificate", it, { secret?.let { s -> controller.trustCertificate(profile, s) } },
            controller::rejectCertificate)
    }
}

private fun LazyListScope.heading(title: String) = item { Text(title.uppercase(), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp)) }

@Composable
private fun OverviewTab(state: RunnersUiState, settings: RunnersSettings) {
    val status = state.status
    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.testTag("runners-overview")) {
        state.statusError?.let { item { Text("Status unavailable: $it", color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("runners-status-error")) } }
        if (status != null) {
            items(status.warnings) { w ->
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Text("Warning: $w", modifier = Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onErrorContainer)
                }
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("ACTIVE RUNNERS", style = MaterialTheme.typography.labelMedium)
                        Text("${status.runners.size} / ${status.max}", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.testTag("runners-count"))
                        LinearProgressIndicator(progress = { if (status.max > 0) status.runners.size.toFloat() / status.max else 0f }, Modifier.fillMaxWidth())
                        Text("Version ${status.version} · host ${status.host}", fontSize = 12.sp)
                        Text("Container storage: ${status.storage.ifBlank { "–" }}", fontSize = 12.sp)
                    }
                }
            }
            heading("Runners")
            if (status.runners.isEmpty()) {
                item { Text("No runners right now. They start when a job is queued.") }
            } else {
                items(status.runners, key = { it.id }) { r ->
                    val uriHandler = LocalUriHandler.current
                    Card(Modifier.fillMaxWidth().testTag("runner-${r.id}")) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("${r.id}  ${r.name}", style = MaterialTheme.typography.titleSmall)
                                Text("${r.pool} · ${r.owner} · ${r.age}", fontSize = 12.sp)
                                r.job?.let { job ->
                                    Text(job.source, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    job.what?.let { Text(it, fontSize = 12.sp) }
                                    job.runUrl?.let { url ->
                                        Text(
                                            "Open run on GitHub", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary,
                                            textDecoration = TextDecoration.Underline,
                                            modifier = Modifier.clickable { runCatching { uriHandler.openUri(url) } }.testTag("runner-run-${r.id}"),
                                        )
                                    }
                                }
                                r.usage?.let { Text(it, fontSize = 12.sp, modifier = Modifier.testTag("runner-usage-${r.id}")) }
                                if (r.otherTags.isNotEmpty()) Text(r.otherTags.joinToString("  ") { "#$it" }, fontSize = 12.sp)
                            }
                            Text(r.status, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
            if (status.pending.isNotEmpty()) item { Text("Next cleanup: ${status.pending.joinToString(", ")}", fontSize = 12.sp) }
        }
        heading("Orgs and accounts")
        if (settings.targets.isEmpty()) {
            item { Text("None yet. Add one under Settings.") }
        } else {
            items(settings.targets, key = { "t-" + it.id }) { t ->
                SummaryRow(t.title, t.fields.firstOrNull { it.name.endsWith(".pools") }?.value.orEmpty())
            }
        }
        heading("Pools")
        items(settings.pools, key = { "p-" + it.id }) { p ->
            fun v(key: String) = p.fields.firstOrNull { it.name.endsWith(".$key") }?.value.orEmpty()
            SummaryRow(p.title.removePrefix("Pool "), PoolSummary.text(v("cores"), v("memory_mb"), v("max"), v("warm")))
        }
    }
}

@Composable
private fun SummaryRow(title: String, detail: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        Text(detail, fontSize = 12.sp)
    }
}

@Composable
private fun ActionsTab(actions: List<RunnerAction>, controller: RunnersController) {
    var confirm by remember { mutableStateOf<Pair<RunnerAction, Map<String, String>>?>(null) }
    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.testTag("runners-actions")) {
        actions.groupBy { it.group }.forEach { (group, inGroup) ->
            heading(group)
            items(inGroup, key = { it.name }) { a ->
                ActionCard(a) { args -> if (a.confirm.isNotBlank()) confirm = a to args else controller.runAction(a.name, args) }
            }
        }
    }
    confirm?.let { (a, args) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(a.label) },
            text = { Text(a.confirm) },
            confirmButton = { TextButton(onClick = { confirm = null; controller.runAction(a.name, args) }, modifier = Modifier.testTag("confirm-run")) { Text("Yes, run") } },
            dismissButton = { TextButton(onClick = { confirm = null }, modifier = Modifier.testTag("confirm-cancel")) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ActionCard(a: RunnerAction, onRun: (Map<String, String>) -> Unit) {
    val args = remember(a.name) { mutableStateMapOf<String, String>() }
    val running = a.last?.running == true
    Card(Modifier.fillMaxWidth().testTag("action-${a.name}")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(a.label, style = MaterialTheme.typography.titleSmall)
                    if (a.help.isNotBlank()) Text(a.help, style = MaterialTheme.typography.bodySmall)
                }
                Button(onClick = { onRun(a.args.associateWith { args[it].orEmpty().trim() }) }, enabled = !running, modifier = Modifier.testTag("run-${a.name}")) { Text("Run") }
            }
            a.args.forEach { name ->
                OutlinedTextField(args[name].orEmpty(), { args[name] = it }, label = { Text(name) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("arg-${a.name}-$name"))
            }
            a.last?.let { run ->
                val label = when {
                    run.running -> "Running since ${run.started}…"
                    run.error.isNotBlank() -> "Failed, ran ${run.started}–${run.ended}"
                    else -> "Done, ran ${run.started}–${run.ended}"
                }
                Text(label, style = MaterialTheme.typography.labelMedium, color = if (run.error.isNotBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                val text = run.output + if (run.error.isNotBlank()) "error: ${run.error}" else ""
                if (text.isNotBlank()) {
                    Text(text.trimEnd(), fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).testTag("output-${a.name}"))
                }
            }
        }
    }
}

@Composable
private fun SettingsTab(state: RunnersUiState, settings: RunnersSettings, controller: RunnersController) {
    val open = remember { mutableStateMapOf<String, Boolean>() }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f).testTag("runners-settings")) {
            heading("Orgs and accounts")
            item { AddTarget(state.addingTarget, controller) }
            items(settings.targets, key = { it.id }) { g -> GroupCard(g, state, controller, open) }
            heading("Pools")
            items(settings.pools, key = { it.id }) { g -> GroupCard(g, state, controller, open) }
            item {
                OutlinedTextField(state.newPool, controller::setNewPool, singleLine = true, label = { Text("New pool name (optional)") },
                    supportingText = { Text("Starts from the published image with its name as the label; edit it after saving.") },
                    modifier = Modifier.fillMaxWidth().testTag("field-new_pool"))
            }
            heading("Host")
            items(settings.sections, key = { it.id }) { g -> GroupCard(g, state, controller, open) }
        }
        HorizontalDivider()
        // Next to the button, so a refused save is seen wherever the list is scrolled.
        state.saveError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp).testTag("save-error"))
        }
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (state.dirty) "Unsaved changes. Saving restarts the service." else "Saving restarts the service.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            if (state.dirty) OutlinedButton(onClick = controller::discardEdits, modifier = Modifier.testTag("runners-undo")) { Text("Undo") }
            Button(onClick = controller::save, enabled = state.dirty && !state.saving, modifier = Modifier.testTag("runners-save")) { Text("Save") }
        }
    }
}

/** Adding an org or account opens GitHub in the browser, where its private App is created. */
@Composable
private fun AddTarget(busy: Boolean, controller: RunnersController) {
    var name by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(name, { name = it.trim() }, singleLine = true, label = { Text("GitHub org, or your username") },
            supportingText = {
                Text("Opens GitHub in your browser to create a private App for it. The browser may warn about this host's " +
                    "certificate (the Proxmox one); continue past it.")
            },
            modifier = Modifier.fillMaxWidth().testTag("field-add-target"))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { controller.addTarget(name, org = true) }, enabled = name.isNotEmpty() && !busy, modifier = Modifier.testTag("add-org")) { Text("Add org") }
            OutlinedButton(onClick = { controller.addTarget(name, org = false) }, enabled = name.isNotEmpty() && !busy, modifier = Modifier.testTag("add-user")) { Text("Add my account") }
        }
    }
}

@Composable
private fun GroupCard(g: SettingsGroup, state: RunnersUiState, controller: RunnersController, open: MutableMap<String, Boolean>) {
    val expanded = open[g.id] == true
    val changed = g.fields.any { it.name in state.edits || "${it.name}_clear" in state.edits }
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().clickable { open[g.id] = !expanded }.padding(12.dp).testTag("group-${g.id}"), verticalAlignment = Alignment.CenterVertically) {
            Text(g.title + if (changed) " •" else "", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Text(if (expanded) "▾" else "▸")
        }
        if (expanded) {
            Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                g.fields.forEach { f -> SettingField(f, state.edits, controller) }
                if (g.fields.any { it.name == "loki_token" }) UseAppLoki(controller)
            }
        }
    }
}

/** Fills the Loki fields from the app's Logs settings, so Grafana is typed in once; saving still needs Save. */
@Composable
private fun UseAppLoki(controller: RunnersController) {
    val load = LocalAppLoki.current
    val loki = remember { load() }
    if (loki != null && loki.configured) {
        OutlinedButton(onClick = {
            controller.edit("logs.url", loki.url)
            controller.edit("logs.user", loki.user)
            controller.edit("loki_token", loki.token)
        }, modifier = Modifier.testTag("use-app-loki")) { Text("Use the app's Logs settings") }
    } else {
        Text("Set up Logs on the app's Servers screen to fill these in with one click.",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("use-app-loki-hint"))
    }
}

@Composable
private fun SettingField(f: RunnerSetting, edits: Map<String, String>, controller: RunnersController) {
    val value = edits[f.name] ?: if (f.kind == "secret") "" else f.value
    val help: (@Composable () -> Unit)? = f.help.takeIf { it.isNotBlank() }?.let { { Text(it) } }
    val tag = Modifier.testTag("field-${f.name}")
    when (f.kind) {
        "bool" -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(f.label)
                if (f.help.isNotBlank()) Text(f.help, style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = value == "true", onCheckedChange = { controller.edit(f.name, it.toString()) }, modifier = tag)
        }
        "select" -> Column {
            Text(f.label, style = MaterialTheme.typography.labelLarge)
            Row(Modifier.then(tag), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                f.options.forEach { option ->
                    FilterChip(value == option, { controller.edit(f.name, option) }, label = { Text(option) },
                        modifier = Modifier.testTag("field-${f.name}-$option"))
                }
            }
            if (f.help.isNotBlank()) Text(f.help, style = MaterialTheme.typography.bodySmall)
        }
        "secret" -> Column {
            val clear = edits["${f.name}_clear"] == "true"
            OutlinedTextField(value, { controller.edit(f.name, it) }, label = { Text(f.label) }, singleLine = true, enabled = !clear,
                supportingText = help, placeholder = { Text(if (f.set) "Set; leave empty to keep" else "Not set") },
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().then(tag))
            if (f.set) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(clear, { controller.edit("${f.name}_clear", it.toString()) }, modifier = Modifier.testTag("field-${f.name}_clear"))
                    Text("Remove it")
                }
            }
        }
        else -> OutlinedTextField(value, { controller.edit(f.name, it) }, label = { Text(f.label) }, singleLine = true,
            supportingText = help, modifier = Modifier.fillMaxWidth().then(tag))
    }
}
