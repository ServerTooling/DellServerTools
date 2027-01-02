package com.lilayam.dellservertools.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.claude.BuildsPane
import com.lilayam.dellservertools.core.claude.BuildsState
import com.lilayam.dellservertools.core.claude.ClaudeBuilds
import com.lilayam.dellservertools.core.claude.ClaudeRun
import com.lilayam.dellservertools.core.claude.ClaudeUsageFormat
import com.lilayam.dellservertools.core.claude.buildNote
import com.lilayam.dellservertools.core.claude.PermissionMode
import com.lilayam.dellservertools.core.claude.PushResult
import com.lilayam.dellservertools.core.claude.RunPush
import com.lilayam.dellservertools.core.claude.RunGroup
import com.lilayam.dellservertools.core.claude.RunStatus
import com.lilayam.dellservertools.core.claude.SpecApproval
import com.lilayam.dellservertools.core.claude.SpecBuild
import com.lilayam.dellservertools.core.claude.ClaudeSpec
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.BlueprintFonts
import com.lilayam.dellservertools.ui.theme.BlueprintText
import com.lilayam.dellservertools.ui.theme.Button
import com.lilayam.dellservertools.ui.theme.Card
import com.lilayam.dellservertools.ui.theme.OutlinedButton
import com.lilayam.dellservertools.ui.theme.ScreenHeader
import com.lilayam.dellservertools.ui.theme.SectionLabel

/** Specs to read and approve, and the builds started from them (agent feature `runs`); [runId] opens one build. */
@Composable
fun BuildsScreen(profile: ServerProfile, runId: String?, vms: AppViewModels) {
    val builds = vms.claude.builds
    val state by builds.state.collectAsStateWithLifecycle()
    // Kept over a rotation, so the spec being read stays open.
    var opened by rememberSaveable(profile.id, runId) { mutableStateOf(false) }
    LaunchedEffect(profile.id, runId) {
        if (opened && builds.isOpen) return@LaunchedEffect
        val client = vms.servers.claudeClient(profile)
        if (client == null) vms.servers.edit(profile) else builds.open(client, runId)
        opened = true
    }
    LifecycleStartEffect(profile.id) {
        builds.resume()
        onStopOrDispose { builds.pause() }
    }
    BackHandler(enabled = state.pane != BuildsPane.Browse) { builds.back() }
    Column(Modifier.fillMaxSize()) {
        ScreenHeader(title = "Builds", eyebrow = profile.displayName, onBack = { if (!builds.back()) vms.servers.back() })
        // No Surface behind the content, so plain text would be black in dark mode.
        CompositionLocalProvider(LocalContentColor provides Blueprint.colors.text) {
            when (state.pane) {
                BuildsPane.Browse -> BuildsList(state, builds)
                is BuildsPane.Spec -> SpecPane(state, builds)
                is BuildsPane.Run -> RunPane(state, builds)
            }
        }
    }
}

