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
import com.lilayam.dellservertools.core.claude.FinishedBatch
import com.lilayam.dellservertools.core.claude.LiveSession
import com.lilayam.dellservertools.core.claude.LiveState
import com.lilayam.dellservertools.core.claude.NeedsYouReason
import java.util.concurrent.CyclicBarrier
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
    fun theTapOnAWaitCarriesTheSessionAndIsOwnedByIt() {
        agent.liveSessions += FakeClaudeHost.Live("t1", "myproject", "scratch", "needs_you", "question", "Which branch?", null)
        agent.liveSessions += FakeClaudeHost.Live("t2", "myproject", "other", "needs_you", "question", "Which tag?", null)
        poll()
        val taps = posted().map { shadowOf(it.contentIntent).savedIntent }
        assertEquals(setOf("t1", "t2"), taps.map { it.getStringExtra(NeedsYouNotifier.EXTRA_SESSION) }.toSet())
        assertEquals(setOf("myproject"), taps.map { it.getStringExtra(NeedsYouNotifier.EXTRA_FOLDER) }.toSet())
        // Extras don't tell PendingIntents apart: the data does.
        assertEquals(2, taps.map { it.dataString }.toSet().size)
        assertEquals(NeedsYouNotifier.refOf(taps[0])!!.sessionId, taps[0].getStringExtra(NeedsYouNotifier.EXTRA_SESSION))
    }

    @Test
    fun aBuildWaitCarriesItsRun() {
        agent.liveSessions += FakeClaudeHost.Live("b1", null, "Build", "needs_you", "permission", "Bash: make", null, run = "r1")
        poll()
        val tap = shadowOf(posted().single().contentIntent).savedIntent
        assertEquals("r1", tap.getStringExtra(NeedsYouNotifier.EXTRA_RUN))
        assertNull(tap.getStringExtra(NeedsYouNotifier.EXTRA_FOLDER))
    }

    @Test
    fun theFinishedTapCarriesTheSessionOnlyWhileOneFinished() {
        agent.liveSessions += FakeClaudeHost.Live("a", "myproject", "Write the docs", "working")
        agent.liveSessions += FakeClaudeHost.Live("b", "myproject", "Fix the tests", "working")
        poll()
        agent.liveSessions.clear()
        agent.liveSessions += FakeClaudeHost.Live("a", "myproject", "Write the docs", "idle")
        agent.liveSessions += FakeClaudeHost.Live("b", "myproject", "Fix the tests", "working")
        poll()
        val one = shadowOf(posted().single().contentIntent).savedIntent
        assertEquals("pc1", one.getStringExtra(NeedsYouNotifier.EXTRA_PROFILE))
        assertEquals("a", one.getStringExtra(NeedsYouNotifier.EXTRA_SESSION))
        assertEquals("myproject", one.getStringExtra(NeedsYouNotifier.EXTRA_FOLDER))

        agent.liveSessions.clear()
        agent.liveSessions += FakeClaudeHost.Live("a", "myproject", "Write the docs", "idle")
        agent.liveSessions += FakeClaudeHost.Live("b", "myproject", "Fix the tests", "gone")
        poll()
        val many = shadowOf(posted().single().contentIntent).savedIntent
        assertEquals("pc1", many.getStringExtra(NeedsYouNotifier.EXTRA_PROFILE))
        assertNull(many.getStringExtra(NeedsYouNotifier.EXTRA_SESSION))

        // Opening one session straight from its alert reads that one only.
        notifier.opened(profile.id, "a")
        assertEquals(listOf("b"), notifier.finished().items.map { it.sessionId })
        notifier.opened(profile.id, "b")
        assertTrue(posted().isEmpty())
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
        notifier.seen(profile.id, client.sessionsState())
        assertTrue(posted().isEmpty())
        assertTrue(notifier.finished().isEmpty)
    }

    @Test
    fun whatTheDeckShowedIsNotNotifiedLater() {
        agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "input", null, 1_700_000_100.0)
        notifier.seen(profile.id, client.sessionsState())
        assertTrue(posted().isEmpty())
        poll()
        assertTrue(posted().isEmpty())
    }

    @Test
    fun aFailedCheckKeepsTheAlertsItKnew() {
        agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "input", null, 1_700_000_100.0)
        agent.liveSessions += FakeClaudeHost.Live("w1", "myproject", "Write the docs", "working")
        poll()
        assertEquals(1, posted().size)
        val before = notifier.memory(profile.id)

        // A garbled answer and an error: neither is "nobody waits".
        agent.liveStateAnswer = 200 to """{"error": "internal"}"""
        assertTrue(runCatching { poll() }.isFailure)
        agent.liveStateAnswer = 500 to """{"error": "internal", "code": "internal"}"""
        assertTrue(runCatching { poll() }.isFailure)
        assertEquals(1, posted().size)
        assertEquals(before, notifier.memory(profile.id))

        // Back: the same wait isn't posted again, and the work that finished meanwhile is still noticed.
        agent.liveStateAnswer = null
        agent.liveSessions.removeIf { it.sessionId == "w1" }
        agent.liveSessions += FakeClaudeHost.Live("w1", "myproject", "Write the docs", "idle")
        poll()
        assertEquals(listOf(NeedsYouNotifier.CHANNEL_NEEDS_YOU, NeedsYouNotifier.CHANNEL_FINISHED).sorted(),
            posted().map { it.channelId }.sorted())
    }

    @Test
    fun theDeckMarksOnlyWhatItShowedAndKeepsThePollsRecord() {
        agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "input", null, 1_700_000_100.0)
        agent.liveSessions += FakeClaudeHost.Live("w1", "myproject", "Write the docs", "working")
        poll()
        assertEquals(1, posted().size)
        // The deck showed only a new wait in s2 (a list read before s1 waited, say).
        val s2 = LiveSession("s2", "myproject", "Other", LiveState.NEEDS_YOU, NeedsYouReason.INPUT, waitingSince = 1_700_000_200.0)
        notifier.seen(profile.id, listOf(s2))
        // s1's alert, which the deck never showed, stays up and isn't posted twice; s2 isn't posted at all; w1
        // finishing is still noticed.
        agent.liveSessions += FakeClaudeHost.Live("s2", "myproject", "Other", "needs_you", "input", null, 1_700_000_200.0)
        agent.liveSessions.removeIf { it.sessionId == "w1" }
        agent.liveSessions += FakeClaudeHost.Live("w1", "myproject", "Write the docs", "idle")
        poll()
        assertEquals(listOf(NeedsYouNotifier.CHANNEL_NEEDS_YOU, NeedsYouNotifier.CHANNEL_FINISHED).sorted(),
            posted().map { it.channelId }.sorted())
        assertEquals(setOf("s1", "s2"), notifier.memory(profile.id).alerted.keys)
    }

    @Test
    fun theWorkerAndTheDeckNeverOverwriteEachOthersRecord() {
        // The worker and the deck each make their own notifier; their updates of the shared record run at once.
        val profiles = (1..FinishedBatch.MAX_ITEMS).map { profile.copy(id = "pc$it") }
        val working = listOf(LiveSession("w", "myproject", "Write the docs", LiveState.WORKING))
        val idle = listOf(LiveSession("w", "myproject", "Write the docs", LiveState.IDLE))
        repeat(20) { round ->
            profiles.forEach { NeedsYouNotifier(app) { now }.process(it, "mypc", working, emptyList()) }
            val seenIds = profiles.indices.map { "s$round-$it" }
            val start = CyclicBarrier(profiles.size * 2)
            val threads = profiles.flatMapIndexed { i, p ->
                listOf(
                    // A background poll of each PC: its session finished.
                    Thread { start.await(); NeedsYouNotifier(app) { now }.process(p, "mypc", idle, emptyList()) },
                    // The deck on PC 1 marking what it showed, at the same moment.
                    Thread {
                        start.await()
                        NeedsYouNotifier(app) { now }.seen("pc-deck", listOf(LiveSession(seenIds[i], null, "x",
                            LiveState.NEEDS_YOU, waitingSince = 1.0)))
                    },
                )
            }
            threads.forEach { it.start() }
            threads.forEach { it.join() }
            assertEquals("round $round", profiles.size, notifier.finished().items.size)
            assertTrue("round $round", notifier.memory("pc-deck").alerted.keys.containsAll(seenIds))
            // Read: the next round starts from an empty batch.
            profiles.forEach { notifier.seen(it.id, emptyList()) }
        }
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
