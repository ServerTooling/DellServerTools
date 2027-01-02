package com.lilayam.dellservertools.e2e

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextClearance
import com.lilayam.dellservertools.testing.FakeClaudeHost
import com.lilayam.dellservertools.testing.ScriptedSpeech
import com.lilayam.dellservertools.ui.ClaudeChatViewModel
import java.io.File
import android.Manifest
import android.os.Build
import android.view.inputmethod.InputMethodManager
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.rule.GrantPermissionRule
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Takes PNGs of the main screens against the in-repo fakes, to look at a UI change before installing it.
 * Device only (Robolectric can't render), and only `scripts/emulator-screenshots.sh` keeps the files: it runs this
 * once per theme (`-e theme light|dark`, after switching the emulator's night mode) and copies
 * `files/screenshots` out of the app.
 */
@RunWith(AndroidJUnit4::class)
class ScreenshotTest : ProxmoxE2ETestBase() {
    private lateinit var agent: FakeClaudeHost
    private val theme = InstrumentationRegistry.getArguments().getString("theme") ?: "light"

    /** Speak mode asks for the mic (and notifications); a system dialog would hide the app from the test. */
    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        *listOfNotNull(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS.takeIf { Build.VERSION.SDK_INT >= 33 })
            .toTypedArray(),
    )

    @Before
    fun startAgent() {
        agent = FakeClaudeHost()
    }

    @After
    fun stopAgent() = agent.close()

    /** Closes the keyboard the chat's message field opened: the screenshot can't show it, only the space it takes. */
    private fun hideKeyboard() {
        val ins = InstrumentationRegistry.getInstrumentation()
        ins.runOnMainSync {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull()?.let { a ->
                a.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(a.window.decorView.windowToken, 0)
            }
        }
        Thread.sleep(500)
    }

    private fun shot(name: String) {
        compose.waitForIdle()
        Thread.sleep(600) // let ripples and the snackbar settle
        // A dialog is a second root: take the whole screen then, so the dialog shows over the dimmed page.
        val bitmap = if (compose.onAllNodes(isRoot()).fetchSemanticsNodes().size > 1) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        } else {
            compose.onRoot().captureToImage().asAndroidBitmap()
        }
        val dir = File(context.filesDir, "screenshots").apply { mkdirs() }
        File(dir, "$theme-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private val realMicGranted = ClaudeChatViewModel.micGranted

    private fun back() = compose.onNodeWithContentDescription("Back").performClick()

    @Test
    fun mainScreens() {
        addServerAndConnect()
        waitForText("100 · web-01")
        shot("2-proxmox")

        scrollListTo("GitHub runners (pve-runners)")
        tap("open-runners")
        waitForText("1 / 4 runners")
        shot("3-runners")
        back()
        waitForText("100 · web-01")
        back()

        waitForText("Linux PC (Claude)")
        tap("add-linux-claude")
        waitForText("Pairing code")
        type("field-name", "mypc")
        type("field-host", "127.0.0.1")
        type("field-port", agent.port.toString(), replace = true)
        type("field-pair-code", "123456")
        tap("save")
        waitForText("Linux · Claude · 127.0.0.1:${agent.port}")
        waitUntil { compose.onAllNodesWithText("Online").fetchSemanticsNodes().size >= 2 }
        // The "Paired with…" snackbar would cover the bottom of this shot and the next.
        waitUntil(15_000) { compose.onAllNodesWithText("Paired with", substring = true).fetchSemanticsNodes().isEmpty() }
        shot("1-home")

        compose.onAllNodesWithText("mypc").onLast().performClick()
        waitForDeck()
        shot("4-claude-now")
        deckGo("host-health")
        shot("4a-claude-system")
        deckGo("folder-myproject")
        shot("5-claude-folders")
        openDeckFolder("myproject")
        // Log opens the folder's output; a second tap folds it away.
        deckTap("log-myproject")
        waitForTag("output-myproject")
        deckGo("output-myproject")
        shot("5a-claude-log-open")
        deckTap("log-myproject")
        waitUntil { compose.onAllNodes(hasTestTag("output-myproject")).fetchSemanticsNodes().isEmpty() }
        shot("5b-claude-log-folded")
        // Back leaves the open folder for the folder list first, then the deck.
        repeat(3) {
            compose.waitForIdle()
            if (compose.onAllNodesWithText("Lab PVE").fetchSemanticsNodes().isEmpty()) back()
        }

        compose.onNodeWithText("Lab PVE").performClick()
        waitForText("100 · web-01")
        compose.onNodeWithText("100 · web-01").performClick()
        // The guest screen repeats the overview's title; wait for the overview's stat strip to go instead.
        waitUntil { compose.onAllNodes(hasTestTag("pve-stats")).fetchSemanticsNodes().isEmpty() }
        Thread.sleep(2_000) // its status and config load
        shot("6-guest")
    }

    private fun waitForTag(tag: String) = waitUntil { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

    /** A chat item: scrolled into the list (it may sit outside the composed part), with what the chat holds if it never shows. */
    private fun waitForChatItem(tag: String) {
        try {
            waitUntil { runCatching { compose.onNodeWithTag("chat-list").performScrollToNode(hasTestTag(tag)) }.isSuccess }
        } catch (e: Throwable) {
            val texts = compose.onAllNodes(hasAnyAncestor(hasTestTag("chat-list")), useUnmergedTree = true)
                .fetchSemanticsNodes().mapNotNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString() }
            throw AssertionError("no $tag; sent=${agent.chat.sent.map { it.text }}, chat shows=$texts", e)
        }
    }

    /** In-app chat and speak mode, with scripted speech engines (nothing is heard or said on the device). */
    @Test
    fun claudeChatScreens() {
        agent.hasChat = true
        val speech = ScriptedSpeech(autoFinish = false)
        ClaudeChatViewModel.speechFactory = { _ -> speech.input to speech.output }
        ClaudeChatViewModel.startService = false
        try {
            launch()
            waitForText("Linux PC (Claude)")
            tap("add-linux-claude")
            waitForText("Pairing code")
            type("field-name", "mypc")
            type("field-host", "127.0.0.1")
            type("field-port", agent.port.toString(), replace = true)
            type("field-pair-code", "123456")
            tap("save")
            waitForText("Linux · Claude · 127.0.0.1:${agent.port}")
            waitUntil(15_000) { compose.onAllNodesWithText("Paired with", substring = true).fetchSemanticsNodes().isEmpty() }
            compose.onAllNodesWithText("mypc").onLast().performClick()
            waitForText("Claude · Linux PC")
            deckGo("mode-app-myproject")
            shot("7-claude-mode-switch")

            compose.onNodeWithTag("mode-app-myproject").performClick()
            waitForTag("mode-confirm-myproject")
            shot("8-claude-mode-dialog")
            compose.onNodeWithTag("mode-confirm-myproject").performClick()
            waitForTag("chat-input")
            shot("9-chat-empty")

            fun send(text: String) {
                compose.onNodeWithTag("chat-input").performTextInput(text)
                compose.onNodeWithTag("chat-send").performClick()
            }
            send("What does the build script do?")
            waitForText("You said: What does the build script do?")
            send("Run the tests, it needs permission")
            waitForTag("permission-allow")
            hideKeyboard()
            shot("10-chat-permission")
            compose.onNodeWithTag("permission-allow").performClick()
            waitForText("npm test: 12 passed.")
            send("Share the report")
            waitForChatItem("file-report.txt")
            hideKeyboard()
            shot("11-chat-file")

            compose.onNodeWithTag("chat-speak").performClick()
            waitForTag("speak-panel")
            shot("12-speak-idle")
            compose.onNodeWithTag("speak-mic").performClick()
            waitUntil { speech.input.listening }
            shot("13-speak-listening")
            agent.chat.replies += "<spoken>Yes, I can hear you. The build passed on the last run.</spoken> Details on screen."
            speech.input.say("Hi, hello, can you hear me?")
            waitUntil { speech.output.speaking }
            shot("14-speak-speaking")
            compose.onNodeWithTag("speak-cut-in").performClick()
            waitUntil { speech.input.listening }
            speech.input.say("Run the permission check")
            waitForTag("speak-yes")
            shot("15-speak-needs-ok")
            compose.onNodeWithTag("speak-yes").performClick()
            waitUntil { speech.output.spoken.size >= 3 }
            speech.output.finish()
            compose.onNodeWithTag("speak-keyboard").performClick()
            waitForTag("msg-spoken")
            shot("16-chat-after-voice")

            hideKeyboard()
            compose.onNodeWithTag("chat-mode").performClick()
            waitForTag("mode-option-acceptEdits")
            shot("17-mode-sheet")
            compose.onNodeWithTag("mode-option-acceptEdits").performClick()
            waitForText("Mode: Accept edits")
            hideKeyboard()
            shot("18-chat-mode-changed")

            // The mic refused: speak mode doesn't start, a message says why, and the chat stays open for typing.
            ClaudeChatViewModel.micGranted = { false }
            ClaudeChatViewModel.askMicForTests = { false }
            compose.onNodeWithTag("chat-speak").performClick()
            waitForText("Speak mode needs the microphone", substring = true)
            hideKeyboard()
            shot("19-speak-mic-refused")
        } finally {
            speech.close()
            ClaudeChatViewModel.startService = true
            ClaudeChatViewModel.micGranted = realMicGranted
            ClaudeChatViewModel.askMicForTests = null
        }
    }

    /** Sessions next to Remote Control (agent 1.4.0+): the folder card, the Chat question, "+", the sessions list. */
    @Test
    fun claudeSessionScreens() {
        agent.hasChat = true
        agent.hasSessions = true
        agent.startRemoteControl("myproject")
        val login = agent.chat.addConversation("myproject", "Fix the login bug on the sign-in page", 1_700_000_000L)
        agent.chat.addConversation("myproject", "Clean up old merged worktrees", 1_699_900_000L)
        ClaudeChatViewModel.startService = false
        try {
            launch()
            waitForText("Linux PC (Claude)")
            tap("add-linux-claude")
            waitForText("Pairing code")
            type("field-name", "mypc")
            type("field-host", "127.0.0.1")
            type("field-port", agent.port.toString(), replace = true)
            type("field-pair-code", "123456")
            tap("save")
            waitForText("Linux · Claude · 127.0.0.1:${agent.port}")
            waitUntil(15_000) { compose.onAllNodesWithText("Paired with", substring = true).fetchSemanticsNodes().isEmpty() }
            compose.onAllNodesWithText("mypc").onLast().performClick()
            waitForText("Claude · Linux PC")
            deckGo("sessions-myproject")
            shot("20-folder-sessions")

            deckTap("chat-myproject")
            waitForTag("start-chat-dialog")
            shot("21-start-chat-question")
            compose.onNodeWithTag("start-new").performClick()
            waitForTag("chat-input")
            compose.onNodeWithTag("chat-input").performTextInput("Check the disk space on this PC")
            compose.onNodeWithTag("chat-send").performClick()
            waitForText("You said: Check the disk space on this PC")
            hideKeyboard()
            compose.onNodeWithTag("chat-new").performClick()
            waitForTag("new-confirm")
            shot("22-new-session-confirm")
            compose.onNodeWithTag("new-confirm-no").performClick()

            compose.onNodeWithTag("chat-sessions").performClick()
            waitForTag("session-$login")
            shot("23-sessions-list")
            compose.onNodeWithTag("session-archive-$login").performClick()
            waitUntil { login in agent.chat.archivedIds() }
            compose.onNodeWithTag("sessions-archived").performClick()
            waitForTag("session-$login")
            shot("24-sessions-archived")
        } finally {
            ClaudeChatViewModel.startService = true
        }
    }

    /** Archive stops the session on the PC: asked first when that stops Remote Control; a terminal's is named. */
    @Test
    fun archiveStopsSessionScreens() {
        agent.hasChat = true
        agent.hasSessions = true
        val terminal = agent.chat.addConversation("myproject", "Clean up old merged worktrees", 1_699_900_000L)
        val rc = agent.chat.addConversation("myproject", "Fix the login bug on the sign-in page", 1_700_000_000L)
        agent.openInTerminal += terminal
        agent.startRemoteControl("myproject")
        ClaudeChatViewModel.startService = false
        try {
            launch()
            waitForText("Linux PC (Claude)")
            tap("add-linux-claude")
            waitForText("Pairing code")
            type("field-name", "mypc")
            type("field-host", "127.0.0.1")
            type("field-port", agent.port.toString(), replace = true)
            type("field-pair-code", "123456")
            tap("save")
            waitForText("Linux · Claude · 127.0.0.1:${agent.port}")
            waitUntil(15_000) { compose.onAllNodesWithText("Paired with", substring = true).fetchSemanticsNodes().isEmpty() }
            compose.onAllNodesWithText("mypc").onLast().performClick()
            waitForText("Claude · Linux PC")
            deckGo("sessions-myproject")
            compose.onNodeWithTag("sessions-myproject").performSemanticsAction(SemanticsActions.OnClick)
            waitForTag("session-$rc")
            compose.onNodeWithTag("session-archive-$rc").performClick()
            waitForTag("archive-rc-dialog")
            shot("37-archive-stop-rc-dialog")
            compose.onNodeWithTag("archive-rc-yes").performClick()
            waitUntil { rc in agent.chat.archivedIds() }
            waitForTag("sessions-notice")
            shot("38-archive-rc-stopped")
            compose.onNodeWithTag("session-archive-$terminal").performClick()
            waitUntil { terminal in agent.chat.archivedIds() }
            waitUntil { compose.onAllNodesWithText("still open in a terminal", substring = true).fetchSemanticsNodes().isNotEmpty() }
            shot("39-archive-terminal-notice")
        } finally {
            ClaudeChatViewModel.startService = true
        }
    }

    /** No open session in the folder and no Remote Control: Chat asks first (new session, or Sessions). */
    @Test
    fun claudeNoOpenSessionScreens() {
        agent.hasChat = true
        agent.hasSessions = true
        ClaudeChatViewModel.startService = false
        try {
            launch()
            waitForText("Linux PC (Claude)")
            tap("add-linux-claude")
            waitForText("Pairing code")
            type("field-name", "mypc")
            type("field-host", "127.0.0.1")
            type("field-port", agent.port.toString(), replace = true)
            type("field-pair-code", "123456")
            tap("save")
            waitForText("Linux · Claude · 127.0.0.1:${agent.port}")
            waitUntil(15_000) { compose.onAllNodesWithText("Paired with", substring = true).fetchSemanticsNodes().isEmpty() }
            compose.onAllNodesWithText("mypc").onLast().performClick()
            waitForText("Claude · Linux PC")
            deckTap("chat-myproject")
            waitForTag("start-sessions")
            shot("33-start-session-no-open")
        } finally {
            ClaudeChatViewModel.startService = true
        }
    }

    @Test
    fun claudeMoveToRemoteControlScreens() {
        agent.hasChat = true
        agent.hasSessions = true
        agent.hasMoveToRemoteControl = true
        val tailscale = agent.chat.addConversation("myproject", "Tailscale installation", 1_700_000_000L, listOf(
            "Install Tailscale on this PC and log it in" to "Tailscale is installed. Run `sudo tailscale up` and open " +
                "the link it prints to log this PC in.",
            "Done, it's logged in" to "This PC now shows up in your tailnet as mypc."))
        agent.chat.addConversation("myproject", "Clean up old merged worktrees", 1_699_900_000L)
        ClaudeChatViewModel.startService = false
        try {
            launch()
            waitForText("Linux PC (Claude)")
            tap("add-linux-claude")
            waitForText("Pairing code")
            type("field-name", "mypc")
            type("field-host", "127.0.0.1")
            type("field-port", agent.port.toString(), replace = true)
            type("field-pair-code", "123456")
            tap("save")
            waitForText("Linux · Claude · 127.0.0.1:${agent.port}")
            waitUntil(15_000) { compose.onAllNodesWithText("Paired with", substring = true).fetchSemanticsNodes().isEmpty() }
            compose.onAllNodesWithText("mypc").onLast().performClick()
            waitForText("Claude · Linux PC")
            deckGo("sessions-myproject")
            // The move's snackbar can cover the button, so click through semantics rather than a touch.
            compose.onNodeWithTag("sessions-myproject").performSemanticsAction(SemanticsActions.OnClick)
            waitForTag("session-$tailscale")
            compose.onNodeWithTag("session-$tailscale").performClick()
            waitForText("This PC now shows up in your tailnet as mypc.")
            shot("25-chat-earlier-turns")

            compose.onNodeWithTag("chat-sessions").performClick()
            waitForTag("session-move-$tailscale")
            shot("26-sessions-move-button")
            compose.onNodeWithTag("session-move-$tailscale").performClick()
            waitForTag("move-rc-dialog")
            shot("27-move-to-remote-control")
            compose.onNodeWithTag("move-rc-yes").performClick()

            // Back on the deck, which keeps the folder page the chat was opened from.
            waitForDeck()
            waitUntil { agent.chat.rcSession("myproject") == tailscale }
            // The chat screen leaves after the move; wait until it is gone so the tap reaches the host screen.
            waitUntil { compose.onAllNodes(hasTestTag("chat-sessions")).fetchSemanticsNodes().isEmpty() }
            compose.waitForIdle()
            deckGo("sessions-myproject")
            // The move's snackbar can cover the button, so click through semantics rather than a touch.
            compose.onNodeWithTag("sessions-myproject").performSemanticsAction(SemanticsActions.OnClick)
            waitForTag("session-$tailscale")
            waitForText("in Remote Control", substring = true)
            shot("28-session-in-remote-control")
        } finally {
            ClaudeChatViewModel.startService = true
        }
    }

    /** The Control Deck's pages with a fuller PC: needs you, favourites, many folders, hidden ones, a folder, System. */
    @Test
    fun folderTrustQuestion() {
        agent.hasChat = true
        agent.hasSessions = true
        agent.asksTrustOnStart += "myproject"
        ClaudeChatViewModel.startService = false
        try {
            launch()
            waitForText("Linux PC (Claude)")
            tap("add-linux-claude")
            waitForText("Pairing code")
            type("field-name", "mypc")
            type("field-host", "127.0.0.1")
            type("field-port", agent.port.toString(), replace = true)
            type("field-pair-code", "123456")
            tap("save")
            waitForText("Linux · Claude · 127.0.0.1:${agent.port}")
            waitUntil(15_000) { compose.onAllNodesWithText("Paired with", substring = true).fetchSemanticsNodes().isEmpty() }
            compose.onAllNodesWithText("mypc").onLast().performClick()
            openDeckFolder("myproject")
            deckTap("start-myproject")
            waitForTag("key-y-myproject")
            // The page has scrolled itself up to the answer card.
            shot("35-trust-question-card")
            deckShow("feed-key-y-myproject")
            shot("36-trust-question-feed-keys")
        } finally {
            ClaudeChatViewModel.startService = true
        }
    }

    @Test
    fun deckPages() {
        val now = System.currentTimeMillis() / 1000
        agent.apply {
            hasFolderPrefs = true
            hasSessionState = true
            hasChat = true
            hasSessions = true
            hasMemory = true
            hasSearch = true
            hasUsage = true
            assistant.enabled = true
            for ((n, h) in listOf("api-server" to "ok", "web-client" to "ok", "docs-site" to "down", "build-tools" to "down")) {
                addFolder(n, lastUsed = now - 600, health = h)
            }
            addFolders(24)
            prefsConfigured = true
            shown.addAll(listOf("myproject", "waiting-one", "api-server", "web-client", "docs-site", "build-tools"))
            pinned.addAll(listOf("api-server", "docs-site"))
            startRemoteControl("myproject")
            liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "permission", "Bash: npm test", now - 300.0)
            liveSessions += FakeClaudeHost.Live("s2", "api-server", "Add pagination", "working")
        }
        ClaudeChatViewModel.startService = false
        try {
            launch()
            waitForText("Linux PC (Claude)")
            tap("add-linux-claude")
            waitForText("Pairing code")
            type("field-name", "mypc")
            type("field-host", "127.0.0.1")
            type("field-port", agent.port.toString(), replace = true)
            type("field-pair-code", "123456")
            tap("save")
            waitForText("Linux · Claude · 127.0.0.1:${agent.port}")
            waitUntil(15_000) { compose.onAllNodesWithText("Paired with", substring = true).fetchSemanticsNodes().isEmpty() }
            compose.onAllNodesWithText("mypc").onLast().performClick()
            waitForDeck()
            waitForTag("needs-you-s1")
            shot("d1-deck-now")
            deckTab("folders")
            waitForTag("folder-api-server")
            shot("d2-deck-folders-mine")
            compose.onNodeWithTag("folder-menu-api-server").performClick()
            waitForTag("unpin-api-server")
            shot("d3-deck-folder-menu")
            compose.onNodeWithTag("unpin-api-server").performClick()
            compose.onNodeWithTag("folders-tab-hidden").performClick()
            waitForTag("folder-proj-001")
            shot("d4-deck-folders-hidden")
            compose.onNodeWithTag("folders-tab-mine").performClick()
            openDeckFolder("myproject")
            shot("d5-deck-folder-open")
            deckTab("system")
            waitForTag("host-health")
            shot("d6-deck-system")
        } finally {
            ClaudeChatViewModel.startService = true
        }
    }

    /** The GitHub runner manager as its own device: Add tile, pairing form, its card, and its runners screens. */
    @Test
    fun runnerManagerScreens() {
        val manager = com.lilayam.dellservertools.testing.FakeRunnerManager()
        try {
            launch()
            waitForText("GitHub runner manager")
            scrollListTo("Import .jnlp")
            shot("m1-home-add-tiles")
            compose.onNodeWithContentDescription("Help").performClick()
            compose.onNodeWithText("Security").performScrollTo()
            shot("m1a-about")
            compose.onNodeWithText("OK").performClick()
            tap("add-runner-manager")
            waitForText("Add GitHub runner manager")
            type("field-name", "Runner PC")
            type("field-host", "mypc")
            hideKeyboard()
            shot("m2-pair-form")
            type("field-host", "127.0.0.1", replace = true)
            type("field-port", manager.port.toString(), replace = true)
            type("field-pair-code", "123456")
            tap("save")
            waitForText("GitHub runner manager · 127.0.0.1:${manager.port}")
            waitUntil(15_000) { compose.onAllNodesWithText("Paired with", substring = true).fetchSemanticsNodes().isEmpty() }
            shot("m3-home-device")

            compose.onAllNodesWithText("Runner PC").onLast().performClick()
            waitForText("1 / 4 runners")
            shot("m4-runners-overview")
            compose.onNodeWithTag("runners-tab-Settings").performClick()
            waitForTag("runners-settings")
            compose.onNodeWithTag("runners-settings").performScrollToNode(hasTestTag("field-add-target"))
            shot("m5-runners-settings")
            back()
            waitForText("GitHub runner manager · 127.0.0.1:${manager.port}")
            compose.onNodeWithContentDescription("Edit Runner PC").performClick()
            waitForText("Paired as", substring = true)
            hideKeyboard()
            shot("m6-edit-paired")
        } finally {
            manager.close()
        }
    }

    /** The Logs screen (off, sending with a Linux PC set up, a refused token) and a runner manager's Logs settings. */
    @Test
    fun logsScreens() {
        val loki = com.lilayam.dellservertools.testing.FakeLoki()
        val manager = com.lilayam.dellservertools.testing.FakeRunnerManager()
        agent.hasLogs = true
        try {
            launch()
            waitForText("Linux PC (Claude)")
            tap("add-linux-claude")
            waitForText("Pairing code")
            type("field-name", "mypc")
            type("field-host", "127.0.0.1")
            type("field-port", agent.port.toString(), replace = true)
            type("field-pair-code", "123456")
            tap("save")
            waitForText("Online")
            waitUntil(15_000) { compose.onAllNodesWithText("Paired with", substring = true).fetchSemanticsNodes().isEmpty() }
            shot("l0-home-logs-button")
            compose.onNodeWithTag("open-logs").performClick()
            waitForText("Not sending logs")
            shot("l1-logs-off")
            type("logs-url", loki.url)
            type("logs-user", "123456")
            type("logs-token", "glc_example_token")
            hideKeyboard()
            tap("logs-save")
            waitForText("Sending · last", substring = true)
            waitUntil(15_000) { compose.onAllNodesWithText("Sent ", substring = true).fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("logs-list").performScrollToNode(hasTestTag("logs-status"))
            shot("l2-logs-sending")
            loki.status = 401
            tap("logs-save")
            waitForTag("logs-phone-error")
            waitUntil(15_000) { compose.onAllNodesWithText("Loki refused", substring = true).fetchSemanticsNodes().size < 2 }
            compose.onNodeWithTag("logs-list").performScrollToNode(hasTestTag("logs-status"))
            shot("l3-logs-refused")
            loki.status = 204
            back()

            tap("add-runner-manager")
            waitForText("Add GitHub runner manager")
            type("field-name", "Runner PC")
            type("field-host", "127.0.0.1")
            type("field-port", manager.port.toString(), replace = true)
            type("field-pair-code", "123456")
            tap("save")
            waitForText("GitHub runner manager · 127.0.0.1:${manager.port}")
            waitUntil(15_000) { compose.onAllNodesWithText("Paired with", substring = true).fetchSemanticsNodes().isEmpty() }
            compose.onAllNodesWithText("Runner PC").onLast().performClick()
            waitForText("1 / 4 runners")
            compose.onNodeWithTag("runners-tab-Settings").performClick()
            waitForTag("runners-settings")
            compose.onNodeWithTag("runners-settings").performScrollToNode(hasTestTag("group-s-logs-grafana-loki"))
            tap("group-s-logs-grafana-loki")
            compose.onNodeWithTag("runners-settings").performScrollToNode(hasTestTag("use-app-loki"))
            tap("use-app-loki")
            shot("l4-runner-manager-logs")
        } finally {
            manager.close()
            loki.close()
        }
    }

    /** A message the agent refuses as too long: "Not sent", the reason, no Retry, the text kept. */
    @Test
    fun claudeTooLongScreens() {
        agent.hasChat = true
        agent.chatSendMaxBody = 4096  // an older agent
        ClaudeChatViewModel.startService = false
        try {
            launch()
            waitForText("Linux PC (Claude)")
            tap("add-linux-claude")
            waitForText("Pairing code")
            type("field-name", "mypc")
            type("field-host", "127.0.0.1")
            type("field-port", agent.port.toString(), replace = true)
            type("field-pair-code", "123456")
            tap("save")
            waitForText("Linux · Claude · 127.0.0.1:${agent.port}")
            waitUntil(15_000) { compose.onAllNodesWithText("Paired with", substring = true).fetchSemanticsNodes().isEmpty() }
            compose.onAllNodesWithText("mypc").onLast().performClick()
            deckTap("mode-app-myproject")
            waitForTag("mode-confirm-myproject")
            compose.onNodeWithTag("mode-confirm-myproject").performClick()
            waitForTag("chat-input")
            compose.onNodeWithTag("chat-input").performTextInput("error: line\n".repeat(500))
            compose.onNodeWithTag("chat-send").performClick()
            waitForTag("msg-fail-reason")
            hideKeyboard()
            shot("34-chat-too-long")
        } finally {
            ClaudeChatViewModel.startService = true
        }
    }

    @Test
    fun claudeRenameScreens() {
        agent.hasChat = true
        agent.hasSessions = true
        agent.hasMoveToRemoteControl = true
        agent.hasRenameSession = true
        val tailscale = agent.chat.addConversation("myproject", "install tailscale on this pc and log it in", 1_700_000_000L,
            listOf("Install Tailscale on this PC and log it in" to "Tailscale is installed and this PC is logged in."))
        agent.chat.addConversation("myproject", "Clean up old merged worktrees", 1_699_900_000L)
        ClaudeChatViewModel.startService = false
        try {
            launch()
            waitForText("Linux PC (Claude)")
            tap("add-linux-claude")
            waitForText("Pairing code")
            type("field-name", "mypc")
            type("field-host", "127.0.0.1")
            type("field-port", agent.port.toString(), replace = true)
            type("field-pair-code", "123456")
            tap("save")
            waitForText("Linux · Claude · 127.0.0.1:${agent.port}")
            waitUntil(15_000) { compose.onAllNodesWithText("Paired with", substring = true).fetchSemanticsNodes().isEmpty() }
            compose.onAllNodesWithText("mypc").onLast().performClick()
            waitForText("Claude · Linux PC")
            deckGo("sessions-myproject")
            compose.onNodeWithTag("sessions-myproject").performClick()
            waitForTag("session-rename-$tailscale")
            shot("29-sessions-rename-button")
            compose.onNodeWithTag("session-rename-$tailscale").performClick()
            waitForTag("rename-field")
            compose.onNodeWithTag("rename-field").performTextClearance()
            compose.onNodeWithTag("rename-field").performTextInput("Tailscale setup")
            shot("30-rename-dialog")
            compose.onNodeWithTag("rename-save").performClick()
            waitUntil { agent.chat.renamedTitle(tailscale) == "Tailscale setup" }
            waitForText("Tailscale setup")
            shot("31-session-renamed")

            compose.onNodeWithTag("session-$tailscale").performClick()
            waitForText("Tailscale is installed and this PC is logged in.")
            compose.onNodeWithTag("chat-more").performClick()
            waitForTag("chat-rename")
            shot("32-chat-menu")
        } finally {
            ClaudeChatViewModel.startService = true
        }
    }

    /** Live helpers: the strip above the message box, the helpers sheet, a helper's log, the chat menu and Now. */
    @Test
    fun claudeHelperScreens() {
        agent.hasChat = true
        agent.hasSessions = true
        agent.startRemoteControl("myproject")
        ClaudeChatViewModel.startService = false
        try {
            launch()
            waitForText("Linux PC (Claude)")
            tap("add-linux-claude")
            waitForText("Pairing code")
            type("field-name", "mypc")
            type("field-host", "127.0.0.1")
            type("field-port", agent.port.toString(), replace = true)
            type("field-pair-code", "123456")
            tap("save")
            waitForText("Linux · Claude · 127.0.0.1:${agent.port}")
            waitUntil(15_000) { compose.onAllNodesWithText("Paired with", substring = true).fetchSemanticsNodes().isEmpty() }
            compose.onAllNodesWithText("mypc").onLast().performClick()
            waitForDeck()
            deckGo("chat-myproject")
            compose.onNodeWithTag("chat-myproject").performClick()
            waitForTag("start-chat-dialog")
            compose.onNodeWithTag("start-new").performClick()
            waitForTag("chat-input")

            agent.chat.eventTime = System.currentTimeMillis() / 1000.0 - 250
            compose.onNodeWithTag("chat-input").performTextInput("Start helpers for the tests and the CI logs")
            compose.onNodeWithTag("chat-send").performClick()
            waitForText("I started two helpers: one runs the tests, one reads the CI logs.")
            val chat = agent.chat.ids().single()
            agent.chat.helperStep(chat, "htests", "Bash: go test ./...")
            agent.chat.helperSaid(chat, "htests", "Running the unit tests in pve-runners first.")
            agent.chat.helperStep(chat, "hlogs", "Read: ci/logs/build.txt")
            waitForTag("helpers-strip")
            hideKeyboard()
            shot("h1-chat-helper-strip")

            compose.onNodeWithTag("helpers-strip").performClick()
            waitForTag("helpers-sheet")
            waitForText("Bash: go test ./...")
            shot("h2-helpers-sheet")
            compose.onNodeWithTag("helper-htests").performClick()
            waitForTag("helper-log")
            waitForText("Running the unit tests in pve-runners first.")
            shot("h3-helper-log-live")
            agent.chat.helperSaid(chat, "htests", "All 42 tests pass.")
            agent.chat.helperEnd(chat, "htests", "completed", "All 42 tests pass.")
            waitForTag("helper-log-summary")
            shot("h4-helper-log-done")
            compose.onNodeWithTag("helper-log-close").performClick()
            waitForText("// FINISHED · 1")
            shot("h5-helpers-sheet-one-done")
            compose.onNodeWithTag("helpers-close").performClick()
            waitUntil { compose.onAllNodes(hasTestTag("helpers-sheet")).fetchSemanticsNodes().isEmpty() }

            compose.onNodeWithText("▸ Ran 2 agents").performClick()
            waitForTag("tool-open-log")
            shot("h6-chat-agents-open-log")
            compose.onNodeWithTag("chat-more").performClick()
            waitForTag("chat-helpers")
            shot("h7-chat-menu-helpers")
            compose.onNodeWithTag("chat-helpers").performClick()
            waitForTag("helpers-sheet")
            compose.onNodeWithTag("helpers-close").performClick()
            waitUntil { compose.onAllNodes(hasTestTag("helpers-sheet")).fetchSemanticsNodes().isEmpty() }

            back()
            waitForDeck()
            deckTab("now")
            waitUntil(15_000) { compose.onAllNodes(hasTestTag("running-helpers"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            shot("h8-now-helpers-running")
        } finally {
            ClaudeChatViewModel.startService = true
        }
    }

    /** Home's collapsed "Hidden" section and the Edit screen's Hide/Show button. */
    @Test
    fun hiddenServerScreens() {
        launch()
        waitForText("Add your iDRAC6", substring = true)
        for ((name, host) in listOf("R710" to "192.0.2.15", "Spare R610" to "192.0.2.16")) {
            tap("add-idrac")
            type("field-name", name)
            type("field-host", host)
            tap("save")
            waitForText(name)
        }
        compose.onNodeWithContentDescription("Edit Spare R610").performClick()
        compose.onNodeWithText("Hide from Home").performScrollTo()
        shot("h1-edit-hide-button")
        compose.onNodeWithText("Hide from Home").performClick()
        waitForText("Hidden [1]", substring = true)
        shot("h2-home-hidden-collapsed")
        tap("hidden-toggle")
        waitForText("Spare R610")
        shot("h3-home-hidden-open")
        compose.onNodeWithContentDescription("Edit Spare R610").performClick()
        compose.onNodeWithText("Show on Home").performScrollTo()
        shot("h4-edit-show-button")
    }
}