@Composable
private fun BuildsList(state: BuildsState, builds: ClaudeBuilds) {
    val now = System.currentTimeMillis() / 1000
    LazyColumn(
        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize().testTag("builds-list"),
    ) {
        item(key = "top") {
            state.error?.let { Problem(it) }
            if (!state.loaded && state.error == null) Text("Asking the PC…")
        }
        fun group(g: RunGroup) {
            val runs = state.runs(g)
            if (runs.isEmpty()) return
            item(key = "group-${g.wire}") { Label("${g.label} [${runs.size}]", "runs-${g.wire}") }
            items(runs, key = { it.id }) { RunRow(it, now) { builds.showRun(it.id) } }
        }
        group(RunGroup.ATTENTION)
        group(RunGroup.ACTIVE)
        if (state.loaded) item(key = "specs") { Label("Designs [${state.designs.size}]", "specs") }
        if (state.loaded && state.designs.isEmpty()) {
            item(key = "no-specs") {
                Text(
                    if (state.built.isEmpty()) "No designs yet. Ask Home to design something for a project; it appears here to approve."
                    else "Every design is built. Ask Home for a new one; it appears here to approve.",
                    modifier = Modifier.testTag("specs-empty"),
                )
            }
        }
        fun specs(list: List<ClaudeSpec>) = items(list, key = { "${it.folder}/${it.spec}" }) { s ->
            Card(onClick = { builds.showSpec(s) }, modifier = Modifier.fillMaxWidth().testTag("spec-${s.spec}")) {
                Column(Modifier.padding(14.dp)) {
                    Text(s.title, style = BlueprintText.name)
                    Text("${s.folder} · ${s.stateLabel}", style = BlueprintText.meta, modifier = Modifier.testTag("spec-state-${s.spec}"))
                }
            }
        }
        specs(state.designs)
        // Built designs leave the designs to do; each stays here to read or build again.
        if (state.built.isNotEmpty()) {
            item(key = "built") { Label("Built [${state.built.size}]", "specs-built") }
            specs(state.built)
        }
        group(RunGroup.HISTORY)
    }
}

@Composable
private fun RunRow(r: ClaudeRun, now: Long, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth().testTag("run-${r.id}")) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(r.title, style = BlueprintText.name)
            Text("${r.folder} · ${r.headline(now)}", color = runColor(r), fontSize = 12.sp, fontFamily = BlueprintFonts.mono)
            r.fraction?.takeIf { r.active }?.let { f -> LinearProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth()) }
        }
    }
}

