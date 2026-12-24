package com.lilayam.dellservertools.desktop.storage

import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class KeyringProtectorTest {
    private val dir: File = Files.createTempDirectory("dst-keyring").toFile().also { it.deleteOnExit() }

    private class FakeKeyring(var value: String? = null, val broken: Boolean = false) : Keyring {
        var stores = 0
        override fun lookup(): String? { if (broken) error("no keyring"); return value }
        override fun store(value: String) { if (broken) error("no keyring"); stores++; this.value = value }
    }

    private fun marker() = File(dir, KeyringProtector.MARKER).readText().trim()

    @Test
    fun `a new install keeps its key in the keyring, never in a file`() {
        val ring = FakeKeyring()
        val p = KeyringProtector.choose(dir) { ring }
        val sealed = p.protect("s3cret".toByteArray())
        assertNotNull(ring.value)
        assertEquals(1, ring.stores)
        assertEquals("keyring", marker())
        assertFalse(File(dir, "dev-secret.key").exists())
        // A restart reads the same key back.
        assertArrayEquals("s3cret".toByteArray(), KeyringProtector.choose(dir) { ring }.unprotect(sealed))
        assertEquals(1, ring.stores)
    }

    @Test
    fun `no keyring falls back to a key file and stays with it`() {
        val p = KeyringProtector.choose(dir) { FakeKeyring(broken = true) }
        val sealed = p.protect("x".toByteArray())
        assertEquals("file", marker())
        assertTrue(File(dir, "dev-secret.key").isFile)
        val working = FakeKeyring()
        assertArrayEquals("x".toByteArray(), KeyringProtector.choose(dir) { working }.unprotect(sealed))
        assertEquals(0, working.stores, "a later keyring never replaces the file key")
    }

    @Test
    fun `an existing key file is kept`() {
        val sealed = FileKeyProtector(File(dir, "dev-secret.key")).protect("y".toByteArray())
        val ring = FakeKeyring()
        assertArrayEquals("y".toByteArray(), KeyringProtector.choose(dir) { ring }.unprotect(sealed))
        assertEquals("file", marker())
        assertEquals(0, ring.stores)
    }

    @Test
    fun `a key that went missing from the keyring is an error, not a new key`() {
        val ring = FakeKeyring()
        val sealed = KeyringProtector.choose(dir) { ring }.protect("z".toByteArray())
        ring.value = null
        assertThrows<IllegalStateException> { KeyringProtector.choose(dir) { ring }.unprotect(sealed) }
        assertEquals(1, ring.stores)
    }
}
