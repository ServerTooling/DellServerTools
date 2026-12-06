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
    fun `a release without an msi and checksum is ignored`() {
        serve("""{"tag_name":"windows-v1.0.0","assets":[{"name":"notes.txt","browser_download_url":"x"}]}""")
        assertNull(WindowsUpdate.checkForUpdate("0.1.0", url))
    }

    @Test
    fun `download verifies the checksum and installer command uses msiexec`() {
        serve(release("windows-v0.2.0"))
        val rel = WindowsUpdate.checkForUpdate("0.1.0", url)!!
        val dest = File(Files.createTempDirectory("dst-upd").toFile(), "u.msi")
        val progress = mutableListOf<Float>()
        WindowsUpdate.download(rel, dest) { progress += it }
        assertTrue(msi.contentEquals(dest.readBytes()))
        assertNotNull(progress.lastOrNull())

        var started: List<String>? = null
        WindowsUpdate.launchInstaller(dest) { started = it }
        assertEquals(listOf("msiexec", "/i", dest.absolutePath), started)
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
