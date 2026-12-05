package com.lilayam.dellservertools.desktop.guests

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.lilayam.dellservertools.core.proxmox.ProxmoxClient
import com.lilayam.dellservertools.desktop.rememberControllerScope

/**
 * The guest screens (detail, create CT/VM, edit, clone, restore) of one connected Proxmox VE server, starting at
 * [first]. Leaving the first one calls [onExit]. [onResourcesChanged] lets the caller refresh its guest list.
 */
@Composable
fun GuestsHost(
    client: ProxmoxClient,
    first: GuestRoute,
    onExit: () -> Unit,
    openShell: ((String) -> Unit)? = null,
    openTool: ((com.lilayam.dellservertools.desktop.node.PveTool) -> Unit)? = null,
    onResourcesChanged: () -> Unit = {},
    pollMs: Long = 1_000,
) {
    val scope = rememberControllerScope()
    val controller = remember(client) { GuestsController(scope, { client }, pollMs, onResourcesChanged) }
    val env = remember(controller) { GuestEnv(controller, GuestNav(first, onExit)).also { it.openShell = openShell; it.openTool = openTool } }
    LaunchedEffect(controller) { controller.refreshResources() }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f)) {
            when (val r = env.servers.current) {
                is GuestRoute.Guest -> GuestScreen(r, env)
                is GuestRoute.CreateCt -> CreateCtScreen(r.node, env)
                is GuestRoute.CreateVm -> CreateVmScreen(r.node, env)
                is GuestRoute.EditGuest -> EditGuestScreen(r, env)
                is GuestRoute.CloneGuest -> CloneGuestScreen(r, env)
                is GuestRoute.Restore -> RestoreScreen(r, env)
                null -> Unit
            }
        }
        env.message?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth().padding(8.dp).testTag("guestMessage"))
        }
    }
}
