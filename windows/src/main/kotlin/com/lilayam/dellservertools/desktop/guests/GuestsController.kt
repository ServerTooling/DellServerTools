package com.lilayam.dellservertools.desktop.guests

import com.lilayam.dellservertools.core.proxmox.BackupJobForm
import com.lilayam.dellservertools.core.proxmox.CloneRequest
import com.lilayam.dellservertools.core.proxmox.ClusterResource
import com.lilayam.dellservertools.core.proxmox.GuestAddress
import com.lilayam.dellservertools.core.proxmox.GuestEdit
import com.lilayam.dellservertools.core.proxmox.GuestNetwork
import com.lilayam.dellservertools.core.proxmox.GuestStatus
import com.lilayam.dellservertools.core.proxmox.GuestType
import com.lilayam.dellservertools.core.proxmox.LxcRequest
import com.lilayam.dellservertools.core.proxmox.MoveDiskRequest
import com.lilayam.dellservertools.core.proxmox.ProxmoxClient
import com.lilayam.dellservertools.core.proxmox.RestoreRequest
import com.lilayam.dellservertools.core.proxmox.Snapshot
import com.lilayam.dellservertools.core.proxmox.StorageVolume
import com.lilayam.dellservertools.core.proxmox.TemplateFile
import com.lilayam.dellservertools.core.proxmox.VmRequest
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

data class GuestDetail(
    val node: String,
    val type: GuestType,
    val vmid: Int,
    val status: GuestStatus? = null,
    val config: List<Pair<String, String>> = emptyList(),
    val snapshots: List<Snapshot> = emptyList(),
    /** Addresses the running guest reports; empty when it is stopped or can't tell (no QEMU guest agent). */
    val addresses: List<GuestAddress> = emptyList(),
)

/** Backup archives on every backup storage of a node, for the restore screen. */
data class BackupList(
    val node: String,
    val loading: Boolean = true,
    val volumes: List<StorageVolume> = emptyList(),
    val error: String? = null,
)

/** What the create forms need: templates/ISOs, storages, bridges and the next free id. */
data class GuestCreateOptions(
    val node: String,
    val loading: Boolean = true,
    val nextVmid: Int = 100,
    val ctStorages: List<String> = emptyList(),
    val vmStorages: List<String> = emptyList(),
    val templateStorages: List<String> = emptyList(),
    val templates: List<TemplateFile> = emptyList(),
    val isoStorages: List<String> = emptyList(),
    val isos: List<TemplateFile> = emptyList(),
    val bridges: List<String> = emptyList(),
    val error: String? = null,
)

data class GuestsState(
    val resources: List<ClusterResource> = emptyList(),
    val guest: GuestDetail? = null,
    val createOptions: GuestCreateOptions? = null,
    val backups: BackupList? = null,
    /** Label of the action currently running, e.g. "Shutdown VM 100". */
    val busy: String? = null,
    /** Node and UPID of the task behind [busy], once the server has started it, so it can be stopped. */
    val busyTask: Pair<String, String>? = null,
    val message: String? = null,
    val error: String? = null,
)

/**
 * Guest detail, actions and the create/edit/clone/restore forms of one connected Proxmox VE server: the desktop
 * counterpart of the guest part of the Android ProxmoxViewModel, with the same labels, task following and params.
 */