/** One section at a time, as plain text: rendered Markdown would hide comments and link targets. */
@Composable
private fun SpecPane(state: BuildsState, builds: ClaudeBuilds) {
    val r = state.reading
    var confirmAgain by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        listOfNotNull(state.error, state.actionError, r?.spec?.problem).forEach { Problem(it) }
        if (r == null) {
            if (state.error == null) Text("Asking the PC…")
            return@Column
        }
        Text(r.spec.title, style = BlueprintText.name)
        Text("${r.spec.folder} · ${r.spec.stateLabel}", style = BlueprintText.meta, modifier = Modifier.testTag("spec-state"))
        if (r.spec.problem != null) return@Column
        Label("${r.index + 1} of ${r.sections.size} · ${r.section.title}", "spec-section")
        key(r.index) {
            SelectionContainer(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text(r.section.text.trimEnd(), fontSize = 14.sp, modifier = Modifier.testTag("spec-text"))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { builds.section(r.index - 1) }, enabled = r.index > 0, modifier = Modifier.testTag("spec-previous")) { Text("Previous") }
            if (r.hasNext) Button(onClick = { builds.section(r.index + 1) }, modifier = Modifier.testTag("spec-next")) { Text("Next") }
            if (r.canApprove) Button(onClick = builds::approve, enabled = !state.busy, modifier = Modifier.testTag("spec-approve")) { Text("Approve") }
        }
        r.spec.push?.let { on ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Push finished builds", modifier = Modifier.weight(1f))
                Switch(checked = on, onCheckedChange = builds::setPush, enabled = !state.busy, modifier = Modifier.testTag("spec-push-switch"))
            }
        }
        when (r.spec.build) {
            SpecBuild.BUILDING -> {
                Text("This design is being built now. Open the build to follow or stop it.", style = BlueprintText.meta,
                    modifier = Modifier.testTag("spec-building"))
                Button(onClick = builds::openLastRun, modifier = Modifier.testTag("spec-open-build")) { Text("Open build") }
            }
            SpecBuild.BUILT -> {
                Text("Built already: its last build finished. Building again starts over on a new branch.", style = BlueprintText.meta,
                    modifier = Modifier.testTag("spec-built"))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = builds::openLastRun, modifier = Modifier.testTag("spec-open-build")) { Text("Open build") }
                    OutlinedButton(onClick = { confirmAgain = true }, enabled = !state.busy, modifier = Modifier.testTag("spec-build-again")) {
                        Text("Build again")
                    }
                }
            }
            SpecBuild.NONE -> if (r.spec.approval == SpecApproval.APPROVED) {
                Text(buildNote(r.spec.push), style = BlueprintText.meta, modifier = Modifier.testTag("spec-build-note"))
                Button(onClick = { builds.build() }, enabled = !state.busy, modifier = Modifier.testTag("spec-build")) { Text("Build it") }
            }
        }
    }
    if (confirmAgain) {
        AlertDialog(
            onDismissRequest = { confirmAgain = false },
            title = { Text("Build this design again?") },
            text = { Text("It was built already. Claude starts over on a new branch, next to the earlier one, and uses your Claude plan again.") },
            confirmButton = {
                TextButton(onClick = { confirmAgain = false; builds.build(again = true) }, modifier = Modifier.testTag("spec-build-again-confirm")) { Text("Build again") }
            },
            dismissButton = { TextButton(onClick = { confirmAgain = false }, modifier = Modifier.testTag("spec-build-again-cancel")) { Text("Cancel") } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RunPane(state: BuildsState, builds: ClaudeBuilds) {
    val r = state.run
    var confirmStop by remember { mutableStateOf(false) }
    LazyColumn(
        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize().testTag("run-detail"),
    ) {
        item(key = "top") { listOfNotNull(state.error, state.actionError).forEach { Problem(it) } }
        if (r == null) {
            if (state.error == null) item(key = "loading") { Text("Asking the PC…") }
            return@LazyColumn
        }
        item(key = "head") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(r.title, style = BlueprintText.name)
                Text("${r.folder} · ${r.headline(System.currentTimeMillis() / 1000)}", color = runColor(r), fontSize = 12.sp,
                    fontFamily = BlueprintFonts.mono, modifier = Modifier.testTag("run-status"))
                r.fraction?.let { f -> LinearProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth()) }
                r.error?.let { Text(it, color = Blueprint.colors.badText, modifier = Modifier.testTag("run-error")) }
                if (!r.active) r.summary?.let { Text(it, fontSize = 14.sp, modifier = Modifier.testTag("run-summary")) }
                SelectionContainer {
                    Text(
                        listOfNotNull("Branch ${r.branch}", "In ${r.worktree}", r.commits?.let { if (it == 1) "1 commit" else "$it commits" },
                            "Tokens: ${ClaudeUsageFormat.tokens(r.tokensWritten)} written, ${ClaudeUsageFormat.tokens(r.tokensRead)} read").joinToString("\n"),
                        style = BlueprintText.meta, modifier = Modifier.testTag("run-facts"),
                    )
                }
            }
        }
        r.push?.let { p -> item(key = "push") { PushResultView(p, state.busy, builds::push) } }
        items(r.asks, key = { "ask-${it.id}" }) { a ->
            Card(Modifier.fillMaxWidth().border(1.dp, Blueprint.colors.warn, RoundedCornerShape(4.dp)).testTag("permission-${a.id}")) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("PERMISSION NEEDED", color = Blueprint.colors.warnText, fontFamily = BlueprintFonts.mono, fontSize = 11.sp)
                    Text(permissionTitle(a.tool), fontWeight = FontWeight.SemiBold)
                    // All of it, not only the one-line summary: that cuts a long command off.
                    Text(a.detail.ifBlank { a.summary }, fontFamily = BlueprintFonts.mono, fontSize = 12.sp, modifier = Modifier.testTag("permission-detail"))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { builds.answer(a, true) }, enabled = !state.busy, modifier = Modifier.testTag("permission-allow")) { Text("Allow once") }
                        OutlinedButton(onClick = { builds.answer(a, false) }, enabled = !state.busy, modifier = Modifier.testTag("permission-deny")) { Text("Deny") }
                    }
                }
            }
        }
        item(key = "actions") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                r.mode?.let { mode ->
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PermissionMode.entries.forEach { m ->
                            FilterChip(selected = m == mode, onClick = { builds.setMode(m) }, enabled = !state.busy, label = { Text(m.label) },
                                modifier = Modifier.testTag("run-mode-${m.wire}"))
                        }
                    }
                    Text(mode.description, style = BlueprintText.meta)
                }
                if (r.active) OutlinedButton(onClick = { confirmStop = true }, enabled = !state.busy, modifier = Modifier.testTag("run-stop")) { Text("Stop build") }
                if (r.group == RunGroup.ATTENTION) {
                    Button(onClick = builds::dismiss, enabled = !state.busy, modifier = Modifier.testTag("run-dismiss")) { Text("Got it") }
                }
            }
        }
        if (r.steps.isNotEmpty()) item(key = "steps") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Label("Plan · ${r.progress}", "run-steps")
                r.steps.forEach { Text((if (it.done) "✓ " else "○ ") + it.text, fontSize = 14.sp, color = if (it.done) Blueprint.colors.okText else Color.Unspecified) }
            }
        }
        if (state.events.isNotEmpty()) item(key = "log") { Label("Newest first", "run-log") }
        items(state.events.asReversed(), key = { "event-${it.seq}" }) { e ->
            Text(
                if (e.type == "permission") "Asked: ${e.text}" else e.text, fontSize = if (e.type == "assistant") 14.sp else 12.sp,
                fontFamily = if (e.type == "assistant") null else BlueprintFonts.mono, color = if (e.type == "error") Blueprint.colors.badText else Color.Unspecified,
            )
        }
    }
    if (confirmStop) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text("Stop this build?") },
            text = { Text("Claude stops where it is. What it has done stays on its branch; building again starts over.") },
            confirmButton = { TextButton(onClick = { confirmStop = false; builds.stop() }, modifier = Modifier.testTag("run-stop-confirm")) { Text("Stop") } },
            dismissButton = { TextButton(onClick = { confirmStop = false }, modifier = Modifier.testTag("run-stop-cancel")) { Text("Keep going") } },
        )
    }
}

