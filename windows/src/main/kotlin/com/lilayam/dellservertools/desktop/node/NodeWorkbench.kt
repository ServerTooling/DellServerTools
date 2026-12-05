package com.lilayam.dellservertools.desktop.node

import com.lilayam.dellservertools.core.proxmox.ClusterResource
import com.lilayam.dellservertools.core.proxmox.ProxmoxClient
import com.lilayam.dellservertools.core.proxmox.TermProxySession
import com.lilayam.dellservertools.core.vnc.WebSocket
import com.lilayam.dellservertools.core.vnc.WebSocketRefused
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class WorkbenchState(
    /** Label of the action currently running, e.g. "Back up now (job x)". */
    val busy: String? = null,
    /** Node and UPID of the task behind [busy], once the server has started it, so it can be stopped. */
    val busyTask: Pair<String, String>? = null,
    val message: String? = null,
)

/**
 * The server-calling half of Android's ProxmoxViewModel that the node-level screens (backup jobs, firewall, graphs,
 * disks, system, permissions, storage, shell, VNC) share: one-shot reads ([fetch]), actions that start a task which is
 * followed in the busy bar ([task], [change]) and the WebSocket openers. It reuses the connected client of
 * [com.lilayam.dellservertools.desktop.ProxmoxController]; [client] and [resources] are read when needed.
 */
class NodeWorkbench(
    private val scope: CoroutineScope,
    private val client: () -> ProxmoxClient?,
    private val resources: () -> List<ClusterResource> = { emptyList() },
    /** Reloads the resource list after an action (the controller's refresh). */
    private val refreshResources: () -> Unit = {},
    private val pollMs: Long = 1_000,
    /** After a certificate change: reconnects once pveproxy is back, trusting the given fingerprint (Android's vm.reconnectWithCertificate). */
    private val reconnectWithCertificate: (String?) -> Unit = {},
) {
    private val _state = MutableStateFlow(WorkbenchState())
    val state: StateFlow<WorkbenchState> = _state.asStateFlow()

    val connected: Boolean get() = client() != null
    fun nodes(): List<String> = resources().filter { it.type == "node" }.map { it.node }
    fun guests(): List<ClusterResource> =
        resources().filter { it.guestType != null && it.vmid != null && !it.template }.sortedBy { it.vmid }

    fun reconnectWithCertificate(fingerprint: String?) = reconnectWithCertificate.invoke(fingerprint)

    /** The cluster resources as last loaded (for pickers of nodes, guests and storages). */
    fun resourceList(): List<ClusterResource> = resources()

    fun clearMessage() = _state.update { it.copy(message = null) }
    fun showMessage(text: String) = _state.update { it.copy(message = text) }

    /** Runs one server call off the UI thread for a screen that keeps the result itself. */
    suspend fun <T> fetch(block: (ProxmoxClient) -> T): Result<T> {
        val c = client() ?: return Result.failure(IllegalStateException("Not connected"))
        return withContext(Dispatchers.IO) { runCatching { block(c) } }
            .recoverCatching { e -> throw IllegalStateException(describe(e), e) }
    }

    /** An action that starts a server task (its UPID), followed in the busy bar; [onDone] runs on success. */
    fun task(label: String, node: String, onDone: () -> Unit = {}, start: (ProxmoxClient) -> String?) =
        runTask(label, node, onDone, start = start)

    /** A configuration change that takes effect at once (no task), shown in the busy bar; [onDone] runs on success. */
    fun change(label: String, onDone: () -> Unit = {}, block: (ProxmoxClient) -> Unit) =
        runTask(label, "", onDone) { c ->
            block(c)
            null
        }

    fun runTask(
        label: String,
        node: String,
        afterDone: (() -> Unit)? = null,
        waitMs: Long = TASK_WAIT_MS,
        start: (ProxmoxClient) -> String?,
    ) {
        val c = client() ?: return
        if (_state.value.busy != null) {
            _state.update { it.copy(message = "Wait for \"${it.busy}\" to finish") }
            return
        }
        _state.update { it.copy(busy = label) }
        scope.launch(Dispatchers.IO) {
            val outcome = runCatching {
                val upid = start(c)
                if (upid.isNullOrBlank() || !upid.startsWith("UPID:")) return@runCatching "done"
                _state.update { it.copy(busyTask = node to upid) }
                val deadline = System.currentTimeMillis() + waitMs
                while (System.currentTimeMillis() < deadline) {
                    val status = c.taskStatus(node, upid)
                    if (!status.running) return@runCatching status.exitStatus ?: "OK"
                    delay(pollMs)
                }
                "still running (see Tasks)"
            }
            val message = outcome.fold(
                { exit -> if (exit == "OK" || exit == "done") "$label: done" else "$label: $exit" },
                { e -> "$label failed: ${describe(e)}" },
            )
            _state.update { it.copy(busy = null, busyTask = null, message = message) }
            refreshResources()
            if (outcome.getOrNull()?.let { it == "OK" || it == "done" } == true) afterDone?.invoke()
        }
    }

    /** Asks the server to stop a task; the one [WorkbenchState.busy] follows then ends with its error status. */
    fun stopTask(node: String, upid: String, onDone: () -> Unit = {}) {
        val c = client() ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { c.stopTask(node, upid) }
                .onFailure { e -> _state.update { it.copy(message = "Stop task failed: ${describe(e)}") } }
            onDone()
        }
    }

    /** A node command (reboot/shutdown); the connection drops afterwards. */
    fun nodeCommand(node: String, command: String, label: String) {
        val c = client() ?: return
        _state.update { it.copy(busy = label) }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.nodeCommand(node, command) }
            _state.update {
                it.copy(
                    busy = null,
                    message = result.fold({ "$label: sent. The connection will drop." }, { e -> "$label failed: ${describe(e)}" }),
                )
            }
        }
    }

    /** A VM's screen: a fresh VNC ticket, then its WebSocket. Returns the socket and the VNC password (the ticket). */
    fun openVnc(node: String, vmid: Int): Pair<WebSocket, String> = withRenewedLogin { c ->
        val ticket = c.vncProxy(node, vmid)
        c.openVncWebSocket(node, vmid, ticket) to ticket.ticket
    }

    /** The node's shell ([vmid] null) or a container's console the way the web UI's xterm.js opens it. */
    fun openTerminal(node: String, vmid: Int?): TermProxySession = withRenewedLogin { c ->
        val ticket = c.termProxy(node, vmid)
        TermProxySession(c.openTermWebSocket(node, vmid, ticket), ticket)
    }

    /** Runs [open], renewing a login that expired since the last call once (the WebSocket answers 401). */
    private fun <T> withRenewedLogin(open: (ProxmoxClient) -> T): T {
        val c = client() ?: throw IllegalStateException("Not connected")
        return try {
            open(c)
        } catch (e: WebSocketRefused) {
            if (e.code != 401 || !c.canRenewLogin) throw e
            c.login()
            open(c)
        }
    }

    companion object {
        const val TASK_WAIT_MS = 5 * 60 * 1000L

        fun describe(e: Throwable): String {
            val causes = generateSequence(e) { it.cause }.toList()
            return when {
                causes.any { it is UnknownHostException } -> "Unknown host. Check the address."
                causes.any { it is SocketTimeoutException } -> "Timed out. Is this PC on the same network as the server?"
                causes.any { it is NoRouteToHostException } -> "No route to the server. Check the network / VPN."
                causes.any { it is ConnectException } -> "Connection refused. Is the web UI port (usually 8006) right?"
                else -> e.message ?: e.javaClass.simpleName
            }
        }
    }
}
