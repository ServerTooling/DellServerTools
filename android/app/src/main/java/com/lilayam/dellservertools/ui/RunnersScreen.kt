package com.lilayam.dellservertools.ui

import com.lilayam.dellservertools.core.proxmox.PoolSummary
import com.lilayam.dellservertools.ui.theme.BigCount
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.BlueprintText
import com.lilayam.dellservertools.ui.theme.ListCard
import com.lilayam.dellservertools.ui.theme.ListRow
import com.lilayam.dellservertools.ui.theme.ScreenHeader
import com.lilayam.dellservertools.ui.theme.SectionLabel
import com.lilayam.dellservertools.ui.theme.SegmentedMeter
import com.lilayam.dellservertools.ui.theme.StatusBadge
import com.lilayam.dellservertools.ui.theme.Tone
import androidx.compose.material3.TabRowDefaults
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import com.lilayam.dellservertools.ui.theme.Button
import com.lilayam.dellservertools.ui.theme.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import com.lilayam.dellservertools.ui.theme.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import com.lilayam.dellservertools.ui.theme.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import com.lilayam.dellservertools.ui.theme.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.proxmox.RunnerAction
import com.lilayam.dellservertools.core.proxmox.RunnerSetting
import com.lilayam.dellservertools.core.proxmox.RunnersSettings
import com.lilayam.dellservertools.core.proxmox.SettingsGroup

private val tabs = listOf("Overview", "Actions", "Settings")

