package com.lilayam.dellservertools.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.loadImageBitmap
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.window.rememberTrayState
import androidx.compose.ui.window.rememberWindowState
import com.lilayam.dellservertools.desktop.claude.DesktopAlert
import com.lilayam.dellservertools.desktop.claude.NeedsYouPoller
import com.lilayam.dellservertools.desktop.update.UpdateController
import androidx.compose.ui.window.application
import com.lilayam.dellservertools.desktop.storage.AppDirs
import java.awt.SystemTray

/**
 * The app icon for the window, taskbar and tray: the paper tile on Windows, the amber one on Ubuntu (design/icons).
 * A missing resource falls back to a plain dot in the app's accent rather than failing the start.
 */
internal fun appIcon(linux: Boolean = com.lilayam.dellservertools.desktop.linux.LinuxInstall.isLinux): Painter {
    val name = if (linux) "icons/benchyard-linux.png" else "icons/benchyard-windows.png"
    return runCatching {
        Thread.currentThread().contextClassLoader.getResourceAsStream(name)!!.use { BitmapPainter(loadImageBitmap(it)) }
    }.getOrElse { FallbackDot }
}

private object FallbackDot : Painter() {
    override val intrinsicSize = Size(32f, 32f)
    override fun DrawScope.onDraw() = drawCircle(Color(0xFFF0C66E))
}

fun main(args: Array<String>) {
    // The JVM keeps a failed lookup for 10 s, which outlasts the retries of a request made just as the PC wakes or
    // Wi-Fi comes back (core/NetRetry); 1 s lets the later tries ask again. Must be set before the first lookup.
    java.security.Security.setProperty("networkaddress.cache.negative.ttl", "1")
    val services = Services.open(AppDirs.default())
    val shared = com.lilayam.dellservertools.desktop.share.ShareInbox.fromArgs(args.toList())
    // One copy only: a second start (Explorer's Send to while the app is open) hands its text over and exits.
    val woken = com.lilayam.dellservertools.desktop.reminders.TaskSchedulerWake.WAKE_ARG in args
    if (!services.share.acquireSingleInstance()) {
        // Task Scheduler's wake-up while the app already runs: it announces the reminder itself, nothing to hand over.
        if (!woken) services.share.post(shared)
        return
    }
    shared?.let(services.share::offer)
    // The "Send to > Claude memory" entry, Windows' stand-in for Android's share sheet (installed copies only).
    Thread { com.lilayam.dellservertools.desktop.share.SendToShortcut.ensure(services.dataDir ?: AppDirs.default()) }.apply { isDaemon = true }.start()
    // Linux: the app menu entry and the file managers' "Claude memory" entries (installed copies only).
    Thread { com.lilayam.dellservertools.desktop.linux.LinuxInstall.ensureIntegration() }.apply { isDaemon = true }.start()
    runApp(services, woken)
}

