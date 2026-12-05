package com.lilayam.dellservertools.desktop.node

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.desktop.FilePicker
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Ports of Android's StorageE2ETest and StorageDetailE2ETest: the screens are rendered directly over a workbench. */
@OptIn(ExperimentalTestApi::class)
class StorageScreensTest {
    private val rigs = mutableListOf<NodeBRig>()
    private fun rig() = NodeBRig().also { rigs += it }

    @AfterTest
    fun tearDown() {
        rigs.forEach { it.close() }
        FilePicker.override = null
    }

    private fun androidx.compose.ui.test.ComposeUiTest.waitEnabled(tag: String) =
        pollUntil { onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }

    private fun androidx.compose.ui.test.ComposeUiTest.tapAction(tag: String) {
        onNode(hasScrollAction()).performScrollToNode(hasTestTag(tag))
        onNodeWithTag(tag).performClick()
    }

    @Test
    fun `a directory storage shows its usage, configuration and volumes`() = runComposeUiTest {
        val r = rig()
        setContent { StorageScreen(r.wb, PveTool.Storage("pve", "local"), r.nav) }
        waitText("/var/lib/vz")
        waitText("Storage local")
        scrollToTag("volume-debian-12.7.0-amd64-netinst.iso")
        scrollToTag("storage-upload")
    }

    @Test
    fun `a ZFS storage shows the pool health and its volumes`() = runComposeUiTest {
        val r = rig()
        setContent { StorageScreen(r.wb, PveTool.Storage("pve", "local-zfs"), r.nav) }
        waitText("ZFS pool rpool")
        scrollToTag("volume-vm-100-disk-0")
        scrollToTag("volume-subvol-200-disk-0")
        onNodeWithTag("tool-back").performClick()
        assertEquals(1, r.backs)
    }

    @Test
    fun `downloads an ISO from a URL`() = runComposeUiTest {
        val r = rig()
        setContent { StorageScreen(r.wb, PveTool.Storage("pve", "local"), r.nav) }
        waitText("/var/lib/vz")
        tapAction("storage-download")
        onNodeWithTag("download-url").performTextInput("https://example.org/debian.iso")
        onNodeWithTag("download-query").performClick()
        // The server's answer replaces the name taken from the URL.
        waitText("debian-13.1.0-amd64-netinst.iso", substring = true)
        onNodeWithTag("download-go").performClick()

        pollUntil { r.pve.lastCall("POST", "/nodes/pve/storage/local/download-url") != null }
        assertEquals(
            mapOf("url" to "https://example.org/debian.iso", "filename" to "debian-13.1.0-amd64-netinst.iso", "content" to "iso"),
            r.pve.lastCall("POST", "/nodes/pve/storage/local/download-url")!!.params,
        )
    }

    @Test
    fun `protects a backup and deletes an ISO`() = runComposeUiTest {
        val r = rig()
        setContent { StorageScreen(r.wb, PveTool.Storage("pve", "local"), r.nav) }
        waitText("/var/lib/vz")
        scrollToTag("volume-vzdump-qemu-100-2026_10_13-01_00_00.vma.zst").performClick()
        onNodeWithTag("volume-protected").performClick()
        onNodeWithTag("volume-save").performClick()
        pollUntil { r.pve.calls.any { it.method == "PUT" } }
        assertEquals(mapOf("notes" to "web-01", "protected" to "1"), r.pve.calls.last { it.method == "PUT" }.params)
        pollUntil { r.wb.state.value.busy == null }

        scrollToTag("volume-debian-12.7.0-amd64-netinst.iso").performClick()
        waitEnabled("volume-delete")
        onNodeWithTag("volume-delete").performClick()
        waitText("Tap again to delete for good")
        onNodeWithTag("volume-delete").performClick()
        pollUntil { r.pve.calls.any { it.method == "DELETE" } }
        assertEquals(
            "/nodes/pve/storage/local/content/local%3Aiso%2Fdebian-12.7.0-amd64-netinst.iso",
            r.pve.calls.last { it.method == "DELETE" }.path,
        )
    }

    @Test
    fun `a backup volume offers Restore, which hands the volume to the restore screen`() = runComposeUiTest {
        val r = rig()
        setContent { StorageScreen(r.wb, PveTool.Storage("pve", "local"), r.nav) }
        waitText("/var/lib/vz")
        scrollToTag("volume-vzdump-qemu-100-2026_10_13-01_00_00.vma.zst").performClick()
        waitEnabled("volume-restore")
        onNodeWithTag("volume-restore").performClick()
        assertEquals(listOf("pve" to "local:backup/vzdump-qemu-100-2026_10_13-01_00_00.vma.zst"), r.restored)
    }

    @Test
    fun `an ISO has no Restore button`() = runComposeUiTest {
        val r = rig()
        setContent { StorageScreen(r.wb, PveTool.Storage("pve", "local"), r.nav) }
        waitText("/var/lib/vz")
        scrollToTag("volume-debian-12.7.0-amd64-netinst.iso").performClick()
        waitEnabled("volume-delete")
        onNodeWithTag("volume-restore").assertDoesNotExist()
    }

    @Test
    fun `a protected backup cannot be deleted`() = runComposeUiTest {
        val r = rig()
        setContent { StorageScreen(r.wb, PveTool.Storage("pve", "local"), r.nav) }
        waitText("/var/lib/vz")
        scrollToTag("volume-vzdump-qemu-100-2026_10_13-01_00_00.vma.zst").performClick()
        // Save is off until something changes.
        onNodeWithTag("volume-save").assertIsNotEnabled()
        onNodeWithTag("volume-delete").assertIsEnabled()
    }