/** The pve-runners service on this Proxmox host (in place of its old web page), or a GitHub runner manager on a PC. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RunnersScreen(profile: ServerProfile, vms: AppViewModels) {
    val vm = vms.runners
    val state by vm.state.collectAsStateWithLifecycle()
    val proxmox by vms.proxmox.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableStateOf(0) }
    val manager = profile.type == ServerType.RUNNER_MANAGER

    LaunchedEffect(profile, proxmox.connected) {
        // A runner manager on a PC is its own device: signed with its paired secret, no Proxmox login.
        val client = if (manager) vms.servers.managerClient(profile) else vms.proxmox.runnersClient(profile)
            .takeIf { proxmox.connected }
        if (client != null) vm.open(client) else if (manager) vms.servers.edit(profile) else vms.servers.back()
    }
    // pve-runners answered: the background check may watch this host for failures from now on.
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(profile.id, state.status != null) {
        if (state.status != null) {
            com.lilayam.dellservertools.alerts.RunnerFailureNotifier(context).startWatching(profile.id)
            com.lilayam.dellservertools.alerts.RunnerFailureWorker.schedule(context)
        }
    }
    // Follow running actions closely; otherwise keep the overview fresh.
    AutoRefresh(state.settings != null, if (state.anyRunning) 2_000 else 10_000) { vm.poll() }
    ForwardMessages(state.message, vms) { vm.clearMessage() }
    val uriHandler = LocalUriHandler.current
    LaunchedEffect(state.openUrl) {
        val url = state.openUrl ?: return@LaunchedEffect
        vm.urlOpened()
        runCatching { uriHandler.openUri(url) }.onFailure { vms.servers.showMessage("No browser to open $url") }
    }

    Column(Modifier.fillMaxSize()) {
        val sub = listOfNotNull(state.settings?.hostId, state.status?.version).joinToString(" · ")
        ScreenHeader(
            title = "Runners",
            eyebrow = (if (manager) "gh-runner-manager" else "pve-runners") + if (sub.isNotEmpty()) " · $sub" else "",
            onBack = { vms.servers.back() },
        ) {
            IconButton(onClick = { vm.reload() }) { Icon(Icons.Filled.Refresh, "Refresh") }
        }
        val c = Blueprint.colors
        PrimaryTabRow(
            selectedTabIndex = tab,
            containerColor = c.background,
            indicator = {
                TabRowDefaults.SecondaryIndicator(
                    Modifier.tabIndicatorOffset(tab, matchContentSize = false),
                    height = 3.dp,
                    color = c.accent,
                )
            },
            divider = { HorizontalDivider(color = c.line) },
        ) {
            tabs.forEachIndexed { i, title ->
                Tab(
                    selected = tab == i,
                    onClick = { tab = i },
                    selectedContentColor = c.text,
                    unselectedContentColor = c.muted,
                    modifier = Modifier.testTag("runners-tab-$title"),
                    text = {
                        Text(
                            (if (i == 1 && state.anyRunning) "$title •" else title).uppercase(),
                            fontFamily = Blueprint.mono,
                            fontWeight = FontWeight.Medium,
                            letterSpacing = 0.6.sp,
                        )
                    },
                )
            }
        }
        if (state.loading || state.saving) LinearProgressIndicator(Modifier.fillMaxWidth())

        val settings = state.settings
        when {
            settings == null && state.error != null -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(state.error!!, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("runners-error"))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { vm.reload() }) { Text("Retry") }
                    OutlinedButton(onClick = { vms.servers.edit(profile) }) { Text("Edit server") }
                }
            }
            settings == null -> Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp))
                Text("Connecting to pve-runners…")
            }
            tab == 0 -> OverviewTab(state, settings)
            tab == 1 -> ActionsTab(state.actions, vm)
            else -> SettingsTab(state, settings, vm, manager)
        }
    }
}

private fun LazyListScope.heading(title: String) = item { SectionLabel(title) }

@Composable
private fun OverviewTab(state: RunnersUiState, settings: RunnersSettings) {
    val status = state.status
    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.testTag("runners-overview")) {
        state.statusError?.let { item { Text("Status unavailable: $it", color = MaterialTheme.colorScheme.error) } }
        if (status != null) {
            items(status.warnings) { w ->
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Text("Warning: $w", modifier = Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onErrorContainer)
                }
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Active runners".uppercase(), style = MaterialTheme.typography.labelMedium, color = Blueprint.colors.muted)
                        val count = "${status.runners.size} / ${status.max} runners"
                        BigCount(
                            "${status.runners.size}", "${status.max}",
                            Modifier.clearAndSetSemantics { text = AnnotatedString(count) },
                        )
                        SegmentedMeter(
                            if (status.max > 0) status.runners.size.toFloat() / status.max else 0f,
                            Modifier.fillMaxWidth(),
                        )
                        Text("Version ${status.version} · host ${status.host}", style = BlueprintText.meta)
                        Text("Container storage: ${status.storage.ifBlank { "–" }}", style = BlueprintText.meta)
                    }
                }
            }
            heading("Runners")
            if (status.runners.isEmpty()) {
                item { Text("No runners right now. They start when a job is queued.", style = MaterialTheme.typography.bodyMedium) }
            } else {
                item {
                    ListCard {
                        status.runners.forEachIndexed { i, r ->
                            ListRow(first = i == 0, modifier = Modifier.testTag("runner-${r.id}")) {
                                StatusDot(if (r.status == "running") Blueprint.colors.ok else Blueprint.colors.off)
                                Column(Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("${r.id}", style = BlueprintText.meta, modifier = Modifier.padding(end = 8.dp))
                                        Text(r.name, style = BlueprintText.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    Text("${r.pool} · ${r.owner} · ${r.age}", style = BlueprintText.meta)
                                    // The same lines as a Proxmox container card, so a PC runner shows its job too.
                                    r.job?.let { RunnerJobLines(it, r.id) }
                                    r.usage?.let { Text(it, style = BlueprintText.meta, modifier = Modifier.testTag("runner-usage-${r.id}")) }
                                    if (r.otherTags.isNotEmpty()) {
                                        Text(r.otherTags.joinToString("  ") { "#$it" }, style = BlueprintText.meta)
                                    }
                                }
                                StatusBadge(r.status, if (r.status == "running") Tone.OK else Tone.NEUTRAL)
                            }
                        }
                    }
                }
            }
            if (status.pending.isNotEmpty()) {
                item { Text("Next cleanup: ${status.pending.joinToString(", ")}", style = BlueprintText.meta) }
            }
        }
        heading("Orgs and accounts")
        if (settings.targets.isEmpty()) {
            item { Text("None yet. Add one under Settings.") }
        } else {
            item {
                ListCard {
                    settings.targets.forEachIndexed { i, t ->
                        SummaryRow(i == 0, t.title, t.fields.firstOrNull { it.name.endsWith(".pools") }?.value.orEmpty())
                    }
                }
            }
        }
        heading("Pools")
        if (settings.pools.isNotEmpty()) {
            item {
                ListCard {
                    settings.pools.forEachIndexed { i, p ->
                        fun v(key: String) = p.fields.firstOrNull { it.name.endsWith(".$key") }?.value.orEmpty()
                        SummaryRow(i == 0, p.title.removePrefix("Pool "), PoolSummary.text(v("cores"), v("memory_mb"), v("max"), v("warm")))
                    }
                }
            }
        }
    }
}

@Composable
private fun SummaryRow(first: Boolean, title: String, detail: String) {
    ListRow(first) {
        Text(title, style = BlueprintText.name, modifier = Modifier.weight(1f))
        Text(detail, style = BlueprintText.meta)
    }
}
@Composable
private fun ActionsTab(actions: List<RunnerAction>, vm: RunnersViewModel) {
    var confirm by remember { mutableStateOf<Pair<RunnerAction, Map<String, String>>?>(null) }
    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        actions.groupBy { it.group }.forEach { (group, inGroup) ->
            heading(group)
            items(inGroup, key = { it.name }) { a ->
                ActionCard(a) { args -> if (a.confirm.isNotBlank()) confirm = a to args else vm.runAction(a.name, args) }
            }
        }
    }
    confirm?.let { (a, args) ->
        ConfirmDialog(a.label, a.confirm, "Yes, run", onConfirm = { vm.runAction(a.name, args) }, onDismiss = { confirm = null })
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
                FilledTonalButton(
                    onClick = { onRun(a.args.associateWith { args[it].orEmpty().trim() }) },
                    enabled = !running,
                    modifier = Modifier.testTag("run-${a.name}"),
                ) { Text("Run") }
            }
            a.args.forEach { name ->
                OutlinedTextField(
                    value = args[name].orEmpty(), onValueChange = { args[name] = it }, label = { Text(name) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("arg-${a.name}-$name"),
                )
            }
            a.last?.let { run ->
                val label = when {
                    run.running -> "Running since ${run.started}…"
                    run.error.isNotBlank() -> "Failed, ran ${run.started}–${run.ended}"
                    else -> "Done, ran ${run.started}–${run.ended}"
                }
                Text(label, style = MaterialTheme.typography.labelMedium,
                    color = if (run.error.isNotBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                val text = run.output + if (run.error.isNotBlank()) "error: ${run.error}" else ""
                if (text.isNotBlank()) {
                    Text(
                        text.trimEnd(), fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).testTag("output-${a.name}"),
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsTab(state: RunnersUiState, settings: RunnersSettings, vm: RunnersViewModel, manager: Boolean) {
    val open = remember { mutableStateMapOf<String, Boolean>() }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f).testTag("runners-settings"),
        ) {
            heading("Orgs and accounts")
            item { AddTarget(state.addingTarget, vm, manager) }
            items(settings.targets, key = { it.id }) { g -> GroupCard(g, state, vm, open) }
            heading("Pools")
            items(settings.pools, key = { it.id }) { g -> GroupCard(g, state, vm, open) }
            item {
                OutlinedTextField(
                    value = state.newPool, onValueChange = vm::setNewPool, singleLine = true,
                    label = { Text("New pool name (optional)") },
                    supportingText = { Text("Starts from the published image with its name as the label; edit it after saving.") },
                    modifier = Modifier.fillMaxWidth().testTag("field-new_pool"),
                )
            }
            heading("Host")
            items(settings.sections, key = { it.id }) { g -> GroupCard(g, state, vm, open) }
        }
        HorizontalDivider()
        // Next to the button, so a refused save is seen wherever the list is scrolled.
        state.saveError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp).testTag("save-error"))
        }
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (state.dirty) "Unsaved changes. Saving restarts the service." else "Saving restarts the service.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
            )
            if (state.dirty) OutlinedButton(onClick = vm::discardEdits) { Text("Undo") }
            Button(onClick = vm::save, enabled = state.dirty && !state.saving, modifier = Modifier.testTag("runners-save")) { Text("Save") }
        }
    }
}

/** Adding an org or account opens GitHub in the browser, where its private App is created. */
@Composable
private fun AddTarget(busy: Boolean, vm: RunnersViewModel, manager: Boolean) {
    var name by rememberSaveable { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(
            value = name, onValueChange = { name = it.trim() }, singleLine = true,
            label = { Text("GitHub org, or your username") },
            supportingText = {
                Text(
                    if (manager) {
                        "Opens GitHub in your browser to create a private App for it, for this machine. The " +
                            "browser needs Tailscale on, signed in as the PC's owner."
                    } else {
                        "Opens GitHub in your browser to create a private App for it. The browser may warn about " +
                            "this host's certificate (the Proxmox one); continue past it."
                    },
                )
            },
            modifier = Modifier.fillMaxWidth().testTag("field-add-target"),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { vm.addTarget(name, org = true) }, enabled = name.isNotEmpty() && !busy,
                modifier = Modifier.testTag("add-org")) { Text("Add org") }
            OutlinedButton(onClick = { vm.addTarget(name, org = false) }, enabled = name.isNotEmpty() && !busy,
                modifier = Modifier.testTag("add-user")) { Text("Add my account") }
        }
    }
}