class GuestsController(
    private val scope: CoroutineScope,
    private val clientProvider: () -> ProxmoxClient?,
    private val pollMs: Long = 1_000,
    /** Called after anything that changes the guest list, so the caller's list can refresh too. */
    private val onResourcesChanged: () -> Unit = {},
) {
    private val _state = MutableStateFlow(GuestsState())
    val state: StateFlow<GuestsState> = _state.asStateFlow()

    private val client get() = clientProvider()

    fun refreshResources() {
        val c = client ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { c.resources() }
                .onSuccess { r -> _state.update { it.copy(resources = r) }; onResourcesChanged() }
                .onFailure { e -> _state.update { it.copy(error = describe(e)) } }
        }
    }

    fun loadGuest(node: String, type: GuestType, vmid: Int, full: Boolean = true) {
        val c = client ?: return
        val current = _state.value.guest
        if (current?.vmid != vmid || current.node != node) {
            _state.update { it.copy(guest = GuestDetail(node, type, vmid)) }
        }
        scope.launch(Dispatchers.IO) {
            runCatching {
                val status = c.guestStatus(node, type, vmid)
                val previous = _state.value.guest?.takeIf { it.vmid == vmid && it.node == node }
                // A lock means a task (clone, restore, ...) is still writing the config; read it until the lock is gone.
                val reread = full || status.lock != null || previous?.status?.lock != null
                val config = if (reread || previous == null) c.guestConfig(node, type, vmid) else previous.config
                val snapshots = if (reread || previous == null) {
                    runCatching { c.snapshots(node, type, vmid) }.getOrDefault(emptyList())
                } else {
                    previous.snapshots
                }
                // Re-read on every refresh: a container that just started gets its DHCP lease seconds later.
                val canAsk = status.isRunning && (type == GuestType.LXC || GuestNetwork.agentEnabled(config))
                val addresses = if (canAsk) runCatching { c.guestAddresses(node, type, vmid) }.getOrDefault(emptyList()) else emptyList()
                GuestDetail(node, type, vmid, status, config, snapshots, addresses)
            }.onSuccess { detail ->
                _state.update { if (it.guest?.vmid == vmid && it.guest.node == node) it.copy(guest = detail) else it }
            }.onFailure { e -> _state.update { it.copy(error = describe(e)) } }
        }
    }

    // ------------------------------------------------------------ actions

    fun guestAction(node: String, type: GuestType, vmid: Int, action: String, label: String) =
        runTask(label, node, refreshGuest = Triple(node, type, vmid)) { c -> c.guestAction(node, type, vmid, action) }

    /** Stops a VM and starts it again, so config changes that wait for a fresh start (boot order) apply. */
    fun stopAndStart(node: String, vmid: Int) =
        runTask("Stop VM $vmid", node, Triple(node, GuestType.QEMU, vmid), afterDone = {
            guestAction(node, GuestType.QEMU, vmid, "start", "Start VM $vmid")
        }) { c -> c.guestAction(node, GuestType.QEMU, vmid, "stop") }

    fun createSnapshot(node: String, type: GuestType, vmid: Int, name: String, description: String, withRam: Boolean = false) =
        runTask("Snapshot \"$name\"", node, refreshGuest = Triple(node, type, vmid)) { c ->
            c.createSnapshot(node, type, vmid, name, description, withRam)
        }

    /** Saves a running VM's memory to disk and stops it; Start resumes it. */
    fun hibernate(node: String, vmid: Int) =
        runTask("Hibernate VM $vmid", node, Triple(node, GuestType.QEMU, vmid)) { c -> c.hibernate(node, vmid) }

    fun moveDisk(node: String, vmid: Int, request: MoveDiskRequest) =
        runTask("Move ${request.disk} of ${request.type.label} $vmid to ${request.storage}", node, Triple(node, request.type, vmid)) { c ->
            c.moveDisk(node, vmid, request)
        }

    fun convertToTemplate(node: String, type: GuestType, vmid: Int) =
        runTask("Convert ${type.label} $vmid to a template", node, Triple(node, type, vmid)) { c ->
            c.convertToTemplate(node, type, vmid)
        }

    /** Asks the server to stop a task; the one [busy] follows then ends with its error status. */
    fun stopTask(node: String, upid: String, onDone: () -> Unit = {}) {
        val c = client ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { c.stopTask(node, upid) }
                .onFailure { e -> _state.update { it.copy(message = "Stop task failed: ${describe(e)}") } }
            onDone()
        }
    }

    fun rollbackSnapshot(node: String, type: GuestType, vmid: Int, name: String) =
        runTask("Roll back to \"$name\"", node, refreshGuest = Triple(node, type, vmid)) { c ->
            c.rollbackSnapshot(node, type, vmid, name)
        }

    fun deleteSnapshot(node: String, type: GuestType, vmid: Int, name: String) =
        runTask("Delete snapshot \"$name\"", node, refreshGuest = Triple(node, type, vmid)) { c ->
            c.deleteSnapshot(node, type, vmid, name)
        }

    fun backup(node: String, type: GuestType, vmid: Int, storage: String?) =
        runTask("Backup ${type.label} $vmid", node, refreshGuest = Triple(node, type, vmid)) { c ->
            c.backup(node, vmid, storage)
        }

    /** Runs one server call off the UI thread for a screen that keeps the result itself. */
    suspend fun <T> fetch(block: (ProxmoxClient) -> T): Result<T> {
        val c = client ?: return Result.failure(IllegalStateException("Not connected"))
        return withContext(Dispatchers.IO) { runCatching { block(c) } }
            .recoverCatching { e -> throw IllegalStateException(describe(e), e) }
    }

    // ------------------------------------------------------------ restore

    fun loadBackups(node: String) {
        val c = client ?: return
        if (_state.value.backups?.node != node) _state.update { it.copy(backups = BackupList(node)) }
        scope.launch(Dispatchers.IO) {
            runCatching {
                val storages = c.storage(node).filter { it.active && it.holds("backup") }
                // One unreadable storage (e.g. an offline PBS) shouldn't hide the backups on the others.
                val results = storages.map { s -> runCatching { c.backups(node, s.storage) } }
                val volumes = results.flatMap { it.getOrDefault(emptyList()) }.sortedByDescending { it.ctime ?: 0L }
                val error = results.firstNotNullOfOrNull { it.exceptionOrNull() }?.let(::describe)
                BackupList(node, loading = false, volumes = volumes, error = error)
            }.onSuccess { b -> _state.update { it.copy(backups = b) } }
                .onFailure { e -> _state.update { it.copy(backups = BackupList(node, loading = false, error = describe(e))) } }
        }
    }

    /** The guest config saved in a backup; empty when it can't be read. */
    suspend fun backupConfig(node: String, volid: String): Map<String, String> {
        val c = client ?: return emptyMap()
        return withContext(Dispatchers.IO) { runCatching { c.backupConfig(node, volid) }.getOrDefault(emptyMap()) }
    }

    fun restoreBackup(node: String, request: RestoreRequest, onRestored: () -> Unit) =
        runTask("Restore ${request.type.label} ${request.vmid}", node, refreshGuest = null, afterDone = onRestored) { c ->
            c.restoreGuest(node, request)
        }

    // ------------------------------------------------------------ create / edit / clone

    fun loadCreateOptions(node: String) {
        val c = client ?: return
        _state.update { it.copy(createOptions = GuestCreateOptions(node = node, loading = true)) }
        scope.launch(Dispatchers.IO) {
            runCatching {
                val nextId = c.nextVmid()
                val storages = c.storage(node)
                val tmplStorages = storages.filter { it.active && it.holds("vztmpl") }.map { it.storage }
                val isoStorages = storages.filter { it.active && it.holds("iso") }.map { it.storage }
                val ctStorages = storages.filter { it.active && it.holds("rootdir") }.map { it.storage }
                val vmStorages = storages.filter { it.active && it.holds("images") }.map { it.storage }
                val templates = tmplStorages.flatMap { s -> runCatching { c.templates(node, s) }.getOrDefault(emptyList()) }
                val isos = isoStorages.flatMap { s -> runCatching { c.isoImages(node, s) }.getOrDefault(emptyList()) }
                val bridges = runCatching { c.bridges(node) }.getOrDefault(emptyList()).ifEmpty { listOf("vmbr0") }
                GuestCreateOptions(node, false, nextId, ctStorages, vmStorages, tmplStorages, templates, isoStorages, isos, bridges)
            }.onSuccess { opts -> _state.update { it.copy(createOptions = opts) } }
                .onFailure { e ->
                    _state.update { it.copy(createOptions = GuestCreateOptions(node, loading = false, error = describe(e))) }
                }
        }
    }

    fun clearCreateOptions() = _state.update { it.copy(createOptions = null) }

    /** Creates the container and, on success, calls back. */
    fun createContainer(node: String, request: LxcRequest, onCreated: () -> Unit) =
        runTask("Create CT ${request.vmid} (${request.hostname})", node, refreshGuest = null, afterDone = onCreated) { c ->
            c.createLxc(node, request.toParams())
        }

    /** Deletes a CT/VM, then calls back (e.g. to leave the guest screen). */
    fun deleteGuest(node: String, type: GuestType, vmid: Int, purge: Boolean, onDeleted: () -> Unit) =
        runTask("Delete ${type.label} $vmid", node, refreshGuest = null, afterDone = onDeleted) { c ->
            c.deleteGuest(node, type, vmid, purge = purge, destroyUnreferenced = purge)
        }

    fun createVm(node: String, request: VmRequest, onCreated: () -> Unit) =
        runTask("Create VM ${request.vmid} (${request.name})", node, refreshGuest = null, afterDone = onCreated) { c ->
            c.createQemu(node, request.toParams())
        }

    /** Clones a CT/VM; with [startWhenDone] the copy is started once the clone task has finished. */
    fun cloneGuest(node: String, type: GuestType, vmid: Int, request: CloneRequest, startWhenDone: Boolean) =
        runTask(
            "Clone ${type.label} $vmid to ${request.newId}",
            node,
            refreshGuest = null,
            // A full clone copies every disk; tens of GB on a busy pool take longer than the usual task wait.
            waitMs = CLONE_WAIT_MS,
            afterDone = if (startWhenDone) {
                { guestAction(node, type, request.newId, "start", "Start ${type.label} ${request.newId}") }
            } else {
                null
            },
        ) { c ->
            c.cloneGuest(node, type, vmid, request.toParams())
        }

    /** Applies config changes to an existing CT/VM, then reloads it. */
    fun editGuest(node: String, type: GuestType, vmid: Int, edit: GuestEdit, onDone: () -> Unit) {
        val changes = edit.changedParams()
        if (changes.isEmpty()) {
            _state.update { it.copy(message = "No changes to save") }
            onDone()
            return
        }
        runTask("Update ${type.label} $vmid", node, Triple(node, type, vmid), afterDone = onDone) { c ->
            c.updateConfig(node, type, vmid, changes)
        }
    }

    /** Rebuilds the VM's cloud-init drive from its saved settings. */
    fun regenerateCloudInit(node: String, vmid: Int) =
        runTask("Regenerate cloud-init of VM $vmid", node, Triple(node, GuestType.QEMU, vmid)) { c ->
            c.regenerateCloudInit(node, vmid)
            null
        }

    /** Grows one disk or mount point by [gb] GiB. */
    fun resizeDisk(node: String, type: GuestType, vmid: Int, disk: String, gb: Int) =
        runTask("Grow $disk of ${type.label} $vmid by $gb GiB", node, Triple(node, type, vmid)) { c ->
            c.resizeDisk(node, type, vmid, disk, GuestEdit.growBy(gb))
        }

    /** Downloads a template, then refreshes the template list in the open create form. */
    fun downloadTemplate(node: String, storage: String, template: String) {
        val label = "Download ${template.substringAfterLast('/')}"
        runTask(label, node, refreshGuest = null, afterDone = { loadCreateOptions(node) }) { c ->
            c.downloadTemplate(node, storage, template)
        }
    }

    /** The `pveam available` list, for the download picker. */
    suspend fun availableTemplates(node: String): List<com.lilayam.dellservertools.core.proxmox.AplTemplate> {
        val c = client ?: return emptyList()
        return withContext(Dispatchers.IO) { runCatching { c.availableTemplates(node) }.getOrDefault(emptyList()) }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    /** Runs an API call that starts a task, then follows the task until it finishes. */
    private fun runTask(
        label: String,
        node: String,
        refreshGuest: Triple<String, GuestType, Int>?,
        afterDone: (() -> Unit)? = null,
        waitMs: Long = TASK_WAIT_MS,
        start: (ProxmoxClient) -> String?,
    ) {
        val c = client ?: return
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
            refreshGuest?.let { (n, t, id) -> loadGuest(n, t, id) }
            val succeeded = outcome.getOrNull()?.let { it == "OK" || it == "done" } == true
            if (succeeded) afterDone?.invoke()
        }
    }

    private fun describe(e: Throwable): String {
        val causes = generateSequence(e) { it.cause }.toList()
        return when {
            causes.any { it is UnknownHostException } -> "Unknown host. Check the address."
            causes.any { it is SocketTimeoutException } -> "Timed out. Is the server reachable from this PC?"
            causes.any { it is NoRouteToHostException } -> "No route to the server. Check the network / VPN."
            causes.any { it is ConnectException } -> "Connection refused. Is the web UI port (usually 8006) right?"
            else -> e.message ?: e.javaClass.simpleName
        }
    }

    companion object {
        const val TASK_WAIT_MS = 5 * 60 * 1000L
        const val CLONE_WAIT_MS = 60 * 60 * 1000L
    }
}