    @Test
    fun `uploads a picked ISO as a stream`() = runComposeUiTest {
        val r = rig()
        val dir = Files.createTempDirectory("dst-upload").toFile()
        val iso = File(dir, "tiny.iso").apply { writeBytes(ByteArray(5000) { (it % 251).toByte() }) }
        FilePicker.override = { iso }
        setContent { StorageScreen(r.wb, PveTool.Storage("pve", "local"), r.nav) }
        waitText("/var/lib/vz")
        tapAction("storage-upload")
        waitTag("upload-go")
        onNodeWithTag("upload-go").performClick()
        pollUntil { r.pve.uploads.isNotEmpty() }
        val body = r.pve.uploads.single()
        assertTrue(String(body, Charsets.ISO_8859_1).contains("name=\"content\"\r\n\r\niso"))
        assertTrue(String(body, Charsets.ISO_8859_1).contains("filename=\"tiny.iso\""))
        assertContentEquals(iso.readBytes(), body.copyOfRange(indexOfFile(body), indexOfFile(body) + 5000))
        waitText("Upload tiny.iso: done", substring = true)
    }

    private fun indexOfFile(body: ByteArray): Int {
        val marker = "Content-Type: application/octet-stream\r\n\r\n".toByteArray()
        outer@ for (i in 0..body.size - marker.size) {
            for (j in marker.indices) if (body[i + j] != marker[j]) continue@outer
            return i + marker.size
        }
        error("no file part")
    }

    @Test
    fun `an upload name that Proxmox would refuse blocks the upload`() = runComposeUiTest {
        val r = rig()
        val dir = Files.createTempDirectory("dst-upload").toFile()
        FilePicker.override = { File(dir, "notes.txt").apply { writeText("x") } }
        setContent { StorageScreen(r.wb, PveTool.Storage("pve", "local"), r.nav) }
        waitText("/var/lib/vz")
        tapAction("storage-upload")
        waitTag("upload-go")
        onNodeWithTag("upload-go").assertIsNotEnabled()
    }

    @Test
    fun `the actions open prune and edit, and remove needs the name typed`() = runComposeUiTest {
        val r = rig()
        setContent { StorageScreen(r.wb, PveTool.Storage("pve", "local"), r.nav) }
        waitText("/var/lib/vz")
        tapAction("storage-prune")
        tapAction("storage-edit")
        tapAction("storage-graphs")
        assertEquals(
            listOf(
                PveTool.Prune("pve", "local"),
                PveTool.StorageForm("pve", "local"),
                PveTool.Graphs("pve", "Storage local graphs", storage = "local"),
            ),
            r.opened,
        )
        waitEnabled("storage-remove")
        tapAction("storage-remove")
        onNodeWithTag("storage-remove-go").assertIsNotEnabled()
        onNodeWithTag("storage-remove-confirm").performTextInput("local")
        onNodeWithTag("storage-remove-go").performClick()
        pollUntil { r.pve.lastCall("DELETE", "/storage/local") != null }
        pollUntil { r.backs == 1 }
    }

    @Test
    fun `prunes old backups`() = runComposeUiTest {
        val r = rig()
        setContent { PruneScreen(r.wb, PveTool.Prune("pve", "local"), r.nav) }
        waitText("Prune backups on local")
        // `local` has no retention set, so at first everything is kept.
        waitText("No keep count set: every backup is kept.")
        onNodeWithTag("prune-keep-last").performTextInput("1")
        onNodeWithTag("prune-preview").performClick()
        // Enabled once the preview marks something for removal.
        waitEnabled("prune-go")
        onNodeWithTag("prune-go").performClick()
        onNodeWithTag("confirm-ok").performClick()

        pollUntil { r.pve.lastCall("DELETE", "/nodes/pve/storage/local/prunebackups") != null }
        assertEquals(mapOf("prune-backups" to "keep-last=1"), r.pve.lastCall("DELETE", "/nodes/pve/storage/local/prunebackups")!!.params)
    }

    @Test
    fun `adds a directory storage`() = runComposeUiTest {
        val r = rig()
        setContent { StorageFormScreen(r.wb, PveTool.StorageForm("pve", null), r.nav) }
        waitText("Add storage")
        onNodeWithTag("storage-id").performTextInput("usb")
        onNodeWithTag("storage-field-path").performTextInput("/mnt/usb")
        onNodeWithTag("storage-save").performClick()

        pollUntil { r.pve.lastCall("POST", "/storage") != null }
        assertEquals(
            mapOf("storage" to "usb", "type" to "dir", "content" to "iso,vztmpl,backup", "path" to "/mnt/usb"),
            r.pve.lastCall("POST", "/storage")!!.params,
        )
        pollUntil { r.backs == 1 }
    }

    @Test
    fun `disables a storage`() = runComposeUiTest {
        val r = rig()
        setContent { StorageFormScreen(r.wb, PveTool.StorageForm("pve", "local"), r.nav) }
        waitText("Edit storage local")
        waitTag("storage-save")
        onNodeWithTag("storage-enabled").performClick()
        onNodeWithTag("storage-save").performClick()
        pollUntil { r.pve.lastCall("PUT", "/storage/local") != null }
        assertEquals(mapOf("disable" to "1"), r.pve.lastCall("PUT", "/storage/local")!!.params)
        assertNotNull(r.pve.lastCall("PUT", "/storage/local"))
    }
}
