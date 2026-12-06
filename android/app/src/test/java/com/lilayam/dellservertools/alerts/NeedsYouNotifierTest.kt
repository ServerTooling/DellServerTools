package com.lilayam.dellservertools.alerts

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.MainActivity
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeSigner
import com.lilayam.dellservertools.testing.FakeClaudeHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * The background poll's notifications, through the real client against the fake agent (Robolectric): "Needs you" once
 * per wait and taken down when answered, "Finished" batched into one quiet notification, and where a tap goes.
 */
@RunWith(AndroidJUnit4::class)
class NeedsYouNotifierTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm = app.getSystemService(NotificationManager::class.java)
    private lateinit var agent: FakeClaudeHost
    private lateinit var client: ClaudeHostClient
    private lateinit var profile: ServerProfile
    private var now = 1_700_000_000L
    private val notifier by lazy { NeedsYouNotifier(app) { now } }

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        agent = FakeClaudeHost()
        agent.hasSessionState = true
        val secret = ClaudeSigner.newSecret()
        ClaudeHostClient.pair("127.0.0.1", agent.port, "Pixel-test", secret, "123456")
        client = ClaudeHostClient("127.0.0.1", agent.port, "Pixel-test", secret)
        profile = ServerProfile(id = "pc1", name = "Workstation", host = "127.0.0.1", username = "", port = agent.port,
            type = ServerType.LINUX_CLAUDE, deviceName = "Pixel-test")
    }

    @After
    fun tearDown() = agent.close()

    private fun posted() = shadowOf(nm).allNotifications

    private fun poll() = NeedsYouNotifier.poll(client, profile, notifier)

    @Test
    fun needsYouIsPostedOnceAndTakenDownWhenAnswered() {
        agent.startRemoteControl("myproject")
        agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "permission", "Bash: npm test",
            1_700_000_100.0)
        poll()
        assertEquals(1, posted().size)
        val n = posted().single()
        assertEquals(NeedsYouNotifier.CHANNEL_NEEDS_YOU, n.channelId)
        assertEquals("Fix the login bug needs you", n.extras.getCharSequence("android.title").toString())
        assertEquals("Permission: Bash: npm test", n.extras.getCharSequence("android.text").toString())
        assertEquals(NotificationManager.IMPORTANCE_HIGH, nm.getNotificationChannel(NeedsYouNotifier.CHANNEL_NEEDS_YOU).importance)
        // The tap opens the folder's Remote Control conversation in the Claude app.
        val tap = shadowOf(n.contentIntent).savedIntent
        assertEquals(Intent.ACTION_VIEW, tap.action)
        assertEquals("https://claude.ai/code/session_myproject", tap.dataString)

        // Polled again with the same wait: nothing new.
        poll()
        assertEquals(1, posted().size)

        // Answered in the Claude app: the alert goes.
        agent.liveSessions.clear()
        agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "working")
        poll()
        assertTrue(posted().isEmpty())
    }

    @Test
    fun withoutRemoteControlTheTapOpensTheControlDeck() {
        agent.liveSessions += FakeClaudeHost.Live("t1", null, "scratch", "needs_you", "question", "Which branch?", null)
        poll()
        val tap = shadowOf(posted().single().contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, tap.component?.className)
        assertEquals("pc1", tap.getStringExtra(NeedsYouNotifier.EXTRA_PROFILE))
    }

    @Test
    fun finishedSessionsAreBatchedIntoOneLowPriorityNotification() {
        agent.liveSessions += FakeClaudeHost.Live("a", "myproject", "Write the docs", "working")
        agent.liveSessions += FakeClaudeHost.Live("b", "myproject", "Fix the tests", "working")
        poll()
        assertTrue(posted().isEmpty())

        agent.liveSessions.clear()
        agent.liveSessions += FakeClaudeHost.Live("a", "myproject", "Write the docs", "idle")
        agent.liveSessions += FakeClaudeHost.Live("b", "myproject", "Fix the tests", "working")
        poll()
        val one = posted().single()
        assertEquals(NeedsYouNotifier.CHANNEL_FINISHED, one.channelId)
        assertEquals("Write the docs finished", one.extras.getCharSequence("android.title").toString())
        assertEquals(NotificationManager.IMPORTANCE_LOW, nm.getNotificationChannel(NeedsYouNotifier.CHANNEL_FINISHED).importance)

        agent.liveSessions.clear()
        agent.liveSessions += FakeClaudeHost.Live("a", "myproject", "Write the docs", "idle")
        agent.liveSessions += FakeClaudeHost.Live("b", "myproject", "Fix the tests", "gone")
        poll()
        // Still one notification, now for both.
        val both = posted().single()
        assertEquals("2 Claude sessions finished", both.extras.getCharSequence("android.title").toString())
        assertEquals("Fix the tests (mypc), Write the docs (mypc)", both.extras.getCharSequence("android.text").toString())

        // Opening that PC's Control Deck clears the batch.
        notifier.process(profile, "mypc", client.sessionsState(), emptyList(), foreground = true)
        assertTrue(posted().isEmpty())
        assertTrue(notifier.finished().isEmpty)
    }

    @Test
    fun whatTheDeckShowedIsNotNotifiedLater() {
        agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "input", null, 1_700_000_100.0)
        notifier.process(profile, "mypc", client.sessionsState(), emptyList(), foreground = true)
        assertTrue(posted().isEmpty())
        poll()
        assertTrue(posted().isEmpty())
    }

    @Test
    fun anAgentWithoutSessionStateIsNotAsked() {
        agent.hasSessionState = false
        poll()
        assertEquals(0, agent.liveReads)
        assertTrue(posted().isEmpty())
        assertNull(notifier.memory("pc1").takeIf { it.primed })
    }

    @Test
    fun nothingIsPostedWithoutTheNotificationPermission() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "permission", "Bash: ls", 1.0)
        poll()
        assertTrue(posted().isEmpty())
    }
}
