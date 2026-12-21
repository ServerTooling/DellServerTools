package com.lilayam.dellservertools.desktop.update

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class LinuxUpdateTest {
    private val tmp: File = Files.createTempDirectory("dst-lupd").toFile().also { it.deleteOnExit() }
    private val root = File(tmp, "root")

    private fun release(tag: String, version: String = tag.substringAfter("linux-v")) = """
        {"tag_name":"$tag","draft":false,"prerelease":false,"html_url":"https://example.invalid/$tag","assets":[
          {"name":"DellServerTools-linux-$version.tar.gz","browser_download_url":"https://example.invalid/a.tar.gz"},
          {"name":"DellServerTools-linux-$version.tar.gz.sha256","browser_download_url":"https://example.invalid/a.tar.gz.sha256"}]}"""

    @Test
    fun `only linux-v releases with a tarball count`() {
        val newest = LinuxUpdate.parseNewest("[${release("windows-v9.0.1", "9.0.1")},${release("linux-v1.2.3")},${release("linux-v1.10.0")}]")
        assertEquals("1.10.0", newest?.displayName)
        assertEquals("DellServerTools-linux-1.10.0.tar.gz", LinuxUpdate.fileName(newest!!))
        assertNull(LinuxUpdate.parseNewest("[${release("windows-v9.0.1", "9.0.1")}]"))
    }

    /** A release tarball as the build makes it: one top folder holding the app image. */
    private fun tarball(version: String, launcher: Boolean = true): File {
        val src = File(tmp, "src-$version/DellServerTools-linux-$version/bin").apply { mkdirs() }
        if (launcher) File(src, "DellServerTools").writeText("#!/bin/sh\n")
        val out = File(tmp, "dl/DellServerTools-linux-$version.tar.gz").apply { parentFile.mkdirs() }
        val p = ProcessBuilder("tar", "-czf", out.path, "-C", File(tmp, "src-$version").path, "DellServerTools-linux-$version").start()
        assertEquals(0, p.waitFor())
        return out
    }

    private fun current() = Files.readSymbolicLink(File(root, "current").toPath()).toString()

    @Test
    fun `an update unpacks next to the running version, switches current, prunes the rest and restarts`() {
        val started = mutableListOf<List<String>>()
        File(root, "app/1.0.0").mkdirs()
        File(root, "app/1.1.0").mkdirs()
        Files.createSymbolicLink(File(root, "current").toPath(), File("app/1.1.0").toPath())

        LinuxUpdate.install(tarball("1.2.0"), root, pid = 4242, installed = true, start = { started += it })

        assertEquals("app/1.2.0", current())
        assertTrue(File(root, "current/bin/DellServerTools").isFile)
        assertTrue(File(root, "app/1.1.0").isDirectory, "the running version stays")
        assertFalse(File(root, "app/1.0.0").exists(), "older ones go")
        assertFalse(File(root, "app/.unpack-1.2.0").exists())
        assertEquals("1.2.0 0", File(tmp, "dl/${WindowsUpdate.RESULT_FILE}").readText().trim())
        assertEquals(LinuxUpdate.restartCommand(4242, File(root, "current/bin/DellServerTools").path), started.single())
    }

    @Test
    fun `a package without a launcher changes nothing`() {
        File(root, "app/1.1.0").mkdirs()
        Files.createSymbolicLink(File(root, "current").toPath(), File("app/1.1.0").toPath())
        assertThrows<IOException> { LinuxUpdate.install(tarball("1.2.0", launcher = false), root, installed = true, start = { error("no restart") }) }
        assertEquals("app/1.1.0", current())
        assertFalse(File(root, "app/1.2.0").exists())
    }

    @Test
    fun `a development copy never updates itself`() {
        assertThrows<IOException> { LinuxUpdate.install(tarball("1.2.0"), root, installed = false, start = { error("no restart") }) }
    }

    @Test
    fun `the restart waits for the old process, then starts the stable launcher`() {
        val cmd = LinuxUpdate.restartCommand(7, "/x/current/bin/DellServerTools")
        assertEquals(listOf("setsid", "-f", "sh", "-c"), cmd.take(4))
        assertEquals(listOf("sh", "7", "/x/current/bin/DellServerTools"), cmd.takeLast(3))
    }
}
