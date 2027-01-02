package com.lilayam.dellservertools.e2e

import android.Manifest
import android.content.ClipboardManager
import android.os.Build
import android.text.format.DateFormat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.core.claude.LongMessage
import com.lilayam.dellservertools.core.claude.ChatTime
import com.lilayam.dellservertools.testing.FakeClaudeHost
import com.lilayam.dellservertools.core.voice.VoiceName
import com.lilayam.dellservertools.testing.ScriptedSpeech
import com.lilayam.dellservertools.ui.SpeakSettings
import com.lilayam.dellservertools.ui.ClaudeChatViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.ZoneId

/**
 * In-app chats on a Linux PC: switching a folder to in-app, typing with Claude (replies, a permission question,
 * a shared file), and speak mode with scripted speech engines against the fake agent's scripted Claude.
 */
@RunWith(AndroidJUnit4::class)
class ClaudeChatE2ETest : E2ETest() {
    private lateinit var agent: FakeClaudeHost
    private lateinit var speech: ScriptedSpeech

    @Before
    fun startAgent() {
        agent = FakeClaudeHost().apply { hasChat = true }
        speech = ScriptedSpeech(autoFinish = false)
        ClaudeChatViewModel.speechFactory = { _ -> speech.input to speech.output }
        ClaudeChatViewModel.startService = false
        ClaudeChatViewModel.micGranted = { true }
        ClaudeChatViewModel.askMicForTests = null
        // On a device, speak mode asks for the mic: grant it, or the system dialog covers the app for this and later tests.
        if (Build.FINGERPRINT != "robolectric") {
            val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
            ui.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) ui.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    @After
    fun stopAgent() {
        agent.close()
        speech.close()
        ClaudeChatViewModel.startService = true
        ClaudeChatViewModel.micGranted = realMicGranted
        ClaudeChatViewModel.askMicForTests = null
    }

    private val realMicGranted = ClaudeChatViewModel.micGranted

    private fun tapInDeck(tag: String) = deckTap(tag)

    private fun pairAndOpen() {
        launch()
        // The add button can be below Robolectric's small screen once the home list has a few devices.
        waitUntil { compose.onAllNodes(hasScrollToNodeAction()).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasTestTag("add-linux-claude"))
        waitForText("Linux PC (Claude)")
        tap("add-linux-claude")
        waitForText("Pairing code")
        type("field-name", "Workstation")
        type("field-host", "127.0.0.1")
        type("field-port", agent.port.toString(), replace = true)
        type("field-pair-code", "123456")
        tap("save")
        // Its own card (another test's PC can still be on the list), scrolled to on Robolectric's small screen.
        val card = hasText("Linux · Claude · 127.0.0.1:${agent.port}", substring = true)
        waitUntil {
            runCatching { compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(card) }.isSuccess
        }
        compose.onNodeWithText("Linux · Claude · 127.0.0.1:${agent.port}").performClick()
        waitForText("Claude · Linux PC")
    }

    /** Switches myproject to in-app from its card; the chat opens. */
    private fun switchToInApp() {
        tapInDeck("mode-app-myproject")
        waitForTag("mode-confirm-myproject")
        compose.onNodeWithTag("mode-confirm-myproject").performClick()
        waitForTag("chat-input")
        // A chat that is just opening isn't "reconnecting".
        assertTrue(compose.onAllNodes(hasTestTag("chat-offline")).fetchSemanticsNodes().isEmpty())
        assertEquals("app", agent.mode("myproject"))
    }

    private fun send(text: String) {
        type("chat-input", text)
        tap("chat-send")
    }

    @Test
    fun typeWithClaude() {
        pairAndOpen()
        switchToInApp()
        waitForTag("chat-empty")

        send("hello there")
        waitForText("You said: hello there")
        assertEquals(false, agent.chat.sent.single().voice)

        // A long chat the PC compacted: one muted line, and the chat isn't left "working".
        send("compact now")
        waitForTag("chat-compacted")
        compose.onNodeWithText("Summarized to stay fast (182k → 22k)").assertExists()
        waitUntil { compose.onAllNodes(hasTestTag("chat-working")).fetchSemanticsNodes().isEmpty() }

        // A permission question: allowed once from its card.
        send("needs permission")
        waitForTag("permission-allow")
        compose.onNodeWithText("npm test").assertExists()  // the command, without the tool name
        tap("permission-allow")
        waitForText("npm test: 12 passed.")
        assertTrue(agent.chat.answers.single().endsWith(" allow"))

        // A file Claude shares shows as a card that opens on the phone.
        send("share the report")
        waitForTag("file-report.txt")
        waitForText("Here is the report.")
    }

    @Test
    fun helpersShowLiveAboveTheMessageBoxAndOpenTheirLogs() {
        pairAndOpen()
        switchToInApp()
        agent.chat.eventTime = System.currentTimeMillis() / 1000.0 - 250  // helpers started 4 minutes ago
        send("start helpers for the tests and the CI logs")
        waitForText("I started two helpers: one runs the tests, one reads the CI logs.")
        val chat = agent.chat.ids().single()
        // Two running: one line above the message box names the count and the one running longest.
        waitForTag("helpers-strip")
        compose.onNodeWithText("2 helpers · Run the tests · 4m", substring = true).assertExists()

        agent.chat.helperStep(chat, "htests", "Bash: go test ./...")
        agent.chat.helperSaid(chat, "htests", "42 of 42 tests pass so far.")
        tap("helpers-strip")
        waitForTag("helpers-sheet")
        compose.onNodeWithText("// RUNNING · 2").assertExists()
        waitForText("Bash: go test ./...")

        // A helper's log: what it ran and wrote, followed while it runs.
        tap("helper-htests")
        waitForTag("helper-log")
        waitForTag("helper-line-tool")
        compose.onNodeWithText("› Bash: go test ./...").assertExists()
        compose.onNodeWithText("42 of 42 tests pass so far.").assertExists()
        compose.onNodeWithText("following live", substring = true).assertExists()
        agent.chat.helperSaid(chat, "htests", "Done: all pass.")
        agent.chat.helperEnd(chat, "htests", "completed", "All 42 tests pass.")
        waitForTag("helper-log-summary")
        waitForText("Done: all pass.")
        val reads = agent.chat.helperReads
        Thread.sleep(4000)
        assertEquals("an ended helper's log is read no more", reads, agent.chat.helperReads)
        tap("helper-log-close")
        waitUntil { compose.onAllNodes(hasTestTag("helper-log")).fetchSemanticsNodes().isEmpty() }
        waitUntil { compose.onAllNodes(hasTestTag("helpers-sheet")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("// FINISHED · 1").assertExists()
        compose.onNodeWithText("Done · All 42 tests pass.").assertExists()
        tap("helpers-close")
        waitUntil { compose.onAllNodes(hasTestTag("helpers-sheet")).fetchSemanticsNodes().isEmpty() }

        // One still runs: the strip says so. The chat's "Ran 2 agents" line opens each agent's log too.
        waitForText("1 helper · Read the CI logs", substring = true)
        compose.onNodeWithText("▸ Ran 2 agents").performClick()
        waitUntil { compose.onAllNodes(hasTestTag("tool-open-log")).fetchSemanticsNodes().size == 2 }
        compose.onAllNodes(hasTestTag("tool-open-log")).onFirst().performClick()
        waitForTag("helper-log-summary")
        compose.onNodeWithText("All 42 tests pass.").assertExists()
        tap("helper-log-close")

        // None running: the strip goes; the menu still lists them.
        agent.chat.helperEnd(chat, "hlogs", "failed", "The CI log was not there.")
        waitUntil { compose.onAllNodes(hasTestTag("helpers-strip")).fetchSemanticsNodes().isEmpty() }
        tap("chat-more")
        waitForTag("chat-helpers")
        tap("chat-helpers")
        waitForTag("helpers-sheet")
        compose.onNodeWithText("// FINISHED · 2").assertExists()
        compose.onNodeWithText("Failed · The CI log was not there.").assertExists()
        // Helpers and their logs never become chat messages.
        assertTrue(compose.onAllNodesWithText("42 of 42 tests pass so far.").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun aMessageTheAgentRefusesAsTooLongSaysWhyAndKeepsItsText() {
        pairAndOpen()
        switchToInApp()
        agent.chatSendMaxBody = 4096  // an older agent: a pasted log is a 413
        val log = "error: line\n".repeat(500)
        send(log)
        waitForTag("msg-fail-reason")
        compose.onNodeWithText("Not sent").assertExists()
        compose.onNodeWithTag("msg-fail-reason").assertTextEquals("Too long for this PC's agent. Attach it as a file instead.")
        assertTrue(compose.onAllNodes(hasTestTag("msg-retry")).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("error: line", substring = true).assertExists()
        assertTrue(agent.chat.sent.isEmpty())
        // The long reason wraps beside Discard instead of squeezing it to one letter per line.
        // size, not boundsInRoot: the row can sit below Robolectric's small window, where bounds are clipped to zero.
        val discard = compose.onNodeWithTag("msg-discard").fetchSemanticsNode().size
        assertTrue("Discard is squeezed: $discard", discard.width > discard.height)
        // The bubble is folded, so the reason sits right under it; "Show all" unfolds the whole text and back.
        compose.onNodeWithTag("msg-expand").assertTextEquals("Show all (500 lines)")
        compose.onNodeWithText(LongMessage.preview(log)!!).assertExists()
        compose.onNodeWithTag("msg-expand").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.onNodeWithText(log.trimEnd(), substring = true).assertExists()  // shown as sent: the trailing newline trimmed
        compose.onNodeWithTag("msg-expand").assertTextEquals("Show less")
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.onNodeWithText(LongMessage.preview(log)!!).assertExists()
    }

    @Test
    fun messagesShowWhenTheyWereSent() {
        pairAndOpen()
        switchToInApp()
        val now = System.currentTimeMillis() / 1000.0
        // Expected labels use the screen's own inputs; ChatTimeTest pins the exact formats.
        fun label(t: Double) = ChatTime.label(t, Instant.now(), ZoneId.systemDefault(), DateFormat.is24HourFormat(context))!!
        fun timeOf(tag: String): String {
            waitForTag(tag)
            return compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString { it.text }
        }

        // An older day: the date shows with the time.
        agent.chat.eventTime = 1_700_000_000.0
        send("hello there")
        waitForText("You said: hello there")
        assertEquals(label(1_700_000_000.0), timeOf("chat-time-u1"))
        assertEquals(label(1_700_000_000.0), timeOf("chat-time-a2"))
        assertTrue(timeOf("chat-time-u1").contains("2023"))

        // A helper wakes Claude: its reply gets a time too (today's, so only the time).
        agent.chat.eventTime = now
        agent.chat.wake(agent.chat.ids().single(), "The helper finished.")
        waitForText("The helper finished.")
        assertEquals(label(now), timeOf("chat-time-a4"))

        // Events without a time (older data): no label, and nothing breaks.
        agent.chat.eventTime = 0.0
        send("no clock")
        waitForText("You said: no clock")
        compose.onNodeWithTag("chat-time-u6").assertDoesNotExist()
        compose.onNodeWithTag("chat-time-a7").assertDoesNotExist()
    }

    @Test
    fun repliesShowTheirMarkdownFormatted() {
        pairAndOpen()
        switchToInApp()
        agent.chat.replies += "## Plan\nThis is **important** and `code`.\n\n- first item\n- second item\n\n" +
            "See [the docs](https://example.com/docs).\n\n| Name | Size |\n|---|---:|\n| `a.txt` | 12 |"
        send("show me formatting")
        waitForTag("md-table")
        compose.onNodeWithTag("md-heading").assertTextEquals("Plan")
        compose.onNodeWithText("This is important and code.").assertExists()
        compose.onNodeWithText("first item").assertExists()
        compose.onNodeWithTag("md-list").assertExists()
        compose.onNodeWithText("a.txt").assertExists()
        // None of the markup itself is on screen.
        for (raw in listOf("**", "|---|", "](", "## ", "- first", "`")) {
            assertTrue(raw, compose.onAllNodes(hasText(raw, substring = true)).fetchSemanticsNodes().isEmpty())
        }
        // The link is a real link: its text carries the URL and it can be tapped.
        val docs = compose.onNodeWithText("See the docs.").fetchSemanticsNode()
        val text = docs.config[SemanticsProperties.Text].single()
        val link = text.getLinkAnnotations(0, text.length).single().item as LinkAnnotation.Url
        assertEquals("https://example.com/docs", link.url)
        assertTrue(compose.onAllNodes(hasClickAction() and hasAnyAncestor(hasText("See the docs.")), useUnmergedTree = true)
            .fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun reactToAReplyWithALongPress() {
        agent.hasReactions = true
        pairAndOpen()
        switchToInApp()
        send("should I deploy")
        waitForText("You said: should I deploy")

        // Long-press the reply: the emoji row; a heart is silent (no turn) and shows as a chip under the reply.
        compose.onNodeWithTag("msg-claude").performTouchInput { longClick() }
        waitForTag("msg-react-row")
        tap("react-heart")
        waitForTag("msg-reaction")
        compose.onNodeWithTag("msg-reaction").assertContentDescriptionEquals("Reacted ❤️")
        assertTrue(compose.onAllNodes(hasTestTag("msg-react-row")).fetchSemanticsNodes().isEmpty())
        val reply = agent.chat.reactions.single().substringBefore(' ')
        assertEquals("$reply ❤️", agent.chat.reactions.single())
        assertEquals(1, agent.chat.sent.size)

        // 👍 replaces it and, on the latest reply, answers Claude: a small "reacted" line, then Claude's next reply.
        compose.onNodeWithTag("msg-claude").performTouchInput { longClick() }
        waitForTag("react-thumbs-up")
        tap("react-thumbs-up")
        waitForTag("msg-reacted")
        compose.onNodeWithTag("msg-reacted").assertTextContains("👍 reacted")
        waitUntil { agent.chat.sent.size == 2 }
        assertTrue(agent.chat.sent.last().text.startsWith("[Reaction] 👍 on your message:"))
        assertEquals(listOf("$reply ❤️", "$reply 👍"), agent.chat.reactions)

        // The same emoji again removes it.
        waitUntil { compose.onAllNodes(hasTestTag("msg-reaction")).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(hasTestTag("msg-claude")).onFirst().performTouchInput { longClick() }
        waitForTag("react-thumbs-up")
        tap("react-thumbs-up")
        waitUntil { agent.chat.reactions.size == 3 }
        assertEquals("$reply none", agent.chat.reactions.last())
    }

    @Test
    fun aReactionWhileTheChatIsOnOlderCodeSaysItWillUpdate() {
        agent.hasReactions = true
        pairAndOpen()
        switchToInApp()
        send("hello there")
        waitForText("You said: hello there")
        agent.chat.outdated = true
        compose.onNodeWithTag("msg-claude").performTouchInput { longClick() }
        waitForTag("msg-react-row")
        tap("react-heart")
        waitForText("Couldn't react: This chat is still on older code and will update when Claude finishes the current task.")
        assertTrue(compose.onAllNodes(hasText("unknown op", substring = true)).fetchSemanticsNodes().isEmpty())
        assertTrue(agent.chat.reactions.isEmpty())
    }

    @Test
    fun noReactionsOnAnOlderAgent() {
        pairAndOpen()
        switchToInApp()
        send("hello there")
        waitForText("You said: hello there")
        compose.onNodeWithTag("msg-claude").performTouchInput { longClick() }
        compose.waitForIdle()
        assertTrue(compose.onAllNodes(hasTestTag("msg-react-row")).fetchSemanticsNodes().isEmpty())
    }

    /** The text on the phone's clipboard (read on the main thread, as Android wants). */
    private fun clipboardText(): String? {
        var text: String? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            text = context.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()
        }
        return text
    }

    private fun none(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isEmpty()

    @Test
    fun copyAVoiceReplyWholeWhileItsFullAnswerIsCollapsed() {
        agent.hasReactions = true
        pairAndOpen()
        switchToInApp()
        tap("chat-speak")
        waitForTag("speak-panel")
        press("speak-mic")
        settleUntil { speech.input.listening }
        speech.input.say("Hi, hello, can you hear me?")
        settleUntil { speech.output.spoken.isNotEmpty() }
        speech.output.finish()
        press("speak-keyboard")
        waitForTag("chat-input")
        waitForTag("msg-full-toggle")
        assertTrue(compose.onAllNodes(hasText("You said:", substring = true)).fetchSemanticsNodes().isEmpty())

        // Long-press: the emoji plus Copy and Select text.
        compose.onNodeWithTag("msg-claude").performTouchInput { longClick() }
        waitForTag("msg-actions")
        compose.onNodeWithTag("msg-react-row").assertExists()
        compose.onNodeWithTag("react-heart").assertExists()
        compose.onNodeWithTag("msg-select").assertExists()
        tap("msg-copy")
        waitForTag("msg-copied")
        assertEquals("Yes, I can hear you. You said: Hi, hello, can you hear me?", clipboardText())
        assertTrue(none("msg-actions"))
        assertTrue(agent.chat.reactions.isEmpty())
    }

    @Test
    fun copyAFoldedMessageOfYoursWhole() {
        agent.hasReactions = true
        pairAndOpen()
        switchToInApp()
        val log = "error: line\n".repeat(500)
        send(log)
        waitForText("You said:", substring = true)
        compose.onNodeWithTag("msg-expand").assertTextEquals("Show all (500 lines)")

        // Your own messages can't be reacted to: Copy and Select text only. The folded bubble is taller than
        // Robolectric's small list: scrolled to, its top is on screen.
        compose.onNodeWithTag("msg-user").performScrollTo().performTouchInput { longClick(Offset(centerX, 20f)) }
        waitForTag("msg-actions")
        assertTrue(none("msg-react-row"))
        assertTrue(none("react-heart"))
        compose.onNodeWithTag("msg-select").assertExists()
        tap("msg-copy")
        waitForTag("msg-copied")
        assertEquals(log.trimEnd(), clipboardText()?.trimEnd())
    }

    @Test
    fun selectTextInOneReplyUntilATapElsewhere() {
        agent.hasReactions = true
        pairAndOpen()
        switchToInApp()
        send("hello there")
        waitForText("You said: hello there")
        assertTrue(none("msg-selectable"))

        compose.onNodeWithTag("msg-claude").performTouchInput { longClick() }
        waitForTag("msg-actions")
        tap("msg-select")
        waitForTag("msg-selectable")
        assertTrue(none("msg-actions"))
        // Only that message: the reply's text is in it, your message isn't.
        compose.onNode(hasText("You said: hello there") and hasAnyAncestor(hasTestTag("msg-selectable")), useUnmergedTree = true)
            .assertExists()
        assertTrue(compose.onAllNodes(hasText("hello there", substring = false) and hasAnyAncestor(hasTestTag("msg-selectable")),
            useUnmergedTree = true).fetchSemanticsNodes().isEmpty())

        // A tap outside the message ends it; the long-press offers the reactions again, and they still work.
        tap("chat-input")
        waitUntil { none("msg-selectable") }
        compose.onNodeWithTag("msg-claude").performTouchInput { longClick() }
        waitForTag("msg-react-row")
        tap("react-heart")
        waitForTag("msg-reaction")
        assertTrue(agent.chat.reactions.single().endsWith(" ❤️"))
    }

    @Test
    fun stopASlowTurn() {
        pairAndOpen()
        switchToInApp()
        send("do something slow")
        waitForTag("chat-stop")
        tap("chat-stop")
        waitForTag("chat-ended")
        assertEquals(1, agent.chat.interrupts)
    }

    /**
     * Waits for the speech engines, running the main looper each round. Speak mode hops back to the main thread from
     * background threads, and under Robolectric only an idle pass runs those posts; a plain waitUntil never would.
     */
    private fun settleUntil(timeoutMs: Long = 20_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (true) {
            compose.waitForIdle()
            if (condition()) return
            if (System.currentTimeMillis() > end) {
                throw AssertionError("still waiting; speech log=${speech.log}, mic starts=${speech.input.starts}")
            }
            Thread.sleep(20)
        }
    }

    /**
     * Clicks a speak-panel button through its click action: Robolectric's small default screen can put the panel's
     * bottom row below the window, where a synthetic touch lands on nothing.
     */
    private fun press(tag: String) {
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
    }

    @Test
    fun homeTalksByTextAndVoiceAndShowsItsConnections() {
        agent.hasSessions = true
        agent.hasMoveToRemoteControl = true
        agent.hasRenameSession = true
        agent.assistant.enabled = true
        agent.assistant.connections += Triple("calendar", "started", null)
        agent.assistant.connections += Triple("notes", "failed", "Its command wasn't found on this PC.")
        pairAndOpen()
        tapInDeck("home-connections")
        waitForTag("connection-state-notes")
        compose.onNodeWithTag("connection-state-calendar").assertTextContains("Started")
        compose.onNodeWithTag("connection-error-notes").assertTextContains("Its command wasn't found on this PC.")
        press("connections-close")

        tapInDeck("home-open")
        waitForTag("chat-empty")
        compose.onNodeWithTag("chat-empty").assertTextContains("Your assistant", substring = true)
        send("hello home")
        waitForText("You said: hello home")
        // Home never moves to Remote Control (its connections only load here), so the menu has only Rename.
        tap("chat-more")
        waitForTag("chat-rename")
        assertTrue(compose.onAllNodes(hasTestTag("chat-move-rc")).fetchSemanticsNodes().isEmpty())
        press("chat-rename")
        waitForText("Cancel")
        compose.onNodeWithText("Cancel").performClick()

        tap("chat-speak")
        waitForTag("speak-panel")
        press("speak-mic")
        settleUntil { speech.input.listening }
        speech.input.say("What's next today?")
        settleUntil { speech.output.spoken.isNotEmpty() }
        assertEquals("What's next today?", agent.chat.sent.last().text)
        assertEquals(1, agent.chat.sent.map { it.chat }.distinct().size)
    }

    @Test
    fun aQuickQuestionIsANewChatWithoutSessionsOrModes() {
        agent.hasSessions = true
        agent.assistant.enabled = true
        pairAndOpen()
        tapInDeck("home-quick")
        waitForTag("chat-input")
        compose.onNodeWithTag("chat-empty").assertTextContains("Ask one thing", substring = true)
        send("how many feet in a mile")
        waitForText("You said: how many feet in a mile")
        for (tag in listOf("chat-sessions", "chat-mode")) {
            assertTrue(tag, compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isEmpty())
        }
        // "+" asks nothing: the next question just starts fresh.
        tap("chat-new")
        waitUntil { agent.chat.ids().size == 2 }
        waitForTag("chat-empty")
    }

    @Test
    fun anOlderAgentHasNoHome() {
        pairAndOpen()
        waitForDeck()
        assertTrue(compose.onAllNodes(hasTestTag("home-card")).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun speakWithClaude() {
        pairAndOpen()
        switchToInApp()
        tap("chat-speak")
        waitForTag("speak-panel")

        // Hands-free: tap the mic, the user speaks, the words go to Claude exactly, the spoken part is said.
        press("speak-mic")
        settleUntil { speech.input.listening }
        speech.input.say("Hi, hello, can you hear me?")
        settleUntil { speech.output.spoken.isNotEmpty() }
        assertEquals("Hi, hello, can you hear me?", agent.chat.sent.single().text)
        assertTrue(agent.chat.sent.single().voice)
        assertEquals(listOf("Yes, I can hear you."), speech.output.spoken)
        compose.onNodeWithTag("speak-said", useUnmergedTree = true).assertTextContains("Yes, I can hear you.")

        // While Claude talks the hint offers only manual ways to cut in, never talking over it.
        val hint = compose.onNodeWithTag("speak-hint", useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsProperties.Text].joinToString { it.text }
        assertTrue(hint, hint.contains("cut in") && hint.contains("Tap anywhere"))
        assertTrue(hint, listOf("talk", "say", "speak", "voice").none { hint.lowercase().contains(it) })
        // Talking over Claude changes nothing: the mic is off, the voice goes on.
        speech.input.say("stop")
        compose.waitForIdle()
        assertTrue(speech.output.speaking)
        assertEquals(1, agent.chat.sent.size)

        // Cut in while Claude talks: the voice stops, the mic opens, never while it was talking.
        press("speak-cut-in")
        settleUntil { speech.input.listening }
        assertTrue(speech.log.contains("stop"))

        // A permission question, asked out loud and answered with the big button.
        speech.input.say("run the permission check")
        waitForTag("speak-yes")
        compose.onNodeWithTag("speak-question", useUnmergedTree = true).assertTextContains("Allow it? Say yes or no.", substring = true)
        press("speak-yes")
        settleUntil { speech.output.spoken.lastOrNull() == "Done, all 12 tests pass." }
        assertTrue(speech.echoRisks.isEmpty())

        // Back to typing in the same chat: the spoken turns are there, with what was said out loud.
        speech.output.finish()
        press("speak-keyboard")
        waitForTag("chat-input")
        waitForTag("msg-spoken")
        send("now typed")
        waitForText("You said: now typed")
        assertEquals(listOf(true, true, false), agent.chat.sent.map { it.voice })
    }

    /**
     * "What should Claude call you?": typed in speak mode's panel, kept on the phone only (trimmed, capped), and used
     * only in the lead-in of helper news, which is said right away when nothing is awaited and the user is silent.
     */
    @Test
    fun speakCallsTheUserByTheirNameInHelperNews() {
        pairAndOpen()
        switchToInApp()
        tap("chat-speak")
        waitForTag("speak-panel")
        waitForTag("speak-name")
        assertEquals("", SpeakSettings(context).callName)  // empty by default
        type("speak-name", "  Sam  ")
        assertEquals("Sam", SpeakSettings(context).callName)
        type("speak-name", "y".repeat(80), replace = true)
        assertEquals(VoiceName.MAX_LENGTH, SpeakSettings(context).callName.length)
        type("speak-name", "Sam", replace = true)

        agent.chat.wake(agent.chat.ids().single(), "<spoken>The tests you asked for pass.</spoken>")
        settleUntil { speech.output.spoken.isNotEmpty() }
        assertEquals(listOf("Hey Sam, by the way, The tests you asked for pass."), speech.output.spoken)
        // Never sent to the PC.
        assertTrue(agent.chat.sent.none { it.text.contains("Sam") })
        // Without a name, no greeting.
        speech.output.finish()
        waitForTag("speak-name")  // shown while idle
        type("speak-name", "", replace = true)
        assertEquals("", SpeakSettings(context).callName)
        agent.chat.wake(agent.chat.ids().single(), "<spoken>The docs are done.</spoken>")
        settleUntil { speech.output.spoken.size == 2 }
        assertEquals("By the way, The docs are done.", speech.output.spoken.last())
    }

    /** The answer to the user's message first, the news that came meanwhile after it. */
    @Test
    fun speakAnswersTheUserBeforeHelperNews() {
        pairAndOpen()
        switchToInApp()
        tap("chat-speak")
        waitForTag("speak-panel")
        val chatId = agent.chat.ids().single()
        // Claude is busy with a turn of its own when the user speaks (so its words can't be taken for the reply).
        agent.chat.typing(chatId, "<spoken>The build you asked for")
        Thread.sleep(1_500)
        press("speak-mic")
        settleUntil { speech.input.listening }
        speech.input.say("do something slow")
        settleUntil { agent.chat.sent.size == 1 }
        agent.chat.wake(chatId, "<spoken>The build you asked for is done.</spoken>")
        Thread.sleep(1_500)
        assertEquals(emptyList<String>(), speech.output.spoken)
        agent.chat.finishSlow(chatId, "<spoken>That is finished too.</spoken> More details.")
        settleUntil { speech.output.spoken.isNotEmpty() }
        assertEquals(listOf("That is finished too."), speech.output.spoken)
        speech.output.finish()
        settleUntil { speech.output.spoken.size == 2 }
        assertEquals("By the way, The build you asked for is done.", speech.output.spoken.last())
        assertTrue(speech.echoRisks.isEmpty())
    }

    /** The mic isn't allowed yet: speak mode asks first, and opens the mic only once it's granted. */
    @Test
    fun speakAsksForTheMicFirst() {
        ClaudeChatViewModel.micGranted = { false }
        var asked = 0
        ClaudeChatViewModel.askMicForTests = {
            asked++
            assertEquals("nothing touches the mic before the answer", 0, speech.input.starts)
            true
        }
        pairAndOpen()
        switchToInApp()
        tap("chat-speak")
        waitForTag("speak-panel")
        press("speak-mic")
        settleUntil { speech.input.listening }
        assertEquals(1, asked)
    }

    /** The mic is refused from the chat's mic button: no crash, a message, and back to typing in the same chat. */
    @Test
    fun speakWithoutTheMicFromTheChat() {
        ClaudeChatViewModel.micGranted = { false }
        ClaudeChatViewModel.askMicForTests = { false }
        pairAndOpen()
        switchToInApp()
        tap("chat-speak")
        waitForText("Speak mode needs the microphone", substring = true)
        waitForTag("chat-input")
        assertEquals(0, speech.input.starts)
        send("still typing")
        waitForText("You said: still typing")
    }

    /** The mic is refused after a folder's SPEAK button: the chat opens for typing instead of the app quitting. */
    @Test
    fun speakWithoutTheMicFromTheFolder() {
        ClaudeChatViewModel.micGranted = { false }
        ClaudeChatViewModel.askMicForTests = { false }
        pairAndOpen()
        switchToInApp()
        compose.onNodeWithContentDescription("Back").performClick()
        tapInDeck("speak-myproject")
        waitForText("Speak mode needs the microphone", substring = true)
        waitForTag("chat-input")
        assertEquals(0, speech.input.starts)
    }

    /** Like the Claude app's mode sheet: pick a permission mode for this chat; the PC confirms it in the timeline. */
    @Test
    fun pickAPermissionModeForTheChat() {
        pairAndOpen()
        switchToInApp()
        waitForTag("chat-mode")
        compose.onNodeWithTag("chat-mode").assertContentDescriptionEquals("Permission mode: Manual")
        press("chat-mode")
        waitForTag("mode-sheet")
        compose.onNodeWithText("Automatically accept all file edits").assertExists()
        assertTrue("never a mode that skips the checks",
            compose.onAllNodes(hasText("bypass", substring = true, ignoreCase = true)).fetchSemanticsNodes().isEmpty())
        press("mode-option-acceptEdits")
        waitForText("Mode: Accept edits")
        assertEquals(listOf("acceptEdits"), agent.chat.modes)
        waitUntil(10_000) {
            compose.onAllNodes(hasTestTag("chat-mode") and hasContentDescription("Permission mode: Accept edits"))
                .fetchSemanticsNodes().isNotEmpty()
        }

        // Auto isn't offered by every account: the chat says which mode Claude is in instead.
        agent.chat.autoAvailable = false
        press("chat-mode")
        waitForTag("mode-option-auto")
        press("mode-option-auto")
        waitForText("Auto isn't available here, so Claude is in Manual")
        assertEquals(listOf("acceptEdits", "auto"), agent.chat.modes)
    }

    @Test
    fun pickAPermissionModeWhileSpeaking() {
        pairAndOpen()
        switchToInApp()
        tap("chat-speak")
        waitForTag("speak-mode")
        press("speak-mode")
        waitForTag("mode-option-plan")
        press("mode-option-plan")
        waitUntil(10_000) { agent.chat.modes.toList() == listOf("plan") }
        waitUntil(10_000) {
            compose.onAllNodes(hasTestTag("speak-mode") and hasContentDescription("Permission mode: Plan"))
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** An agent before 1.3.0 can't take a mode: no picker. */
    @Test
    fun noModePickerOnAnOlderAgent() {
        agent.hasPermissionMode = false
        pairAndOpen()
        switchToInApp()
        waitForTag("chat-input")
        assertTrue(compose.onAllNodes(hasTestTag("chat-mode"), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }

    // ------------------------------------------------------------------ sessions (agent 1.4.0+)

    private fun tapTag(tag: String) {
        waitForTag(tag)
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
    }

    /** Remote Control keeps running: Chat asks, and a new session opens next to it (no mode switch any more). */
    @Test
    fun aNewSessionNextToRemoteControl() {
        agent.hasSessions = true
        agent.startRemoteControl("myproject")
        pairAndOpen()
        // Below the fold on Robolectric's small screen: the lazy list composes the row only once scrolled to.
        waitForDeck()
        deckGo("sessions-myproject")
        assertTrue(compose.onAllNodes(hasTestTag("mode-app-myproject")).fetchSemanticsNodes().isEmpty())
        tapInDeck("chat-myproject")
        waitForTag("start-chat-dialog")
        tapTag("start-new")
        waitForTag("chat-input")
        assertEquals("rc", agent.mode("myproject"))
        assertTrue(agent.actions.none { it == "myproject stop" })
        assertEquals(true, org.json.JSONObject(agent.starts.single()).optBoolean("new"))
        send("hello there")
        waitForText("You said: hello there")
    }

    /** A folder whose only session is archived. Remote Control is off: Chat asks instead of reopening it. */
    private fun archivedOnlySession(): String {
        agent.hasSessions = true
        val old = agent.chat.sessionOf(org.json.JSONObject(agent.chat.start("myproject", true).toString()).getString("id"))
        agent.chat.archive("myproject", old, true)
        return old
    }

    @Test
    fun chatAsksWhenEverySessionIsArchivedAndNewSessionLeavesThemArchived() {
        val old = archivedOnlySession()
        pairAndOpen()
        tapInDeck("chat-myproject")
        waitForTag("start-chat-dialog")
        compose.onNodeWithText("Start a session in myproject?").assertExists()
        assertTrue(compose.onAllNodes(hasTestTag("start-take-over")).fetchSemanticsNodes().isEmpty())
        tapTag("start-new")
        waitForTag("chat-empty")
        assertEquals(2, agent.chat.ids().size)
        assertEquals(setOf(old), agent.chat.archivedIds())
        assertEquals(true, org.json.JSONObject(agent.starts.last()).optBoolean("new"))
        // Back on the deck the new session counts: no question while it is open.
        compose.onNodeWithContentDescription("Back").performClick()
        // The folder page reloads its sessions on return; wait for it before tapping Chat.
        waitUntil {
            deckGo("sessions-myproject")
            compose.onAllNodes(hasTestTag("sessions-myproject") and hasText("1 chat in the app", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        tapInDeck("chat-myproject")
        waitForTag("chat-input")
        assertEquals(2, agent.chat.ids().size)
    }

    @Test
    fun chooseFromSessionsOpensTheListAndCancelOpensNothing() {
        archivedOnlySession()
        val starts = agent.starts.size
        pairAndOpen()
        tapInDeck("chat-myproject")
        waitForTag("start-chat-dialog")
        tapTag("start-sessions")
        waitForTag("sessions-sheet")
        assertEquals(starts, agent.starts.size)
    }

    @Test
    fun cancelOnTheQuestionOpensNothing() {
        archivedOnlySession()
        val starts = agent.starts.size
        pairAndOpen()
        tapInDeck("chat-myproject")
        waitForTag("start-chat-dialog")
        compose.onNodeWithText("Cancel").performClick()
        waitUntil { compose.onAllNodes(hasTestTag("start-chat-dialog")).fetchSemanticsNodes().isEmpty() }
        assertEquals(starts, agent.starts.size)
        assertEquals(1, agent.chat.ids().size)
    }

    @Test
    fun speakAskstooAndNewSessionOpensInSpeakMode() {
        archivedOnlySession()
        pairAndOpen()
        tapInDeck("speak-myproject")
        waitForTag("start-chat-dialog")
        tapTag("start-new")
        waitForTag("speak-panel")
    }

    /** "Move its conversation here" stops Remote Control and continues its conversation in the app. */
    @Test
    fun takeRemoteControlsConversationOver() {
        agent.hasSessions = true
        agent.startRemoteControl("myproject")
        val conv = agent.chat.addConversation("myproject", "rc work")
        pairAndOpen()
        tapInDeck("chat-myproject")
        tapTag("start-take-over")
        waitForTag("chat-input")
        assertTrue("myproject stop" in agent.actions)
        assertEquals(conv, agent.chat.sessionOf(agent.chat.ids().single()))
    }

    /** "+" asks once the chat has messages; the first session is still there and opens again from Sessions. */
    @Test
    fun switchBetweenSessionsWithoutLosingOne() {
        agent.hasSessions = true
        pairAndOpen()
        tapInDeck("chat-myproject")  // Remote Control is off but no session is open: it asks
        tapTag("start-new")
        waitForTag("chat-empty")
        val first = agent.chat.ids().single()
        send("hello there")
        waitForText("You said: hello there")

        tap("chat-new")
        waitForTag("new-confirm")
        tap("new-confirm-no")
        waitUntil { compose.onAllNodes(hasTestTag("new-confirm")).fetchSemanticsNodes().isEmpty() }
        assertEquals(1, agent.chat.ids().size)
        tap("chat-new")
        tapTag("new-confirm-yes")
        waitUntil { agent.chat.ids().size == 2 }
        waitForTag("chat-empty")

        tap("chat-sessions")
        waitForTag("sessions-sheet")
        tapTag("session-${agent.chat.sessionOf(first)}")
        waitForText("You said: hello there")
        assertEquals(first, org.json.JSONObject(agent.starts.last()).optString("chat"))
    }

    /** Sessions from the folder card list Remote Control's conversations too; archive hides one, unarchive brings it back. */
    @Test
    fun archiveAConversationFromTheFolder() {
        agent.hasSessions = true
        val conv = agent.chat.addConversation("myproject", "Fix the login bug")
        pairAndOpen()
        tapInDeck("sessions-myproject")
        waitForTag("sessions-sheet")
        waitForText("Fix the login bug")
        tapTag("session-archive-$conv")
        waitUntil { conv in agent.chat.archivedIds() }
        waitForTag("sessions-empty")
        tapTag("sessions-archived")
        waitForText("Fix the login bug")
        tapTag("session-archive-$conv")
        waitUntil { agent.chat.archivedIds().isEmpty() }
    }

    /**
     * Archiving the conversation Remote Control runs asks first, because it stops Remote Control for the folder:
     * Cancel leaves both alone, "Archive and stop" archives it and stops Remote Control on the PC.
     */
    @Test
    fun archivingRemoteControlsConversationAsksThenStopsIt() {
        agent.hasSessions = true
        val conv = agent.chat.addConversation("myproject", "Fix the login bug")
        agent.startRemoteControl("myproject")
        pairAndOpen()
        tapInDeck("sessions-myproject")
        waitForTag("sessions-sheet")
        waitForText("Fix the login bug")
        tapTag("session-archive-$conv")
        waitForTag("archive-rc-dialog")
        compose.onNodeWithText("stops Remote Control in this folder", substring = true).assertExists()
        tapTag("archive-rc-no")
        waitForText("Fix the login bug")
        assertTrue(agent.chat.archivedIds().isEmpty())
        assertTrue("myproject stop" !in agent.actions)

        tapTag("session-archive-$conv")
        tapTag("archive-rc-yes")
        waitUntil { conv in agent.chat.archivedIds() }
        waitForTag("sessions-notice")
        compose.onNodeWithText("Remote Control in this folder is stopped", substring = true).assertExists()
        assertTrue("myproject stop" in agent.actions)
        assertTrue(org.json.JSONObject(agent.archives.last()).optBoolean("stopRemoteControl"))
    }

    /** A conversation open in a terminal on the PC is archived, and the sheet says it is still open there. */
    @Test
    fun archivingATerminalsConversationSaysItIsStillOpenThere() {
        agent.hasSessions = true
        val conv = agent.chat.addConversation("myproject", "Terminal work")
        agent.openInTerminal += conv
        pairAndOpen()
        tapInDeck("sessions-myproject")
        waitForText("Terminal work")
        tapTag("session-archive-$conv")
        waitUntil { conv in agent.chat.archivedIds() }
        waitForTag("sessions-notice")
        compose.onNodeWithText("still open in a terminal on the PC", substring = true).assertExists()
        assertTrue(compose.onAllNodes(hasTestTag("archive-rc-dialog")).fetchSemanticsNodes().isEmpty())
    }

    /** Move to Remote Control from the chat: asked first, then the PC carries on there and the app goes back to it. */
    @Test
    fun moveAChatToRemoteControlAndBack() {
        agent.hasSessions = true
        agent.hasMoveToRemoteControl = true
        pairAndOpen()
        tapInDeck("chat-myproject")
        tapTag("start-new")
        waitForTag("chat-empty")
        val id = agent.chat.ids().single()
        val session = agent.chat.sessionOf(id)
        send("hello there")
        waitForText("You said: hello there")

        tap("chat-more")
        tapTag("chat-move-rc")
        waitForTag("move-rc-dialog")
        tap("move-rc-no")
        waitUntil { compose.onAllNodes(hasTestTag("move-rc-dialog")).fetchSemanticsNodes().isEmpty() }
        assertTrue(agent.chat.rcSession("myproject") == null)
        tap("chat-more")
        tapTag("chat-move-rc")
        tapTag("move-rc-yes")
        // Back on the PC screen: Remote Control runs on that conversation, and the card no longer counts the chat.
        waitForDeck()
        assertEquals(session, agent.chat.rcSession("myproject"))
        assertTrue("myproject start $session" in agent.actions)
        deckGo("sessions-myproject")
        waitUntil {
            compose.onAllNodes(hasTestTag("sessions-myproject") and hasText("No chats in the app yet", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }

        // Its row says so; opening it offers to move it back into the app, which stops Remote Control.
        tapInDeck("sessions-myproject")
        waitForText("in Remote Control", substring = true)
        tapTag("session-$session")
        tapTag("chat-take-over")
        waitForText("You said: hello there")
        assertTrue(agent.chat.rcSession("myproject") == null)
        assertEquals(listOf(id), agent.chat.ids())
    }

    /** Move to Remote Control from a Sessions row, and archived sessions don't count on the folder card. */
    @Test
    fun moveASessionRowToRemoteControlAndCountOnlyActiveSessions() {
        agent.hasSessions = true
        agent.hasMoveToRemoteControl = true
        val conv = agent.chat.addConversation("myproject", "Fix the login bug")
        val old = agent.chat.addConversation("myproject", "Old work")
        agent.chat.openSession("myproject", conv)
        agent.chat.openSession("myproject", old)
        agent.chat.archive("myproject", old, true)
        pairAndOpen()
        deckGo("sessions-myproject")
        waitUntil {
            compose.onAllNodes(hasTestTag("sessions-myproject") and hasText("1 chat in the app", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        tapInDeck("sessions-myproject")
        waitForText("Fix the login bug")
        tapTag("session-move-$conv")
        tapTag("move-rc-yes")
        waitUntil { agent.chat.rcSession("myproject") == conv }
        waitForText("in Remote Control", substring = true)
        // Already there: no move button on its row.
        waitUntil { compose.onAllNodes(hasTestTag("session-move-$conv")).fetchSemanticsNodes().isEmpty() }
    }

    /** Rename from a Sessions row on the PC screen: the row shows the new name, which the PC stores for Claude too. */
    @Test
    fun renameASessionFromItsRow() {
        agent.hasSessions = true
        agent.hasRenameSession = true
        val conv = agent.chat.addConversation("myproject", "install tailscale on this pc")
        pairAndOpen()
        tapInDeck("sessions-myproject")
        waitForText("install tailscale on this pc")
        tapTag("session-rename-$conv")
        waitForTag("rename-dialog")
        type("rename-field", "Tailscale setup", replace = true)
        tapTag("rename-save")
        waitUntil { agent.chat.renamedTitle(conv) == "Tailscale setup" }
        waitForText("Tailscale setup")
        // Cancel leaves it as it is; an empty name can't be saved.
        tapTag("session-rename-$conv")
        type("rename-field", "", replace = true)
        compose.onNodeWithTag("rename-save").assertIsNotEnabled()
        tapTag("rename-cancel")
        waitUntil { compose.onAllNodes(hasTestTag("rename-dialog")).fetchSemanticsNodes().isEmpty() }
        assertEquals("Tailscale setup", agent.chat.renamedTitle(conv))
    }

    /** Rename from the open chat's menu; an older agent shows no rename at all. */
    @Test
    fun renameTheOpenChatFromItsMenu() {
        agent.hasSessions = true
        agent.hasRenameSession = true
        pairAndOpen()
        tapInDeck("chat-myproject")
        tapTag("start-new")
        waitForTag("chat-empty")
        val session = agent.chat.sessionOf(agent.chat.ids().single())
        send("hello there")
        waitForText("You said: hello there")
        tap("chat-more")
        tapTag("chat-rename")
        waitForTag("rename-dialog")
        type("rename-field", "Greeting test", replace = true)
        tapTag("rename-save")
        waitUntil { agent.chat.renamedTitle(session) == "Greeting test" }
        waitForText("Renamed to", substring = true)
        tap("chat-sessions")
        waitForText("Greeting test")
    }

    /** A conversation that began in Remote Control opens with its earlier turns (agent 1.5.0+ sends them as history). */
    @Test
    fun aConversationFromRemoteControlShowsItsEarlierTurns() {
        agent.hasSessions = true
        val conv = agent.chat.addConversation("myproject", "Tailscale", history = listOf(
            "Install Tailscale on this PC" to "Tailscale is installed and logged in."))
        pairAndOpen()
        tapInDeck("sessions-myproject")
        tapTag("session-$conv")
        waitForText("Install Tailscale on this PC")
        waitForText("Tailscale is installed and logged in.")
    }
}
