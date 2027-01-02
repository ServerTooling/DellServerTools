package com.lilayam.dellservertools.desktop.share

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Windows' stand-in for the share sheet: command line, Send to files, one running copy, and the shortcut script. */
class ShareInboxTest {
    private val dir: File = Files.createTempDirectory("dst-share").toFile()

    @Test
    fun `Send to files become one text, binary and empty files are skipped`() {
        val a = File(dir, "note.txt").apply { writeText("\uFEFFBuy oat milk") }
        val bin = File(dir, "pic.png").apply { writeBytes(byteArrayOf(1, 0, 2)) }
        val empty = File(dir, "empty.txt").apply { writeText("") }
        assertEquals(SharedText("Buy oat milk", "note.txt"), ShareInbox.fromArgs(listOf("--remember", a.path, bin.path, empty.path)))

        val b = File(dir, "two.md").apply { writeText("Second") }
        val both = ShareInbox.fromArgs(listOf("--remember", a.path, b.path))!!
        assertEquals("note.txt:\nBuy oat milk\n\ntwo.md:\nSecond", both.text)
        assertNull(both.subject)

        assertNull(ShareInbox.fromArgs(listOf("--remember", bin.path)))
        assertNull(ShareInbox.fromArgs(emptyList()))
        assertEquals(SharedText("call the dentist"), ShareInbox.fromArgs(listOf("--remember-text", "call", "the", "dentist")))
    }

    @Test
    fun `a second copy hands its text to the running one`() {
        val first = ShareInbox(dir)
        assertTrue(first.acquireSingleInstance())
        // Another process would fail the same way: the lock is held.
        val second = ShareInbox(dir)
        assertFalse(second.acquireSingleInstance())
        second.post(SharedText("from Send to", "a.txt"))
        assertTrue(first.drain())
        assertEquals(SharedText("from Send to", "a.txt"), first.pending.value)
        first.consume()
        // Just "show the window": nothing to remember, but the window still comes to the front.
        second.post(null)
        assertTrue(first.drain())
        assertNull(first.pending.value)
        assertFalse(first.drain())
    }

    @Test
    fun `the Send to shortcut script quotes paths for PowerShell`() {
        val s = SendToShortcut.script(File("C:\\Users\\o'brien\\SendTo\\${SendToShortcut.NAME}"), "C:\\Apps\\DellServerTools.exe")
        assertTrue(s.contains("'C:\\Users\\o''brien\\SendTo\\Claude memory (Benchyard).lnk'"), s)
        assertTrue(s.contains("\$s.Arguments = '--remember'"), s)
        assertEquals(File("C:\\Roaming", "Microsoft\\Windows\\SendTo"), SendToShortcut.folder(mapOf("APPDATA" to "C:\\Roaming")))
        assertNull(SendToShortcut.folder(emptyMap()))
    }

    @Test
    fun `the renamed Send to shortcut replaces the one of the earlier name`() {
        val sendTo = File(dir, "SendTo").apply { mkdirs() }
        val old = File(sendTo, SendToShortcut.LEGACY_NAME).apply { writeText("old") }
        val created = mutableListOf<File>()
        val marker = File(dir, "data/${SendToShortcut.MARKER}")
        SendToShortcut.ensure(sendTo, "C:\\Apps\\Benchyard\\Benchyard.exe", marker) { created += it; it.writeText("new") }
        assertFalse(old.exists())
        assertEquals(listOf(File(sendTo, "Claude memory (Benchyard).lnk")), created)
        // Already there: nothing is made again, and a leftover old one is still removed.
        old.writeText("old again")
        SendToShortcut.ensure(sendTo, "C:\\Apps\\Benchyard\\Benchyard.exe", marker) { created += it }
        assertFalse(old.exists())
        assertEquals(1, created.size)
    }

    @Test
    fun `a Send to shortcut made for the launcher before the rename is made again for the new one`() {
        val sendTo = File(dir, "SendTo").apply { mkdirs() }
        val link = File(sendTo, SendToShortcut.NAME).apply { writeText("points at DellServerTools.exe") }
        val marker = File(dir, "data/${SendToShortcut.MARKER}")
        val created = mutableListOf<File>()
        // A shortcut from before the marker existed: its launcher is unknown, so it is made again.
        SendToShortcut.ensure(sendTo, "C:\\Apps\\Benchyard\\Benchyard.exe", marker) { created += it; it.writeText("new") }
        assertEquals(listOf(link), created)
        assertEquals("C:\\Apps\\Benchyard\\Benchyard.exe", marker.readText())
        // Made for another launcher (the upgrade moved it): made again.
        marker.writeText("C:\\Apps\\DellServerTools\\DellServerTools.exe")
        SendToShortcut.ensure(sendTo, "C:\\Apps\\Benchyard\\Benchyard.exe", marker) { created += it; it.writeText("new") }
        assertEquals(2, created.size)
        // A failed attempt leaves the marker alone, so the next start tries again.
        link.delete()
        marker.writeText("C:\\Apps\\DellServerTools\\DellServerTools.exe")
        SendToShortcut.ensure(sendTo, "C:\\Apps\\Benchyard\\Benchyard.exe", marker) { error("PowerShell failed") }
        assertEquals("C:\\Apps\\DellServerTools\\DellServerTools.exe", marker.readText())
    }
}
