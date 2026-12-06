package com.lilayam.dellservertools.desktop.storage

import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.desktop.Services
import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class StoresTest {
    private val dir: File = Files.createTempDirectory("dst-test").toFile().also { it.deleteOnExit() }

    private fun services() = Services.open(dir)

    @Test
    fun `app data folder follows APPDATA then XDG then home`() {
        assertEquals(File(dir, "a/DellServerTools"), AppDirs.default(mapOf("APPDATA" to File(dir, "a").path), "/nope"))
        assertEquals(File(dir, "x/DellServerTools"), AppDirs.default(mapOf("XDG_CONFIG_HOME" to File(dir, "x").path), "/nope"))
        assertEquals(File(dir, "h/.config/DellServerTools"), AppDirs.default(emptyMap(), File(dir, "h").path))
    }

    @Test
    fun `profiles survive a restart and secrets never touch the profile file`() {
        val s = services()
        val idrac = ServerProfile(type = ServerType.IDRAC6, name = "R710", host = "192.0.2.10", username = "root", rememberPassword = true)
        s.save(idrac, "hunter2-secret")
        val pve = ServerProfile(type = ServerType.PROXMOX, name = "pve", host = "192.0.2.11", username = "root", rememberPassword = false)
        s.save(pve, "not-kept")

        val again = services()
        assertEquals(listOf("R710", "pve"), again.profiles.value.map { it.name })
        assertEquals("hunter2-secret", again.storedSecret(idrac))
        assertNull(again.storedSecret(pve))
        assertFalse(File(dir, "profiles.json").readText().contains("hunter2-secret"))
        assertFalse(File(dir, "secrets.json").readText().contains("hunter2-secret"))
    }

    @Test
    fun `editing with a blank secret keeps the stored one, unticking remember forgets it, delete removes it`() {
        val s = services()
        val p = ServerProfile(type = ServerType.IDRAC6, name = "a", host = "192.0.2.10", username = "root", rememberPassword = true)
        s.save(p, "one")
        s.save(p.copy(name = "renamed"), "")
        assertEquals("one", s.storedSecret(p))
        s.save(p.copy(rememberPassword = false), "")
        assertNull(s.storedSecret(p))
        s.save(p, "two")
        s.delete(p.id)
        assertTrue(services().profiles.value.isEmpty())
        assertNull(SecretStore.forCurrentOs(dir).load(p.id, SecretKind.PASSWORD))
    }

    @Test
    fun `api token secrets are kept apart from passwords`() {
        val s = services()
        val p = ServerProfile(type = ServerType.PROXMOX, name = "pve", host = "192.0.2.11", username = "root", apiTokenId = "root@pam!app", rememberPassword = true)
        s.save(p, "token-secret")
        assertEquals("token-secret", s.secrets.load(p.id, SecretKind.API_TOKEN))
        assertNull(s.secrets.load(p.id, SecretKind.PASSWORD))
    }

    @Test
    fun `trust store remembers fingerprints across instances`() {
        TrustStore(File(dir, "trust.json")).save(TrustStore.tlsId("192.0.2.10", 443), "SHA256:abc")
        assertEquals("SHA256:abc", TrustStore(File(dir, "trust.json")).fingerprintFor("tls:192.0.2.10:443"))
        assertNull(TrustStore(File(dir, "trust.json")).fingerprintFor("tls:other:1"))
    }

    @Test
    fun `fallback protector round-trips, is randomised, and a tampered blob reads as absent`() {
        val p = FileKeyProtector(File(dir, "k"))
        val a = p.protect("pw".toByteArray())
        assertFalse(a.contentEquals(p.protect("pw".toByteArray())))
        assertEquals("pw", String(p.unprotect(a)))
        val store = SecretStore(File(dir, "s.json"), p)
        store.save("id", SecretKind.PASSWORD, "pw")
        val tampered = File(dir, "s.json").readText().replace(Regex("\"[A-Za-z0-9+/=]{20,}\""), "\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\"")
        File(dir, "s.json").writeText(tampered)
        assertNull(store.load("id", SecretKind.PASSWORD))
    }

    @Test
    fun `dpapi round-trips on Windows`() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"), "DPAPI only exists on Windows")
        val p = DpapiProtector()
        val blob = p.protect("pw".toByteArray())
        assertFalse(String(blob, Charsets.ISO_8859_1).contains("pw"))
        assertEquals("pw", String(p.unprotect(blob)))
        assertNotNull(blob)
    }
}
