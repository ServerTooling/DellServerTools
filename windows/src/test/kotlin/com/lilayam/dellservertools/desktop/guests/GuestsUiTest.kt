package com.lilayam.dellservertools.desktop.guests

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.core.proxmox.FirewallScope
import com.lilayam.dellservertools.core.proxmox.GuestType
import com.lilayam.dellservertools.desktop.node.PveTool
import com.lilayam.dellservertools.core.proxmox.PinnedTls
import com.lilayam.dellservertools.core.proxmox.ProxmoxClient
import com.lilayam.dellservertools.core.proxmox.ProxmoxCredentials
import com.lilayam.dellservertools.testing.FakeProxmox
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The guest screens driven through test tags against FakeProxmox (HTTPS, real sockets). */
@OptIn(ExperimentalTestApi::class)
class GuestsUiTest {
    private val pve = FakeProxmox()

    @AfterTest
    fun stop() = pve.close()

    private fun client() = ProxmoxClient(
        "127.0.0.1", pve.port, ProxmoxCredentials.Password("root@pam", "s3cret"), PinnedTls.fingerprint(pve.certificate.certificate),
    ).also { it.login() }

    private fun ComposeUiTest.show(
        first: GuestRoute,
        onExit: () -> Unit = {},
        pollMs: Long = 50,
        openShell: ((String) -> Unit)? = null,
        openTool: ((PveTool) -> Unit)? = null,
    ) {
        val c = client()
        setContent { GuestsHost(c, first, onExit, openShell = openShell, openTool = openTool, pollMs = pollMs) }
    }

