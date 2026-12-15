package com.lilayam.dellservertools.desktop.update

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UpdateControllerTest {
    private val scope = CoroutineScope(Dispatchers.Default + Job())
    private val dir: File = Files.createTempDirectory("dst-upd-ctl").toFile()
    private val release = WindowsRelease(listOf(1, 2, 0), "windows-v1.2.0", "m", "s", "p")

    @AfterEach
    fun tearDown() = scope.cancel()

    private fun waitFor(what: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!what()) {
            check(System.currentTimeMillis() < until) { "timed out" }
            Thread.sleep(10)
        }
    }

    private fun controller(
        installed: String = "1.1.0",
        check: (String) -> WindowsRelease? = { null },
        launch: (File) -> Unit = {},
        now: () -> Long = { 0L },
        announce: (String) -> Unit = {},
    ) = UpdateController(scope, installed, check, download = { _, f, _ -> f.parentFile.mkdirs(); f.writeText("msi") },
        launch = launch, downloadDir = dir, now = now, announce = announce)

    private fun result(text: String) = File(dir, WindowsUpdate.RESULT_FILE).writeText(text)

    @Test
    fun `the next start reports how the quiet install went, once`() {
        result("1.2.0 0")
        assertEquals("Updated to version 1.2.0.", controller(installed = "1.2.0").state.value.message)
        assertFalse(File(dir, WindowsUpdate.RESULT_FILE).exists())
        assertNull(controller(installed = "1.2.0").state.value.message)

        result("1.2.0 1603")
        val failed = controller().state.value.message!!
        assertTrue("1603" in failed && dir.path in failed, failed)
        result("1.2.0 1602")
        assertEquals("The update to 1.2.0 was cancelled.", controller().state.value.message)
        // The app exited for the installer, which never wrote back.
        result("1.2.0 pending")
        assertTrue("did not finish" in controller().state.value.message!!)
    }

    @Test
    fun `install marks the update pending before handing over, then exits`() {
        var seen: String? = null
        var exited = false
        val c = controller(check = { release }, launch = { seen = File(dir, WindowsUpdate.RESULT_FILE).readText() })
        c.checkNow()
        waitFor { c.state.value.available != null }
        c.install { exited = true }
        waitFor { exited }
        assertEquals("1.2.0 pending\n", seen)
    }

    @Test
    fun `automatic checks run at most every few hours`() {
        var clock = 1_000L
        var checks = 0
        val c = controller(check = { checks++; null }, now = { clock })
        c.checkIfDue()
        waitFor { checks == 1 && !c.state.value.checking }
        c.checkIfDue()
        clock += UpdateController.CHECK_EVERY_MS - 1
        c.checkIfDue()
        Thread.sleep(50)
        assertEquals(1, checks)
        assertNull(c.state.value.message, "an automatic check doesn't say 'up to date'")
        clock += 1
        c.checkIfDue()
        waitFor { checks == 2 }
    }

    @Test
    fun `a new version is announced once in the tray, and a tray check always answers`() {
        val said = CopyOnWriteArrayList<String>()
        var next: WindowsRelease? = release
        val c = controller(check = { next }, announce = { said += it })
        c.checkNow(manual = false)
        waitFor { said.size == 1 && !c.state.value.checking }
        c.checkNow(manual = false)
        waitFor { !c.state.value.checking }
        Thread.sleep(50)
        assertEquals(1, said.size)
        assertTrue("1.2.0" in said[0])
        c.checkNow(fromTray = true)
        waitFor { said.size == 2 }
        next = null
        waitFor { !c.state.value.checking }
        c.checkNow(fromTray = true)
        waitFor { said.size == 3 }
        assertEquals(UpdateController.UP_TO_DATE, said[2])
    }
}