/** A finished build's push: the agent's one line, the scan's or git's words, and what the user can do next. */
@Composable
private fun PushResultView(p: RunPush, busy: Boolean, onPush: () -> Unit) {
    val uri = LocalUriHandler.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(p.message, modifier = Modifier.testTag("run-push"), color = when (p.result) {
            PushResult.PUSHED -> Blueprint.colors.okText
            PushResult.PUSH_FAILED -> Blueprint.colors.badText
            PushResult.NOT_PUSHED -> Blueprint.colors.muted
        })
        p.detail?.let { d ->
            SelectionContainer { Text(d, fontFamily = BlueprintFonts.mono, fontSize = 12.sp, modifier = Modifier.testTag("run-push-detail")) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            p.prUrl?.let { url ->
                Button(onClick = { runCatching { uri.openUri(url) } }, modifier = Modifier.testTag("run-open-pr")) { Text("Open PR") }
            }
            p.action?.let { label ->
                Button(onClick = onPush, enabled = !busy, modifier = Modifier.testTag("run-push-action")) { Text(label) }
            }
        }
    }
}

@Composable
private fun Problem(text: String) = Text(text, color = Blueprint.colors.badText, fontSize = 13.sp, modifier = Modifier.testTag("builds-error"))

@Composable
private fun runColor(r: ClaudeRun): Color = when {
    r.asks.isNotEmpty() -> Blueprint.colors.warnText
    r.group == RunGroup.ATTENTION -> Blueprint.colors.badText
    r.status == RunStatus.DONE -> Blueprint.colors.okText
    else -> Blueprint.colors.muted
}

@Composable
private fun Label(text: String, tag: String) = SectionLabel(text, Modifier.testTag(tag))
