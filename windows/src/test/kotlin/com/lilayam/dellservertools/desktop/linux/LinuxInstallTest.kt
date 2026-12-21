package com.lilayam.dellservertools.desktop.linux

import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LinuxInstallTest {
    private val tmp: File = Files.createTempDirectory("dst-linux").toFile().also { it.deleteOnExit() }
    private val root = File(tmp, "data/dellservertools")

    @Test
    fun `data home follows XDG_DATA_HOME then the home folder`() {
        assertEquals(File("/x"), LinuxInstall.dataHome(mapOf("XDG_DATA_HOME" to "/x"), "/h"))
        assertEquals(File("/h/.local/share"), LinuxInstall.dataHome(emptyMap(), "/h"))
    }

    @Test
    fun `only a copy running from the install folder is installed, and its launcher is the stable one`() {
        val bin = File(root, "app/1.2.3/bin").apply { mkdirs() }
        val exe = File(bin, "DellServerTools").apply { writeText("") }
        assertEquals(File(root, "current/bin/DellServerTools").path, LinuxInstall.installedLauncher(exe.path, root, linux = true))
        assertNull(LinuxInstall.installedLauncher("/usr/bin/java", root, linux = true))
        assertNull(LinuxInstall.installedLauncher(exe.path, root, linux = false))
        assertNull(LinuxInstall.installedLauncher(null, root, linux = true))
    }

    @Test
    fun `Exec values are quoted per the Desktop Entry spec`() {
        assertEquals("\"/a b/c\"", LinuxInstall.execArg("/a b/c"))
        assertEquals("\"/a\\\\\$x%%\"", LinuxInstall.execArg("/a\$x%"))
    }

    @Test
    fun `integration writes the menu entry and both file manager entries, and leaves unchanged files alone`() {
        val data = File(tmp, "data")
        val launcher = LinuxInstall.launcher(root).path
        LinuxInstall.ensureIntegration(launcher, data, root)
        val desktop = File(data, "applications/" + LinuxInstall.DESKTOP_FILE)
        val thunar = File(data, "Thunar/sendto/" + LinuxInstall.THUNAR_SENDTO)
        val nautilus = File(data, "nautilus/scripts/" + LinuxInstall.NAUTILUS_SCRIPT)
        assertTrue(desktop.readText().contains("Exec=\"$launcher\""))
        assertTrue(thunar.readText().contains("--remember %F"))
        assertTrue(nautilus.readText().contains("--remember \"\$@\""))
        assertTrue(nautilus.canExecute())
        desktop.setLastModified(1_000)
        LinuxInstall.ensureIntegration(launcher, data, root)
        assertEquals(1_000, desktop.lastModified())
    }

    @Test
    fun `no integration for a development copy`() {
        val data = File(tmp, "dev")
        LinuxInstall.ensureIntegration(null, data, root)
        assertFalse(File(data, "applications/" + LinuxInstall.DESKTOP_FILE).exists())
    }
}
