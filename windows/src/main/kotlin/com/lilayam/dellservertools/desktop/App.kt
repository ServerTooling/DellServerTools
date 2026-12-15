package com.lilayam.dellservertools.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.desktop.claude.ClaudeAccess
import com.lilayam.dellservertools.desktop.claude.ClaudeDeckNavs
import com.lilayam.dellservertools.desktop.claude.ClaudeChatScreen
import com.lilayam.dellservertools.desktop.claude.ClaudeHostScreen
import com.lilayam.dellservertools.desktop.claude.LinuxPcEditScreen
import com.lilayam.dellservertools.desktop.runners.RunnersScreen

sealed interface Screen {
    data object Profiles : Screen
    data class Edit(val profileId: String?, val prefill: ServerProfile? = null, val notice: String? = null) : Screen
    /** [initialCommand], if given, is run once the SSH shell connects (Android's openShell). */
    data class Terminal(val profileId: String, val initialCommand: String? = null) : Screen
    data class IdracPreview(val profileId: String) : Screen
    data class Proxmox(val profileId: String) : Screen
    data class Runners(val profileId: String) : Screen
    /** Add (null) or edit a Linux PC running the claude-rc agent, pairing it. */
    data class LinuxPcEdit(val profileId: String?, val type: ServerType = ServerType.LINUX_CLAUDE) : Screen
    data class ClaudeHost(val profileId: String) : Screen
    data class Memory(val profileId: String, val open: String? = null) : Screen
    data class Search(val profileId: String) : Screen
    data object Reminders : Screen
    data object Logs : Screen
    /** Text handed to the app (Android's share target): saved as a memory on a paired Linux PC. */
    data class MemoryShare(val shared: com.lilayam.dellservertools.desktop.share.SharedText) : Screen
    data class Builds(val profileId: String, val runId: String? = null) : Screen
    /** [speak] opens it in speak mode (the deck's Speak buttons). */
    data class ClaudeChat(val profileId: String, val folder: String, val target: com.lilayam.dellservertools.core.claude.ChatTarget,
                          val speak: Boolean = false) : Screen
}