@Composable
private fun GroupCard(g: SettingsGroup, state: RunnersUiState, vm: RunnersViewModel, open: MutableMap<String, Boolean>) {
    val expanded = open[g.id] == true
    val changed = g.fields.any { it.name in state.edits || "${it.name}_clear" in state.edits }
    Card(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clickable { open[g.id] = !expanded }.padding(12.dp).testTag("group-${g.id}"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(g.title + if (changed) " •" else "", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Icon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, if (expanded) "Collapse" else "Expand")
        }
        if (expanded) {
            Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                g.fields.forEach { f -> SettingField(f, state.edits, vm) }
                if (g.fields.any { it.name == "loki_token" }) UseAppLoki(vm)
            }
        }
    }
}

/** Fills the Loki fields from the app's Logs settings, so Grafana is typed in once; saving still needs Save. */
@Composable
private fun UseAppLoki(vm: RunnersViewModel) {
    val app = androidx.compose.ui.platform.LocalContext.current.applicationContext as android.app.Application
    val loki = androidx.compose.runtime.remember { LokiStore(app).load() }
    if (loki.configured) {
        OutlinedButton(onClick = {
            vm.edit("logs.url", loki.url)
            vm.edit("logs.user", loki.user)
            vm.edit("loki_token", loki.token)
        }, modifier = Modifier.testTag("use-app-loki")) { Text("Use the app's Logs settings") }
    } else {
        Text("Set up Logs on the app's Home screen to fill these in with one tap.",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("use-app-loki-hint"))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingField(f: RunnerSetting, edits: Map<String, String>, vm: RunnersViewModel) {
    val value = edits[f.name] ?: if (f.kind == "secret") "" else f.value
    val help: (@Composable () -> Unit)? = f.help.takeIf { it.isNotBlank() }?.let { { Text(it) } }
    val tag = Modifier.testTag("field-${f.name}")
    when (f.kind) {
        "bool" -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(f.label)
                if (f.help.isNotBlank()) Text(f.help, style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = value == "true", onCheckedChange = { vm.edit(f.name, it.toString()) }, modifier = tag)
        }
        "select" -> Column {
            Text(f.label, style = MaterialTheme.typography.labelLarge)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().then(tag)) {
                f.options.forEachIndexed { i, option ->
                    SegmentedButton(selected = value == option, onClick = { vm.edit(f.name, option) },
                        shape = SegmentedButtonDefaults.itemShape(i, f.options.size)) { Text(option) }
                }
            }
            if (f.help.isNotBlank()) Text(f.help, style = MaterialTheme.typography.bodySmall)
        }
        "secret" -> Column {
            val clear = edits["${f.name}_clear"] == "true"
            OutlinedTextField(
                value = value, onValueChange = { vm.edit(f.name, it) }, label = { Text(f.label) }, singleLine = true,
                enabled = !clear, supportingText = help,
                placeholder = { Text(if (f.set) "Set; leave empty to keep" else "Not set") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth().then(tag),
            )
            if (f.set) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = clear, onCheckedChange = { vm.edit("${f.name}_clear", it.toString()) },
                        modifier = Modifier.testTag("field-${f.name}_clear"))
                    Text("Remove it")
                }
            }
        }
        else -> OutlinedTextField(
            value = value, onValueChange = { vm.edit(f.name, it) }, label = { Text(f.label) }, singleLine = true,
            supportingText = help,
            keyboardOptions = KeyboardOptions(keyboardType = if (f.kind == "number") KeyboardType.Number else KeyboardType.Text),
            modifier = Modifier.fillMaxWidth().then(tag),
        )
    }
}
