package com.lilayam.dellservertools.desktop.node

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.lilayam.dellservertools.core.proxmox.FirewallScope
import com.lilayam.dellservertools.core.proxmox.GuestType

/** The node-level screens Android reaches through its Screen routes; one stack of them sits over the Proxmox screen. */
sealed interface PveTool {
    data object BackupJobs : PveTool
    data class BackupJobEdit(val id: String?) : PveTool
    data class Firewall(val scope: FirewallScope) : PveTool
    data class Graphs(
        val node: String,
        val title: String,
        val guestType: GuestType? = null,
        val vmid: Int? = null,
        val storage: String? = null,
    ) : PveTool
    data class NodeDisks(val node: String) : PveTool
    data class NodeSystem(val node: String) : PveTool
    data object Permissions : PveTool
    data class Storage(val node: String, val storage: String) : PveTool
    data class StorageForm(val node: String, val storage: String?) : PveTool
    data class Prune(val node: String, val storage: String) : PveTool
    data class Shell(val node: String, val vmid: Int?, val title: String, val initialCommand: String? = null) : PveTool
    data class Vnc(val node: String, val vmid: Int, val name: String) : PveTool
}

/** Navigation of the tool stack: [open] pushes a screen, [back] pops (leaving the tools when the stack is empty). */
class ToolNav(val open: (PveTool) -> Unit, val back: () -> Unit)

/** Open tool stack, kept by the Proxmox screen so its launcher bar and the host share it. */
class ToolStack {
    var stack by mutableStateOf(listOf<PveTool>())
        private set

    val current: PveTool? get() = stack.lastOrNull()
    fun open(tool: PveTool) { stack = stack + tool }
    fun back() { stack = stack.dropLast(1) }
    fun close() { stack = emptyList() }
}

@Composable
fun rememberToolStack() = remember { ToolStack() }

/** Entry points to the node tools, shown on the Proxmox screen. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NodeToolsBar(tools: ToolStack, nodes: List<String>) {
    val node = nodes.firstOrNull()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(onClick = { tools.open(PveTool.BackupJobs) }, modifier = Modifier.testTag("open-backup-jobs")) { Text("Backup jobs") }
        OutlinedButton(onClick = { tools.open(PveTool.Firewall(FirewallScope())) }, modifier = Modifier.testTag("open-firewall")) { Text("Datacenter firewall") }
        OutlinedButton(onClick = { tools.open(PveTool.Permissions) }, modifier = Modifier.testTag("open-permissions")) { Text("Permissions") }
        if (node != null) {
            OutlinedButton(onClick = { tools.open(PveTool.Graphs(node, "Node $node")) }, modifier = Modifier.testTag("open-graphs")) { Text("Graphs") }
            OutlinedButton(onClick = { tools.open(PveTool.NodeDisks(node)) }, modifier = Modifier.testTag("open-node-disks")) { Text("Disks and certificates") }
            OutlinedButton(onClick = { tools.open(PveTool.Shell(node, null, "Node $node")) }, modifier = Modifier.testTag("open-node-shell")) { Text("Node shell") }
            OutlinedButton(onClick = { tools.open(PveTool.NodeSystem(node)) }, modifier = Modifier.testTag("open-node-system")) { Text("System") }
            OutlinedButton(onClick = { tools.open(PveTool.Firewall(FirewallScope(node = node))) }, modifier = Modifier.testTag("open-node-firewall")) { Text("Node firewall") }
        }
    }
}

/** Shows the top of [tools]; [onSshCommand] runs a command in the profile's SSH terminal (Android's openShell). */
@Composable
fun NodeToolsHost(wb: NodeWorkbench, tools: ToolStack, onSshCommand: (String) -> Unit = {}) {
    val tool = tools.current ?: return
    val nav = ToolNav(tools::open, tools::back)
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (tool) {
            PveTool.BackupJobs -> BackupJobsScreen(wb, nav)
            is PveTool.BackupJobEdit -> BackupJobFormScreen(wb, tool.id, nav)
            is PveTool.Firewall -> FirewallScreen(wb, tool.scope, nav)
            is PveTool.Graphs -> GraphsScreen(wb, tool, nav)
            is PveTool.NodeDisks -> NodeDisksScreen(wb, tool.node, nav)
            is PveTool.NodeSystem -> NodeSystemScreen(wb, tool.node, nav, onSshCommand)
            PveTool.Permissions -> PermissionsScreen(wb, nav)
            is PveTool.Storage -> StorageScreen(wb, tool, nav)
            is PveTool.StorageForm -> StorageFormScreen(wb, tool, nav)
            is PveTool.Prune -> PruneScreen(wb, tool, nav)
            is PveTool.Shell -> ProxmoxShellScreen(wb, tool, nav)
            is PveTool.Vnc -> VncScreen(wb, tool, nav)
        }
    }
}

/** Per-guest entries: graphs, firewall, the container console (termproxy) and the VM screen (VNC). */
@Composable
fun GuestToolButtons(guest: com.lilayam.dellservertools.core.proxmox.ClusterResource, tools: ToolStack) {
    val type = guest.guestType ?: return
    val vmid = guest.vmid ?: return
    val title = "${type.label} $vmid ${guest.name}"
    OutlinedButton(
        onClick = { tools.open(PveTool.Graphs(guest.node, title, type, vmid)) },
        modifier = Modifier.testTag("graphs:$vmid"),
    ) { Text("Graphs") }
    OutlinedButton(
        onClick = { tools.open(PveTool.Firewall(FirewallScope(node = guest.node, type = type, vmid = vmid))) },
        modifier = Modifier.testTag("firewall:$vmid"),
    ) { Text("Firewall") }
    if (type == GuestType.LXC) {
        OutlinedButton(
            onClick = { tools.open(PveTool.Shell(guest.node, vmid, title)) },
            enabled = guest.isRunning,
            modifier = Modifier.testTag("shell:$vmid"),
        ) { Text("Console") }
    } else {
        OutlinedButton(
            onClick = { tools.open(PveTool.Vnc(guest.node, vmid, guest.name)) },
            enabled = guest.isRunning,
            modifier = Modifier.testTag("vnc:$vmid"),
        ) { Text("Screen") }
    }
}