    /** Polls in real time (waitUntil's budget is composition-clock frames, which software rendering makes very slow). */
    private fun until(what: String, timeoutMs: Long = 15_000, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (runCatching(check).getOrDefault(false)) return
            Thread.sleep(30)
        }
        throw AssertionError("Timed out waiting for $what")
    }

    private fun ComposeUiTest.await(tag: String) = until(tag) { onNodeWithTag(tag).assertExists(); true }

    private fun ComposeUiTest.awaitText(text: String) = until(text) { onNodeWithText(text, substring = true).assertExists(); true }

    /** Waits for [tag] to be enabled too: the buttons are off while the previous action's task runs. */
    private fun ComposeUiTest.tap(tag: String) {
        until("$tag to be enabled") { onNodeWithTag(tag).assertIsEnabled(); true }
        runCatching { onNodeWithTag(tag).performScrollTo() }
        onNodeWithTag(tag).performClick()
        // The click's handler runs when the UI next goes idle; a test that then reads a plain list (not a node)
        // would otherwise see the list from before the click.
        waitForIdle()
    }

    private fun ComposeUiTest.type(tag: String, text: String) {
        await(tag)
        runCatching { onNodeWithTag(tag).performScrollTo() }
        onNodeWithTag(tag).performTextClearance()
        onNodeWithTag(tag).performTextInput(text)
    }

    private val vm100 = GuestRoute.Guest("pve", GuestType.QEMU, 100, "web-01")

    @Test
    fun `guest detail shows the header and Start calls the API`() = runComposeUiTest {
        show(vm100)
        awaitText("100 · web-01")
        tap("guest-action-start")
        until("condition") { pve.lastCall("POST", "/nodes/pve/qemu/100/status/start") != null }
        awaitText("Start VM 100: done")
    }

    @Test
    fun `running guest offers confirmed Stop and Reset but Shut down needs a confirmation too`() = runComposeUiTest {
        pve.vmRunning.set(true)
        show(vm100)
        tap("guest-action-shutdown")
        // Nothing is sent before the confirmation.
        awaitText("Ask the guest OS to shut down cleanly.")
        assertNull(pve.lastCall("POST", "/nodes/pve/qemu/100/status/shutdown"))
        tap("confirm-go")
        until("condition") { pve.lastCall("POST", "/nodes/pve/qemu/100/status/shutdown") != null }
        tap("guest-action-reset")
        awaitText("like pressing its reset button")
        tap("confirm-go")
        until("condition") { pve.lastCall("POST", "/nodes/pve/qemu/100/status/reset") != null }
        // Last: a stopped VM no longer offers Stop and Reset.
        tap("guest-action-stop")
        awaitText("Unsaved data in the guest is lost.")
        tap("confirm-go")
        until("condition") { pve.lastCall("POST", "/nodes/pve/qemu/100/status/stop") != null }
    }

    @Test
    fun `Delete needs the typed id and calls DELETE, then leaves the screen`() = runComposeUiTest {
        var exited = false
        show(vm100, onExit = { exited = true })
        tap("guest-delete")
        awaitText("Delete VM 100?")
        await("delete-confirm")
        onNodeWithTag("delete-go").assertIsNotEnabled()
        onNodeWithTag("delete-confirm").performTextInput("100")
        onNodeWithTag("delete-go").assertIsEnabled()
        onNodeWithTag("delete-go").performClick()
        until("condition") { pve.deleted != null && exited }
        assertEquals("qemu" to 100, pve.deleted)
        val call = pve.lastCall("DELETE", "/nodes/pve/qemu/100")!!
        assertEquals("1", call.params["purge"])
        assertEquals("1", call.params["destroy-unreferenced-disks"])
    }

    @Test
    fun `take a snapshot validates the name and sends name and description`() = runComposeUiTest {
        show(vm100)
        tap("snapshot-take")
        await("snapshot-name")
        onNodeWithTag("snapshot-go").assertIsNotEnabled()
        onNodeWithTag("snapshot-name").performTextInput("1bad")
        onNodeWithTag("snapshot-go").assertIsNotEnabled()
        onNodeWithTag("snapshot-name").performTextClearance()
        onNodeWithTag("snapshot-name").performTextInput("before_update")
        onNodeWithTag("snapshot-go").performClick()
        until("condition") { pve.lastCall("POST", "/nodes/pve/qemu/100/snapshot") != null }
        assertEquals("before_update", pve.lastCall("POST", "/nodes/pve/qemu/100/snapshot")!!.params["snapname"])
    }

    @Test
    fun `Back up now sends the storage`() = runComposeUiTest {
        show(vm100)
        tap("guest-backup")
        type("backup-storage", "local")
        tap("backup-go")
        until("condition") { pve.lastCall("POST", "/nodes/pve/vzdump") != null }
        val p = pve.lastCall("POST", "/nodes/pve/vzdump")!!.params
        assertEquals("100", p["vmid"])
        assertEquals("local", p["storage"])
    }

    @Test
    fun `Clone form sends the new id and name and starts the copy afterwards`() = runComposeUiTest {
        var exited = false
        show(GuestRoute.CloneGuest("pve", GuestType.QEMU, 100, "web-01"), onExit = { exited = true })
        awaitText("Clone VM 100")
        type("clone-name", "web-02")
        tap("clone-start")
        tap("clone-submit")
        until("condition") { pve.lastCloneParams.isNotEmpty() }
        assertEquals("qemu" to 100, pve.cloned)
        assertEquals("201", pve.lastCloneParams["newid"])
        assertEquals("web-02", pve.lastCloneParams["name"])
        assertEquals("1", pve.lastCloneParams["full"])
        until("condition") { pve.lastCall("POST", "/nodes/pve/qemu/201/status/start") != null }
        assertTrue(exited)
    }

    @Test
    fun `Create container sends the LXC params`() = runComposeUiTest {
        show(GuestRoute.CreateCt("pve"))
        awaitText("New container on pve")
        type("ct-hostname", "gh-runner-1")
        type("ct-password", "s3cretpw")
        tap("ct-submit")
        until("condition") { pve.lastCreateParams.isNotEmpty() }
        assertEquals("201", pve.lastCreateParams["vmid"])
        assertEquals("gh-runner-1", pve.lastCreateParams["hostname"])
        assertEquals("local-zfs:16", pve.lastCreateParams["rootfs"])
        assertEquals("nesting=1", pve.lastCreateParams["features"])
        assertEquals("1", pve.lastCreateParams["unprivileged"])
        assertEquals("local:vztmpl/debian-12-standard_12.7-1_amd64.tar.zst", pve.lastCreateParams["ostemplate"])
    }

    @Test
    fun `Create VM sends the QEMU params`() = runComposeUiTest {
        show(GuestRoute.CreateVm("pve"))
        awaitText("New VM on pve")
        type("vm-name", "test-vm")
        tap("vm-submit")
        until("condition") { pve.lastVmCreateParams.isNotEmpty() }
        assertEquals("201", pve.lastVmCreateParams["vmid"])
        assertEquals("test-vm", pve.lastVmCreateParams["name"])
        assertEquals("local-zfs:32", pve.lastVmCreateParams["scsi0"])
        assertEquals("virtio-scsi-single", pve.lastVmCreateParams["scsihw"])
    }

    @Test
    fun `Edit sends only the changed fields`() = runComposeUiTest {
        show(GuestRoute.EditGuest("pve", GuestType.QEMU, 100, "web-01"))
        awaitText("Edit VM 100")
        type("edit-name", "web-02")
        awaitText("web-02")
        tap("edit-submit")
        until("condition") { pve.lastConfigParams.isNotEmpty() }
        assertEquals("web-02", pve.lastConfigParams["name"])
    }

    @Test
    fun `Restore of one guest lists only its backups and confirms an overwrite by typing the id`() = runComposeUiTest {
        show(GuestRoute.Restore("pve", vmid = 100))
        awaitText("Restore 100")
        val vmBackup = "backup-vzdump-qemu-100-2026_10_13-01_00_00.vma.zst"
        await(vmBackup)
        onNodeWithTag("backup-vzdump-lxc-200-2026_10_12-01_00_00.tar.zst").assertDoesNotExist()
        tap(vmBackup)
        awaitText("Backup of \"web-01\".")
        tap("restore-overwrite")
        tap("restore-submit")
        await("restore-confirm")
        onNodeWithTag("restore-confirm").performTextInput("100")
        onNodeWithTag("restore-go").performClick()
        until("condition") { pve.lastVmCreateParams.isNotEmpty() }
        assertEquals("100", pve.lastVmCreateParams["vmid"])
        assertEquals("local:backup/vzdump-qemu-100-2026_10_13-01_00_00.vma.zst", pve.lastVmCreateParams["archive"])
        assertEquals("1", pve.lastVmCreateParams["force"])
    }

    @Test
    fun `Restore of a container backup to a new id`() = runComposeUiTest {
        show(GuestRoute.Restore("pve", volid = "local:backup/vzdump-lxc-200-2026_10_12-01_00_00.tar.zst"))
        awaitText("Backup of \"gh-runner-1\".")
        awaitText("201")
        tap("restore-submit")
        until("condition") { pve.lastCreateParams.isNotEmpty() }
        assertEquals("201", pve.lastCreateParams["vmid"])
        assertEquals("local:backup/vzdump-lxc-200-2026_10_12-01_00_00.tar.zst", pve.lastCreateParams["ostemplate"])
        assertEquals("1", pve.lastCreateParams["restore"])
        assertEquals("1", pve.lastCreateParams["unique"])
        assertNull(pve.lastCreateParams["force"])
    }

    @Test
    fun `Move disk lists the disks and storages and sends the move_disk params`() = runComposeUiTest {
        show(vm100)
        tap("guest-move-disk")
        tap("move-disk-scsi0")
        awaitText("Target storage")
        onNodeWithTag("move-go").assertIsNotEnabled()
        tap("move-target-local-zfs")
        tap("move-format-raw")
        tap("move-go")
        until("move_disk") { pve.lastCall("POST", "/nodes/pve/qemu/100/move_disk") != null }
        val p = pve.lastCall("POST", "/nodes/pve/qemu/100/move_disk")!!.params
        assertEquals("scsi0", p["disk"])
        assertEquals("local-zfs", p["storage"])
        assertEquals("raw", p["format"])
        assertEquals("1", p["delete"])
    }

    @Test
    fun `Convert to template needs the typed id`() = runComposeUiTest {
        show(vm100)
        tap("guest-template")
        await("template-confirm")
        onNodeWithTag("template-go").assertIsNotEnabled()
        onNodeWithTag("template-confirm").performTextInput("100")
        onNodeWithTag("template-go").performClick()
        until("template") { pve.vmTemplate }
    }

    @Test
    fun `Hibernate saves the memory to disk after a confirmation`() = runComposeUiTest {
        pve.vmRunning.set(true)
        show(vm100)
        tap("guest-action-hibernate")
        awaitText("Save the VM's memory to disk")
        tap("confirm-go")
        until("suspend") { pve.lastCall("POST", "/nodes/pve/qemu/100/status/suspend") != null }
        assertEquals("1", pve.lastCall("POST", "/nodes/pve/qemu/100/status/suspend")!!.params["todisk"])
    }

    @Test
    fun `a locked guest shows the lock and disables the actions`() = runComposeUiTest {
        pve.vmLock = "backup"
        show(vm100)
        await("guest-locked")
        onNodeWithTag("guest-action-start").assertIsNotEnabled()
        onNodeWithTag("guest-delete").assertIsNotEnabled()
        onNodeWithTag("guest-restore").assertIsNotEnabled()
    }

    @Test
    fun `Protection switch sends protection=1 through the config update`() = runComposeUiTest {
        show(vm100)
        tap("guest-protection")
        until("config") { pve.lastConfigParams.isNotEmpty() }
        assertEquals("1", pve.lastConfigParams["protection"])
    }

    @Test
    fun `Deleting a snapshot asks first and then calls DELETE`() = runComposeUiTest {
        show(vm100)
        tap("snapshot-delete:clean")
        awaitText("Delete snapshot \"clean\"?")
        assertNull(pve.lastCall("DELETE", "/nodes/pve/qemu/100/snapshot/clean"))
        tap("confirm-go")
        until("delete snapshot") { pve.lastCall("DELETE", "/nodes/pve/qemu/100/snapshot/clean") != null }
    }

    // ---- hand-offs to the node tools and the SSH terminal (as Android's guest detail) ----

    private val ct200 = GuestRoute.Guest("pve", GuestType.LXC, 200, "gh-runner-1")

    @Test
    fun `a running container's Shell runs pct enter in the SSH terminal and Console opens the termproxy shell`() = runComposeUiTest {
        val commands = mutableListOf<String>()
        val tools = mutableListOf<PveTool>()
        show(ct200, openShell = { commands += it }, openTool = { tools += it })
        until("shell enabled") { onNodeWithTag("guest-shell").assertIsEnabled(); true }
        tap("guest-shell")
        assertEquals(listOf("pct enter 200"), commands)
        tap("guest-console")
        assertEquals(listOf<PveTool>(PveTool.Shell("pve", 200, "Console 200")), tools)
    }

    @Test
    fun `a VM has no Shell but its Console opens VNC`() = runComposeUiTest {
        pve.vmRunning.set(true)
        val tools = mutableListOf<PveTool>()
        show(vm100, openShell = {}, openTool = { tools += it })
        until("console enabled") { onNodeWithTag("guest-console").assertIsEnabled(); true }
        onNodeWithTag("guest-shell").assertDoesNotExist()
        tap("guest-console")
        assertEquals(listOf<PveTool>(PveTool.Vnc("pve", 100, "web-01")), tools)
    }

    @Test
    fun `Firewall and Graphs open the guest-level node tools`() = runComposeUiTest {
        val tools = mutableListOf<PveTool>()
        show(vm100, openTool = { tools += it })
        tap("guest-firewall")
        tap("guest-graphs")
        assertEquals(
            listOf<PveTool>(
                PveTool.Firewall(FirewallScope("pve", GuestType.QEMU, 100)),
                PveTool.Graphs("pve", "VM 100 graphs", GuestType.QEMU, 100),
            ),
            tools,
        )
    }

    @Test
    fun `Unlock confirms and then runs the unlock command in the SSH terminal`() = runComposeUiTest {
        pve.vmLock = "backup"
        val commands = mutableListOf<String>()
        show(vm100, openShell = { commands += it })
        tap("guest-unlock")
        awaitText("qm unlock 100")
        assertTrue(commands.isEmpty())
        tap("confirm-go")
        assertEquals(listOf("qm unlock 100"), commands)
    }

    @Test
    fun `Unlock without a shell tells the user the command to run`() = runComposeUiTest {
        pve.vmLock = "backup"
        show(vm100)
        tap("guest-unlock")
        tap("confirm-go")
        awaitText("Run this on the Proxmox host shell: qm unlock 100")
    }
}
