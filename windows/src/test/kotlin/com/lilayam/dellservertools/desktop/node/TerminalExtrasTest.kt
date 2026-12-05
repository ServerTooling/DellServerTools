package com.lilayam.dellservertools.desktop.node

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.desktop.App
import com.lilayam.dellservertools.desktop.FakeSsh
import com.lilayam.dellservertools.desktop.FilePicker
import com.lilayam.dellservertools.desktop.JnlpImport
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.TerminalScreen
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** JNLP import and the script paste / key bar of the SSH terminal, ports of Android's JnlpImportE2ETest and TerminalScreen. */
@OptIn(ExperimentalTestApi::class)
class TerminalExtrasTest {
    private val closers = mutableListOf<AutoCloseable>()

    @AfterTest
    fun tearDown() {
        closers.forEach { it.close() }
        FilePicker.override = null
    }

    private fun services() = Services.open(Files.createTempDirectory("dst-extras").toFile())

    private val jnlp = """
        <?xml version="1.0" encoding="UTF-8"?>
        <jnlp codebase="https://192.0.2.15:443" spec="1.0+">
          <application-desc main-class="com.avocent.idrac.kvm.Main">
            <argument>ip=192.0.2.15</argument>
            <argument>title=idrac-ABC1234%2C+PowerEdge+R710%2C+User%3Aoperator</argument>
            <argument>user=1804289383</argument>
            <argument>passwd=846930886</argument>
            <argument>kmport=5900</argument>
          </application-desc>
        </jnlp>
    """.trimIndent()

    private fun jnlpFile(text: String = jnlp) = File(Files.createTempDirectory("dst-jnlp").toFile(), "viewer.jnlp").apply { writeText(text) }

    // ---- JNLP import ----

    @Test
    fun `importing a viewer jnlp pre-fills the iDRAC form`() = runComposeUiTest {
        val s = services()
        FilePicker.override = { jnlpFile() }
        setContent { App(s) }
        onNodeWithTag("import-jnlp").performClick()

        waitTag("field:host")
        onNodeWithTag("field:host").assertTextContains("192.0.2.15")
        onNodeWithTag("field:username").assertTextContains("operator")
        onNodeWithTag("field:name").assertTextContains("idrac-ABC1234 · PowerEdge R710")
        onNodeWithTag("editNotice").assertTextContains("Loaded 192.0.2.15", substring = true)
        // The numbers in the file are a one-time KVM session, never the iDRAC login.
        onNodeWithTag("field:secret").performTextInput("calvin")
        onNodeWithTag("saveServer").performClick()

        waitTag("server:idrac-ABC1234 · PowerEdge R710")
        val saved = s.profiles.value.single()
        assertEquals(ServerType.IDRAC6, saved.type)
        assertEquals("192.0.2.15", saved.host)
        assertEquals("operator", saved.username)
    }

    @Test
    fun `importing a jnlp for a saved iDRAC edits the saved one`() = runComposeUiTest {
        val s = services()
        val saved = ServerProfile(type = ServerType.IDRAC6, name = "mine", host = "192.0.2.15", username = "root")
        s.save(saved, "calvin")
        FilePicker.override = { jnlpFile() }
        setContent { App(s) }
        onNodeWithTag("import-jnlp").performClick()

        waitTag("editNotice")
        onNodeWithTag("editNotice").assertTextContains("This iDRAC is already saved.")
        onNodeWithTag("field:name").assertTextContains("mine")
        onNodeWithTag("saveServer").performClick()
        waitTag("server:mine")
        assertEquals(1, s.profiles.value.size)
    }

    @Test
    fun `a file that is not a viewer jnlp is reported`() = runComposeUiTest {
        val s = services()
        FilePicker.override = { jnlpFile("this is not xml") }
        setContent { App(s) }
        onNodeWithTag("import-jnlp").performClick()
        waitTag("importError")
        assertTrue(s.profiles.value.isEmpty())
        onNodeWithTag("addServer").assertIsEnabled()
    }

