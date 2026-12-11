package com.lilayam.dellservertools.alerts

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.MainActivity
import com.lilayam.dellservertools.core.JsonFileStore
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.proxmox.PinnedTls
import com.lilayam.dellservertools.core.proxmox.ProxmoxClient
import com.lilayam.dellservertools.core.proxmox.ProxmoxCredentials
import com.lilayam.dellservertools.core.proxmox.RunnersClient
import com.lilayam.dellservertools.testing.FakeProxmox
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** The runner-failure notification through the real client against the fake pve-runners API (Robolectric). */
@RunWith(AndroidJUnit4::class)
class RunnerFailureNotifierTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm = app.getSystemService(NotificationManager::class.java)
    private lateinit var pve: FakeProxmox
    private lateinit var profile: ServerProfile
    private lateinit var notifier: RunnerFailureNotifier

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        pve = FakeProxmox()
        pve.runners.statusWarnings = emptyList()
        profile = ServerProfile(id = "pve-1", name = "Host", host = "127.0.0.1", username = "root", port = pve.port, type = ServerType.PROXMOX)
        notifier = RunnerFailureNotifier(app, JsonFileStore(File(app.cacheDir, "runner-alerts-test-${System.nanoTime()}.json")))
        notifier.startWatching(profile.id)
    }

    @After
    fun tearDown() = pve.close()

    private fun check(port: Int = pve.port) = RunnerFailureNotifier.check(
        RunnersClient(ProxmoxClient("127.0.0.1", port, ProxmoxCredentials.Password("root@pam", "s3cret"),
            PinnedTls.fingerprint(pve.certificate.certificate)), "127.0.0.1", port), profile, notifier)

    private fun posted() = shadowOf(nm).allNotifications

    @Test
    fun `a newly failed runner posts one notification and the same failure never repeats`() {
        check()
        assertTrue(posted().isEmpty())

        pve.runners.statusPending = listOf("9000 (runner service failed)")
        check()
        val n = posted().single()
        assertEquals(RunnerFailureNotifier.CHANNEL, n.channelId)
        assertEquals("A runner failed", n.extras.getCharSequence("android.title").toString())
        assertEquals(Intent(app, MainActivity::class.java).component, shadowOf(n.contentIntent).savedIntent.component)
        assertEquals("pve-1", shadowOf(n.contentIntent).savedIntent.getStringExtra(NeedsYouNotifier.EXTRA_PROFILE))

        nm.cancelAll()
        check()
        assertTrue("the same failure alerts once", posted().isEmpty())
    }

    @Test
    fun `an unreachable host is not a failure and does not make a lasting failure alert again`() {
        pve.runners.statusPending = listOf("9000 (runner service failed)")
        check()
        nm.cancelAll()
        check(port = 1)
        check()
        assertTrue(posted().isEmpty())
        // Reaching nothing at all, with nothing failing before, posts nothing either.
        val other = RunnerFailureNotifier(app, JsonFileStore(File(app.cacheDir, "runner-alerts-other-${System.nanoTime()}.json")))
        other.startWatching(profile.id)
        RunnerFailureNotifier.check(RunnersClient(ProxmoxClient("127.0.0.1", 1, ProxmoxCredentials.Password("a", "b"), null), "127.0.0.1", 1), profile, other)
        assertTrue(posted().isEmpty())
    }

    @Test
    fun `a denied notification permission posts nothing and announces the failure once it is allowed`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        pve.runners.statusPending = listOf("9000 (runner service failed)")
        check()
        assertTrue(posted().isEmpty())
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        check()
        assertEquals(1, posted().size)
    }

    @Test
    fun `only watched hosts are listed`() {
        assertTrue(notifier.watch().watching("pve-1"))
        notifier.stopWatching("pve-1")
        assertFalse(notifier.watch().watching("pve-1"))
    }

    @Test
    fun `the alert is posted silent while speak mode is on and with sound otherwise`() {
        pve.runners.statusPending = listOf("9000 (runner service failed)")
        check()
        assertFalse(isSilent(posted().single()))
        nm.cancelAll()
        notifier.stopWatching(profile.id); notifier.startWatching(profile.id)
        com.lilayam.dellservertools.voice.SpeakModeActive.on = true
        try {
            check()
            assertTrue(isSilent(posted().single()))
        } finally {
            com.lilayam.dellservertools.voice.SpeakModeActive.on = false
        }
    }

    /** NotificationCompat's setSilent: no alerts from the notification itself, whatever the channel's sound. */
    private fun isSilent(n: android.app.Notification) = n.groupAlertBehavior == android.app.Notification.GROUP_ALERT_SUMMARY
}