/** Navigation root. */
@Composable
fun App(
    services: Services,
    updates: com.lilayam.dellservertools.desktop.update.UpdateController? = null,
    /** The tray's Claude alerts; a click on one without a Remote Control link opens its PC's Control Deck. */
    alerts: com.lilayam.dellservertools.desktop.claude.NeedsYouPoller? = null,
    /** The window is on screen (not minimized or hidden); a deck nobody sees doesn't silence the tray. */
    windowShown: Boolean = true,
    /** Speak mode's engines for tests (scripted); null uses Windows speech. */
    speechForTests: (() -> Pair<com.lilayam.dellservertools.core.voice.SpeechIn, com.lilayam.dellservertools.core.voice.SpeechOut>)? = null,
    onExit: () -> Unit = {},
) {
    var screen by remember { mutableStateOf<Screen>(Screen.Profiles) }
    if (alerts != null) {
        val open by alerts.openRequest.collectAsState()
        LaunchedEffect(open) {
            open?.let { req -> openFromAlert(services, req, alerts, { screen }, { screen = it }) }
            alerts.consumeOpen()
        }
    }
    var notice by remember { mutableStateOf<String?>(null) }
    // Text from Send to, the tray or the command line: Remember this, wherever the user was.
    val shared by services.share.pending.collectAsState()
    LaunchedEffect(shared) {
        shared?.let { screen = Screen.MemoryShare(it); services.share.consume() }
    }
    val back = { notice = null; screen = Screen.Profiles }
    MaterialTheme {
        Surface {
            when (val s = screen) {
                Screen.Profiles -> ProfilesScreen(
                    services,
                    onAdd = { screen = Screen.Edit(null) },
                    onEdit = { id ->
                        val p = services.profile(id)
                        screen = if (p != null && p.isPaired) Screen.LinuxPcEdit(id, p.type) else Screen.Edit(id)
                    },
                    onOpen = { p ->
                        screen = when (p.type) {
                            ServerType.PROXMOX -> Screen.Proxmox(p.id)
                            // Unpaired: pair first.
                            ServerType.LINUX_CLAUDE -> if (ClaudeAccess.isPaired(services, p)) Screen.ClaudeHost(p.id) else Screen.LinuxPcEdit(p.id)
                            ServerType.RUNNER_MANAGER ->
                                if (ClaudeAccess.isPaired(services, p)) Screen.Runners(p.id) else Screen.LinuxPcEdit(p.id, p.type)
                            else -> Screen.Terminal(p.id)
                        }
                    },
                    onAddLinuxPc = { screen = Screen.LinuxPcEdit(null) },
                    onAddRunnerManager = { screen = Screen.LinuxPcEdit(null, ServerType.RUNNER_MANAGER) },
                    onReminders = { screen = Screen.Reminders },
                    onLogs = { screen = Screen.Logs },
                    notice = notice,
                    onDismissNotice = { notice = null },
                    onPreview = { screen = Screen.IdracPreview(it) },
                    onImport = { screen = Screen.Edit(it.profile.id.takeIf { _ -> it.existing }, it.profile.takeIf { _ -> !it.existing }, it.message) },
                    updates = updates,
                    onExit = onExit,
                )
                is Screen.Edit -> ProfileEditScreen(services, s.profileId, onDone = back, prefill = s.prefill, notice = s.notice)
                is Screen.Terminal -> services.profile(s.profileId)?.let { TerminalScreen(services, it, s.initialCommand, back) } ?: back()
                is Screen.IdracPreview -> services.profile(s.profileId)?.let { IdracPreviewScreen(services, it, back) } ?: back()
                is Screen.Proxmox -> services.profile(s.profileId)?.let {
                    ProxmoxScreen(services, it, back, onShell = { cmd -> screen = Screen.Terminal(it.id, cmd) }, onRunners = { screen = Screen.Runners(it.id) })
                } ?: back()
                is Screen.Runners -> services.profile(s.profileId)?.let {
                    if (it.type == ServerType.RUNNER_MANAGER) {
                        RunnersScreen(services, it, onBack = back, onEdit = { screen = Screen.LinuxPcEdit(it.id, it.type) })
                    } else {
                        RunnersScreen(services, it, onBack = { screen = Screen.Proxmox(s.profileId) })
                    }
                } ?: back()
                is Screen.LinuxPcEdit -> LinuxPcEditScreen(services, s.profileId, s.type) { message ->
                    val p = s.profileId?.let(services::profile) ?: services.profiles.value.lastOrNull()
                    // Just paired: straight to the PC; otherwise back to the list.
                    screen = when {
                        message == null || p == null -> Screen.Profiles
                        p.type == ServerType.LINUX_CLAUDE -> Screen.ClaudeHost(p.id)
                        p.type == ServerType.RUNNER_MANAGER -> Screen.Runners(p.id)
                        else -> Screen.Profiles
                    }
                }
                is Screen.ClaudeHost -> services.profile(s.profileId)?.let { p ->
                    ClaudeHostScreen(services, p, back, onEdit = { screen = Screen.LinuxPcEdit(p.id) }, alerts = alerts,
                        windowShown = windowShown,
                        onMemory = { screen = Screen.Memory(p.id) },
                        onBuilds = { run -> screen = Screen.Builds(p.id, run) },
                        onSearch = { screen = Screen.Search(p.id) },
                        onChat = { folder, target ->
                            screen = Screen.ClaudeChat(p.id, folder, target, com.lilayam.dellservertools.desktop.claude.SpeakNext.take())
                        })
                } ?: back()
                is Screen.Builds -> services.profile(s.profileId)?.let { p ->
                    com.lilayam.dellservertools.desktop.claude.BuildsScreen(services, p, s.runId, onBack = { screen = Screen.ClaudeHost(p.id) })
                } ?: back()
                is Screen.Memory -> services.profile(s.profileId)?.let { p ->
                    com.lilayam.dellservertools.desktop.claude.MemoryScreen(services, p, onBack = { screen = Screen.ClaudeHost(p.id) }, openNote = s.open)
                } ?: back()
                is Screen.MemoryShare -> com.lilayam.dellservertools.desktop.claude.MemoryShareScreen(services, s.shared) { msg ->
                    screen = Screen.Profiles
                    notice = msg
                }
                Screen.Logs -> com.lilayam.dellservertools.desktop.logs.LogsScreen(services, onBack = back)
                Screen.Reminders -> com.lilayam.dellservertools.desktop.reminders.RemindersScreen(services.reminders, onBack = back)
                is Screen.Search -> services.profile(s.profileId)?.let { p ->
                    com.lilayam.dellservertools.desktop.claude.SearchScreen(services, p, onBack = { screen = Screen.ClaudeHost(p.id) },
                        onOpenChat = { folder, session -> screen = Screen.ClaudeChat(p.id, folder, com.lilayam.dellservertools.core.claude.ChatTarget.Session(session)) },
                        onOpenNote = { name -> screen = Screen.Memory(p.id, name) })
                } ?: back()
                is Screen.ClaudeChat -> services.profile(s.profileId)?.let { p ->
                    ClaudeChatScreen(services, p, s.folder, s.target, onBack = { screen = Screen.ClaudeHost(p.id) },
                        onEdit = { screen = Screen.LinuxPcEdit(p.id) }, speak = s.speak, speech = speechForTests)
                } ?: back()
            }
        }
    }
}

/**
 * A click on a tray alert: the PC's Control Deck at its Now page first (back from a chat or Builds goes there), then,
 * for an alert about one session, what [AlertRouting] finds: its in-app chat, its build or its Remote Control link in
 * the browser. Anything else, or any failure, leaves the deck showing. Never starts or takes over a session.
 */
private suspend fun openFromAlert(
    services: Services,
    req: com.lilayam.dellservertools.desktop.claude.NeedsYouPoller.OpenRequest,
    alerts: com.lilayam.dellservertools.desktop.claude.NeedsYouPoller,
    current: () -> Screen,
    show: (Screen) -> Unit,
) {
    val p = services.profile(req.profileId) ?: return
    val deck = Screen.ClaudeHost(p.id)
    ClaudeDeckNavs.of(p.id).select(com.lilayam.dellservertools.core.claude.DeckPage.NOW)
    show(deck)
    val client = ClaudeAccess.client(services, p)
    val ref = req.ref
    if (ref == null || client == null) return
    val target = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        com.lilayam.dellservertools.core.claude.AlertRouting.open(client, ref)
    }
    // The user went elsewhere while the PC answered: leave them there.
    if (current() != deck) return
    when (target) {
        com.lilayam.dellservertools.core.claude.AlertOpen.Deck -> return
        is com.lilayam.dellservertools.core.claude.AlertOpen.Chat ->
            show(Screen.ClaudeChat(p.id, target.folder, com.lilayam.dellservertools.core.claude.ChatTarget.Chat(target.chatId)))
        is com.lilayam.dellservertools.core.claude.AlertOpen.Build -> show(Screen.Builds(p.id, target.runId))
        is com.lilayam.dellservertools.core.claude.AlertOpen.Link -> if (!ExternalLinks.open(target.url)) return
    }
    alerts.opened(p.id, ref.sessionId)
}
