package com.lilayam.dellservertools.desktop

import com.lilayam.dellservertools.desktop.update.WindowsUpdate
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class WindowsUpdateTest {
    private val server = MockWebServer().apply { start() }
    private val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val msi = "fake msi bytes".toByteArray()
    private var checksum = sha(msi)

    @AfterEach
    fun tearDown() = server.shutdown()

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun release(tag: String, name: String = "DellServerTools-${tag.substringAfter('v')}", extra: String = "", draft: Boolean = false) = """
        {"tag_name":"$tag","draft":$draft,"prerelease":false,"html_url":"https://example.invalid/$tag","assets":[
          {"name":"$name.msi","browser_download_url":"http://127.0.0.1:${server.port}/dl/$name.msi"},
          {"name":"$name.msi.sha256","browser_download_url":"http://127.0.0.1:${server.port}/dl/$name.msi.sha256"}$extra]}"""

    private fun serve(releases: String) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path!!.also { paths += it }.isEmpty() -> MockResponse()
                request.path!!.startsWith("/releases") -> MockResponse().setBody("[$releases]")
                request.path!!.endsWith(".msi") -> MockResponse().setBody(okio.Buffer().write(msi))
                request.path!!.endsWith(".sha256") -> MockResponse().setBody("$checksum  file.msi\n")
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    private val url get() = "http://127.0.0.1:${server.port}/releases"

    @Test
    fun `versions compare numerically`() {
        assertTrue(WindowsUpdate.isNewer(listOf(0, 10, 0), listOf(0, 9, 5)))
        assertTrue(WindowsUpdate.isNewer(listOf(1, 0), listOf(0, 9, 9)))
        assertFalse(WindowsUpdate.isNewer(listOf(1, 0, 0), listOf(1, 0)))
        assertNull(WindowsUpdate.parseVersion("1.x"))
    }

    @Test
    fun `only windows-v releases count, never the Android, agent or runner ones`() {
        serve(
            listOf(
                release("v9.9.9", "DellServerTools-999"), release("linux-agent-v5.0.0"), release("pve-runners-v7.0.0"),
                release("windows-v0.2.0"), release("windows-v0.10.0"), release("windows-v0.11.0", draft = true),
            ).joinToString(","),
        )
        val newest = WindowsUpdate.checkForUpdate("0.1.0", url)
        assertEquals("windows-v0.10.0", newest!!.tag)
        assertEquals("0.10.0", newest.displayName)
        assertNull(WindowsUpdate.checkForUpdate("0.10.0", url), "already current")
        // It lists releases; it must never ask for releases/latest.
        assertTrue(paths.isNotEmpty() && paths.none { "latest" in it })
    }

    @Test
    fun `a date version is newer than the 1_x releases and keeps its zero-padded month`() {
        serve(listOf(release("windows-v1.0.28"), release("windows-v2027.01.9"), release("windows-v2027.01.10")).joinToString(","))
        val newest = WindowsUpdate.checkForUpdate("1.0.28", url)
        assertEquals("windows-v2027.01.10", newest!!.tag)
        assertEquals("2027.01.10", newest.displayName)
        assertNull(WindowsUpdate.checkForUpdate("2027.01.10", url), "already current")
        assertTrue(WindowsUpdate.isNewer(WindowsUpdate.parseVersion("2027.02.1")!!, WindowsUpdate.parseVersion("2027.01.10")!!))
    }

    private fun assets(vararg names: String) =
        """{"tag_name":"windows-v1.0.0","html_url":"p","assets":[""" +
            names.joinToString(",") { """{"name":"$it","browser_download_url":"https://example.invalid/$it"}""" } + "]}"

    private fun newest(vararg names: String) = WindowsUpdate.parseNewest("[${assets(*names)}]")

    @Test
    fun `a release under the old name or the new name is found`() {
        assertEquals("https://example.invalid/DellServerTools-1.0.0.msi", newest("DellServerTools-1.0.0.msi", "DellServerTools-1.0.0.msi.sha256")?.msiUrl)
        assertEquals("https://example.invalid/Benchyard-1.0.0.msi", newest("Benchyard-1.0.0.msi", "Benchyard-1.0.0.msi.sha256")?.msiUrl)
    }

    @Test
    fun `with both names published the new one and its own checksum are used, in any order`() {
        val both = arrayOf("DellServerTools-1.0.0.msi", "DellServerTools-1.0.0.msi.sha256", "Benchyard-1.0.0.msi", "Benchyard-1.0.0.msi.sha256")
        for (names in listOf(both.toList(), both.reversed())) {
            val r = newest(*names.toTypedArray())!!
            assertEquals("https://example.invalid/Benchyard-1.0.0.msi", r.msiUrl)
            assertEquals("https://example.invalid/Benchyard-1.0.0.msi.sha256", r.sha256Url)
        }
    }

    @Test
    fun `a checksum of the other name never validates a package`() {
        assertNull(newest("Benchyard-1.0.0.msi", "DellServerTools-1.0.0.msi.sha256"))
        // The complete old pair is still usable when the new package lacks its checksum.
        val r = newest("Benchyard-1.0.0.msi", "DellServerTools-1.0.0.msi", "DellServerTools-1.0.0.msi.sha256")!!
        assertEquals("https://example.invalid/DellServerTools-1.0.0.msi", r.msiUrl)
        assertEquals("https://example.invalid/DellServerTools-1.0.0.msi.sha256", r.sha256Url)
    }

    @Test
    fun `the installer script reads the version from either file name`() {
        for (prefix in listOf("Benchyard", "DellServerTools")) {
            var script = ""
            WindowsUpdate.launchInstaller(File("/tmp/$prefix-1.2.3.msi"), pid = 1, appExe = null) { cmd ->
                script = String(java.util.Base64.getDecoder().decode(cmd.last()), Charsets.UTF_16LE)
            }
            assertTrue("install-1.2.3.log" in script, script)
        }
    }

    @Test
    fun `a release without an msi and checksum is ignored`() {
        serve("""{"tag_name":"windows-v1.0.0","assets":[{"name":"notes.txt","browser_download_url":"x"}]}""")
        assertNull(WindowsUpdate.checkForUpdate("0.1.0", url))
    }

    @Test
    fun `download verifies the checksum and the installer runs msiexec quietly`() {
        serve(release("windows-v0.2.0"))
        val rel = WindowsUpdate.checkForUpdate("0.1.0", url)!!
        val dest = File(Files.createTempDirectory("dst-upd").toFile(), "u.msi")
        val progress = mutableListOf<Float>()
        WindowsUpdate.download(rel, dest) { progress += it }
        assertTrue(msi.contentEquals(dest.readBytes()))
        assertNotNull(progress.lastOrNull())

        var started: List<String>? = null
        WindowsUpdate.launchInstaller(dest, pid = 4242, appExe = "C:\\Apps\\DellServerTools.exe") { started = it }
        val cmd = started!!
        assertEquals(listOf("powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-EncodedCommand"), cmd.dropLast(1))
        val script = String(java.util.Base64.getDecoder().decode(cmd.last()), Charsets.UTF_16LE)
        assertEquals(WindowsUpdate.installScript(dest, "u", 4242, "C:\\Apps\\DellServerTools.exe"), script)
    }

    @Test
    fun `the install script waits for the app, installs without UI, records the result and restarts the app`() {
        val msi = File("/tmp/it's here/DellServerTools-1.2.3.msi")
        val script = WindowsUpdate.installScript(msi, "1.2.3", 4242, "C:\\Users\\me\\AppData\\Local\\DellServerTools\\DellServerTools.exe")
        val lines = script.lines()
        val wait = lines.indexOfFirst { it.startsWith("Wait-Process -Id 4242") }
        val install = lines.indexOfFirst { "msiexec.exe" in it }
        val record = lines.indexOfFirst { it.startsWith("Set-Content") }
        val restart = lines.indexOfFirst { it.startsWith("Start-Process -FilePath 'C:") }
        assertTrue(wait in 0 until install && install < record && record < restart, script)
        // Quiet, no reboot, with a log; single quotes in the path doubled for PowerShell, double quotes for msiexec.
        assertTrue("/qn /norestart /l*v" in script, script)
        assertTrue("'/i \"' + '${msi.absolutePath.replace("'", "''")}' + '\"" in script, script)
        assertTrue("'${File(msi.absoluteFile.parentFile, WindowsUpdate.RESULT_FILE).path.replace("'", "''")}'" in lines[record], script)
        assertTrue("('1.2.3' + ' ' + \$code)" in lines[record], script)
        // Never asks for admin rights.
        assertFalse("RunAs" in script || "ALLUSERS" in script, script)
        // Run from Gradle (no launcher path): nothing to restart.
        assertTrue(WindowsUpdate.installScript(msi, "1.2.3", 1, null).lines().none { it.startsWith("Start-Process") })
    }

    @Test
    fun `a download that does not match its checksum is rejected and not kept`() {
        checksum = sha("something else".toByteArray())
        serve(release("windows-v0.2.0"))
        val rel = WindowsUpdate.checkForUpdate("0.1.0", url)!!
        val dest = File(Files.createTempDirectory("dst-upd").toFile(), "u.msi")
        assertThrows<java.io.IOException> { WindowsUpdate.download(rel, dest) }
        assertFalse(dest.exists())
        assertFalse(File(dest.path + ".part").exists())
    }
}
