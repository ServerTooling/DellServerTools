package com.lilayam.dellservertools.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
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

/** The tray icon: a plain dot in the app's accent, so no image resource is needed. */
private object TrayDot : Painter() {
    override val intrinsicSize = Size(32f, 32f)
    override fun DrawScope.onDraw() = drawCircle(Color(0xFFD97757))
}

fun main() = application {
    val services = Services.open(AppDirs.default())
    val scope = rememberControllerScope()
    val tray = rememberTrayState()
    // The app's log for Grafana Loki: crash handler, sends after errors and every 15 minutes while it runs.
    remember { services.logs.install(scope) }
    // Claude "Needs you" alerts as tray notifications while the app runs (Android polls in the background instead).
    val alerts = remember {
        NeedsYouPoller(scope, hosts = { NeedsYouPoller.pairedHosts(services) }, notify = { a ->
            tray.sendNotification(Notification(a.title, a.text,
                if (a.kind == DesktopAlert.Kind.NEEDS_YOU) Notification.Type.Warning else Notification.Type.None))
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
            notify = { a -> tray.sendNotification(Notification(a.title, a.text, Notification.Type.Error)) })
    }
    DisposableEffect(runnerAlerts) {
        runnerAlerts.start()
        onDispose { runnerAlerts.stop() }
    }
    // Reminders: tray notifications while the app runs; ones missed while it was closed are announced at this start.
    DisposableEffect(Unit) {
        services.reminders.start(scope, notify = { a -> tray.sendNotification(Notification(a.title, a.text, Notification.Type.Info)) })
        onDispose { services.reminders.stop() }
    }
    var window by remember { mutableStateOf<ComposeWindow?>(null) }
    val windowState = rememberWindowState()
    val showWindow = {
        windowState.isMinimized = false
        window?.apply { isVisible = true; toFront(); requestFocus() }
    }
    if (SystemTray.isSupported()) {
        Tray(
            icon = TrayDot,
            state = tray,
            tooltip = "Dell Server Tools",
            // A click on a notification (or a double click on the icon): the last alert's session in the Claude app,
            // else its PC's Control Deck here.
            onAction = { if (!alerts.openLast()) showWindow() },
            menu = {
                Item("Open Dell Server Tools", onClick = { showWindow() })
                Item("Exit", onClick = ::exitApplication)
            },
        )
    }
    Window(onCloseRequest = ::exitApplication, state = windowState, title = "Dell Server Tools") {
        window = this.window
        val windowScope = rememberControllerScope()
        // Minimized, or behind another app's window: the deck keeps refreshing, but the tray must still announce.
        val shown = !windowState.isMinimized && LocalWindowInfo.current.isWindowFocused
        App(services, remember { UpdateController(windowScope) }, onExit = ::exitApplication, alerts = alerts,
            windowShown = shown)
    }
}