    @Test
    fun `importing reads text, finds saved iDRACs by host and refuses huge files`() {
        val new = JnlpImport.fromText(jnlp, emptyList()).getOrThrow()
        assertFalse(new.existing)
        assertEquals("192.0.2.15", new.profile.host)
        val saved = ServerProfile(type = ServerType.IDRAC6, name = "mine", host = "192.0.2.15", username = "root")
        val again = JnlpImport.fromText(jnlp, listOf(saved)).getOrThrow()
        assertTrue(again.existing)
        assertEquals(saved.id, again.profile.id)
        // A Proxmox host at the same address is not that iDRAC.
        val pve = saved.copy(type = ServerType.PROXMOX)
        assertFalse(JnlpImport.fromText(jnlp, listOf(pve)).getOrThrow().existing)
        assertTrue(JnlpImport.fromText("nope", emptyList()).isFailure)
        val huge = jnlpFile("x".repeat(JnlpImport.MAX_BYTES + 1))
        assertEquals("File is too large to be a viewer.jnlp", JnlpImport.fromFile(huge, emptyList()).exceptionOrNull()!!.message!!.substringAfter("Could not read that file: "))
    }

    @Test
    fun `an initial command is typed into the shell once connected`() = runComposeUiTest {
        FakeSsh(legacyOnly = false).use { ssh ->
            openTerminal(services(), ssh, initialCommand = "pct enter 200")
            pollUntil("command sent") { "pct enter 200" in ssh.commands }
        }
    }

    // ---- paste script and key bar ----

    private fun proxmoxHost(ssh: FakeSsh) =
        ServerProfile(type = ServerType.PROXMOX, name = "pve", host = "127.0.0.1", username = "root@pam", sshPort = ssh.port, rememberPassword = true)

    private fun androidx.compose.ui.test.ComposeUiTest.openTerminal(s: Services, ssh: FakeSsh, initialCommand: String? = null) {
        val profile = proxmoxHost(ssh)
        s.save(profile, "calvin")
        setContent { androidx.compose.material3.MaterialTheme { TerminalScreen(s, profile, initialCommand) {} } }
        waitTag("trustOk")
        onNodeWithTag("trustOk").performClick()
        pollUntil("connected") { onAllNodes(hasText("CONNECTED")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `paste script saves the file over exec and runs it in the shell`() = runComposeUiTest {
        val ssh = FakeSsh(legacyOnly = false).also { closers += it }
        val s = services()
        openTerminal(s, ssh)

        onNodeWithTag("paste-script").assertIsEnabled()
        onNodeWithTag("paste-script").performClick()
        onNodeWithTag("script-save").assertIsNotEnabled()
        onNodeWithTag("script-path").performTextClearance()
        onNodeWithTag("script-path").performTextInput("/root/setup.sh")
        onNodeWithTag("script-body").performTextInput("#!/bin/bash\necho hi")
        onNodeWithTag("script-args").performTextInput("--fast")
        onNodeWithTag("script-run").performClick()

        pollUntil("saved script") { ssh.uploads["/root/setup.sh"] != null }
        // Unix line endings and a final newline, whatever was pasted.
        assertEquals("#!/bin/bash\necho hi\n", String(ssh.uploads["/root/setup.sh"]!!))
        pollUntil("run line typed into the shell") { "bash '/root/setup.sh' --fast" in ssh.commands }
    }

    @Test
    fun `paste script can load the script from a file and only save it`() = runComposeUiTest {
        val ssh = FakeSsh(legacyOnly = false).also { closers += it }
        val s = services()
        openTerminal(s, ssh)
        val file = File(Files.createTempDirectory("dst-script").toFile(), "a.sh").apply { writeText("echo from file\r\n") }
        FilePicker.override = { file }

        onNodeWithTag("paste-script").performClick()
        onNodeWithTag("script-load").performClick()
        onNodeWithTag("script-body").assertTextContains("echo from file", substring = true)
        onNodeWithTag("script-save").performClick()

        pollUntil("saved script") { ssh.uploads["/root/script.sh"] != null }
        assertEquals("echo from file\n", String(ssh.uploads["/root/script.sh"]!!))
        pollUntil("listing line") { "ls -l '/root/script.sh'" in ssh.commands }
        assertFalse(ssh.commands.any { it.startsWith("bash") })
    }

    @Test
    fun `the key bar sends control sequences`() = runComposeUiTest {
        val ssh = FakeSsh(legacyOnly = false).also { closers += it }
        val s = services()
        openTerminal(s, ssh)
        onNodeWithTag("key:Ctrl+C").performClick()
        onNodeWithTag("key:Enter").performClick()
        // The fake shell sees ^C as input then a line: the ^C is part of the (junk) command it records.
        pollUntil("keys reached the shell") { ssh.commands.any { it.contains("\u0003") } }
        assertNotNull(ssh.commands.firstOrNull())
    }
}