private fun runApp(services: Services, woken: Boolean) = application {
    val scope = rememberControllerScope()
    val tray = rememberTrayState()
    // What a click on a notification does (set once the alerts and the window exist below).
    val openFromNotification = remember { java.util.concurrent.atomic.AtomicReference<() -> Unit>({}) }
    val linuxNotify = remember {
        if (com.lilayam.dellservertools.desktop.linux.LinuxInstall.isLinux)
            com.lilayam.dellservertools.desktop.linux.LinuxNotify(onOpen = { java.awt.EventQueue.invokeLater { openFromNotification.get()() } })
        else null
    }
    // A notification: notify-send on Linux (GNOME shows no tray notifications), the tray elsewhere.
    fun notify(title: String, text: String, type: Notification.Type) {
        if (linuxNotify == null) return tray.sendNotification(Notification(title, text, type))
        linuxNotify.show(title, text, when (type) {
            Notification.Type.Error, Notification.Type.Warning -> com.lilayam.dellservertools.desktop.linux.LinuxNotify.Urgency.CRITICAL
            else -> com.lilayam.dellservertools.desktop.linux.LinuxNotify.Urgency.NORMAL
        })
    }
    // The app's log for Grafana Loki: crash handler, sends after errors and every 15 minutes while it runs.
    remember { services.logs.install(scope) }
    // Claude "Needs you" alerts as tray notifications while the app runs (Android polls in the background instead).
    val alerts = remember {
        NeedsYouPoller(scope, hosts = { NeedsYouPoller.pairedHosts(services) }, notify = { a ->
            notify(a.title, a.text, if (a.kind == DesktopAlert.Kind.NEEDS_YOU) Notification.Type.Warning else Notification.Type.None)
        })
    }
    DisposableEffect(alerts) {
        alerts.start()
        onDispose { alerts.stop() }
    }
    // Runner failures (a runner or the runners service newly failing) the same way, for Proxmox hosts with pve-runners.
    val runnerAlerts = remember {
        com.lilayam.dellservertools.desktop.runners.RunnerFailurePoller(scope, services.runnerWatch,
            hosts = { com.lilayam.dellservertools.desktop.runners.RunnerFailurePoller.hosts(services, services.runnerWatch) },
            notify = { a -> notify(a.title, a.text, Notification.Type.Error) })
    }
    DisposableEffect(runnerAlerts) {
        runnerAlerts.start()
        onDispose { runnerAlerts.stop() }
    }
    // Reminders: tray notifications while the app runs; ones missed while it was closed are announced at this start.
    DisposableEffect(Unit) {
        services.reminders.start(scope, notify = { a -> notify(a.title, a.text, Notification.Type.Info) },
            woken = woken)
        onDispose { services.reminders.stop() }
    }
    // App updates: checked at start and every few hours while the app sits in the tray; news goes to the tray.
    val updates = remember {
        UpdateController(scope, announce = { notify("Benchyard", it, Notification.Type.Info) })
    }
    LaunchedEffect(updates) { updates.startPeriodic() }
    var window by remember { mutableStateOf<ComposeWindow?>(null) }
    // Started by Task Scheduler for a reminder: the tray notification is the point, the window stays minimized.
    val windowState = rememberWindowState(isMinimized = woken)
    val showWindow = {
        windowState.isMinimized = false
        window?.apply { isVisible = true; toFront(); requestFocus() }
    }
    openFromNotification.set { if (!alerts.openLast()) showWindow() }
    // Text a second copy handed over (Send to while the app runs): show the window with Remember this.
    LaunchedEffect(Unit) { services.share.watch(scope) { java.awt.EventQueue.invokeLater { showWindow() } } }
    val icon = remember { appIcon() }
    if (SystemTray.isSupported()) {
        Tray(
            icon = icon,
            state = tray,
            tooltip = "Benchyard",
            // A click on a notification (or a double click on the icon): the last alert's session in the Claude app,
            // else its PC's Control Deck here.
            onAction = { if (!alerts.openLast()) showWindow() },
            menu = {
                Item("Open Benchyard", onClick = { showWindow() })
                // Windows' stand-in for sharing text to the app: what's on the clipboard, as a Claude memory.
                Item("Remember clipboard text", onClick = {
                    clipboardText()?.let { services.share.offer(com.lilayam.dellservertools.desktop.share.SharedText(it)) }
                    showWindow()
                })
                Item("Check for updates", onClick = { updates.checkNow(fromTray = true) })
                Item("Exit", onClick = ::exitApplication)
            },
        )
    }
    Window(onCloseRequest = ::exitApplication, state = windowState, title = "Benchyard", icon = icon) {
        window = this.window
        // Minimized, or behind another app's window: the deck keeps refreshing, but the tray must still announce.
        val shown = !windowState.isMinimized && LocalWindowInfo.current.isWindowFocused
        App(services, updates, onExit = ::exitApplication, alerts = alerts,
            windowShown = shown)
    }
}

/** The clipboard's text, or null when it holds none (an image, files, nothing). */
private fun clipboardText(): String? = runCatching {
    java.awt.Toolkit.getDefaultToolkit().systemClipboard.getData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String
}.getOrNull()?.takeIf { it.isNotBlank() }
