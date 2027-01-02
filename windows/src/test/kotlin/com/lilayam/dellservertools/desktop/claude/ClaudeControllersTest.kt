package com.lilayam.dellservertools.desktop.claude

import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.claude.ChatFile
import com.lilayam.dellservertools.core.claude.ChatItem
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.core.claude.ClaudeHealth
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeKey
import com.lilayam.dellservertools.core.claude.ClaudeSigner
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.storage.SecretKind
import com.lilayam.dellservertools.desktop.waitFor
import com.lilayam.dellservertools.testing.FakeClaudeHost
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pairing, the Control Deck and in-app chats against FakeClaudeHost, which checks every signature itself. */
class ClaudeControllersTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var agent: FakeClaudeHost
    private lateinit var dir: File
    private lateinit var services: Services

    @BeforeTest
    fun setUp() {
        agent = FakeClaudeHost()
        dir = Files.createTempDirectory("dst-claude").toFile()
        services = Services.open(dir)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        agent.close()
    }

    private fun newPc() = ServerProfile(type = ServerType.LINUX_CLAUDE, name = "pc", host = "127.0.0.1", username = "", port = agent.port)

    /** Pairs through the controller, as the edit screen does; returns the saved profile. */
    private fun paired(): ServerProfile {
        val c = ClaudePairingController(scope, services, deviceName = { "WIN-test" })
        var message: String? = null
        c.save(newPc(), "123456") { message = it }
        waitFor("paired") { message != null }
        return services.profiles.value.single()
    }

    // ---- pairing and the secret ----

    @Test
    fun `pairing stores a fresh secret only in the encrypted store and the agent then accepts signed calls`() {
        val p = paired()
        assertEquals("WIN-test", p.deviceName)
        val secret = services.secrets.load(p.id, SecretKind.CLAUDE_DEVICE)!!
        assertTrue(ClaudeSigner.isValidSecret(secret))
        assertEquals(secret, agent.devices["WIN-test"], "the agent knows the secret this computer made")
        // Never in the profile file, never in plaintext on disk.
        assertFalse(File(dir, "profiles.json").readText().contains(secret))
        assertFalse(File(dir, "secrets.json").readText().contains(secret))
        assertEquals("mypc", ClaudeAccess.client(services, p)!!.info().hostname)
        assertTrue(agent.refused.isEmpty())
    }

    @Test
    fun `a wrong code stores nothing and says so`() {
        val c = ClaudePairingController(scope, services, deviceName = { "WIN-test" })
        c.save(newPc(), "000000") { error("must not finish") }
        waitFor("error") { c.state.value.error != null }
        assertTrue(c.state.value.error!!.startsWith("Wrong or expired code"), c.state.value.error)
        assertTrue(services.profiles.value.isEmpty())
        assertTrue(agent.devices.isEmpty())
    }

    @Test
    fun `a failed re-pair keeps the old pairing`() {
        val p = paired()
        val old = services.secrets.load(p.id, SecretKind.CLAUDE_DEVICE)
        agent.pairingCode = "654321"
        val c = ClaudePairingController(scope, services)
        c.save(p, "111111") { error("must not finish") }
        waitFor("error") { c.state.value.error != null }
        assertEquals(old, services.secrets.load(p.id, SecretKind.CLAUDE_DEVICE))
        assertNotNull(ClaudeAccess.client(services, p))
    }

    @Test
    fun `saving without a code needs an existing pairing`() {
        val c = ClaudePairingController(scope, services)
        c.save(newPc(), "") { error("must not finish") }
        assertEquals("Enter the code from `benchyard-agent pair` on the PC.", c.state.value.error)
        val p = paired()
        var done = false
        c.save(p.copy(name = "renamed"), "") { done = true }
        assertTrue(done)
        assertEquals("renamed", services.profiles.value.single().name)
        assertEquals("WIN-test", services.profiles.value.single().deviceName)
    }

    @Test
    fun `an unreadable or malformed stored secret means unpaired, and deleting the PC removes the secret`() {
        val p = paired()
        services.secrets.save(p.id, SecretKind.CLAUDE_DEVICE, "not-hex")
        assertNull(ClaudeAccess.client(services, p))
        assertFalse(ClaudeAccess.isPaired(services, p))
        services.secrets.save(p.id, SecretKind.CLAUDE_DEVICE, ClaudeSigner.newSecret())
        services.delete(p.id)
        assertNull(services.secrets.load(p.id, SecretKind.CLAUDE_DEVICE))
    }

    @Test
    fun `device names are safe for the agent`() {
        assertTrue(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}").matches(ClaudeAccess.newDeviceName("Lisa's PC (work)")))
        assertTrue(ClaudeAccess.newDeviceName("").startsWith("windows-"))
    }

    // ---- signature failures ----

    @Test
    fun `a revoked device turns the screen into pair again`() {
        val p = paired()
        agent.devices.clear()
        val c = ClaudeHostController(scope)
        c.open(ClaudeAccess.client(services, p)!!)
        waitFor("error") { c.state.value.error != null }
        assertTrue(c.state.value.needsPairing)
        assertTrue(c.state.value.error!!.contains("pair again"), c.state.value.error)
        assertTrue("unknown_device" in agent.refused)
    }

    @Test
    fun `a wrong secret is refused as a bad signature and asks to pair again`() {
        val p = paired()
        val c = ClaudeHostController(scope)
        c.open(ClaudeHostClient(p.host, p.port, p.deviceName, ClaudeSigner.newSecret()))
        waitFor("error") { c.state.value.error != null }
        assertTrue(c.state.value.needsPairing)
        assertTrue("bad_signature" in agent.refused)
    }

    @Test
    fun `a clock far off the PC's is explained, not mistaken for unpaired`() {
        val p = paired()
        val secret = services.secrets.load(p.id, SecretKind.CLAUDE_DEVICE)!!
        val c = ClaudeHostController(scope)
        c.open(ClaudeHostClient(p.host, p.port, p.deviceName, secret, clock = { System.currentTimeMillis() / 1000 - 3_600 }))
        waitFor("error") { c.state.value.error != null }
        assertFalse(c.state.value.needsPairing)
        assertTrue(c.state.value.error!!.contains("clock"), c.state.value.error)
    }

    @Test
    fun `an older reload finishing last does not undo a newer one`() {
        val p = paired()
        val c = ClaudeHostController(scope)
        c.open(ClaudeAccess.client(services, p)!!)
        waitFor("loaded") { c.state.value.info != null }
        // The first reload reads info before the API key is set, then is held until the second one has finished.
        val held = java.util.concurrent.CountDownLatch(1)
        val first = java.util.concurrent.CountDownLatch(1)
        agent.onInfo = { agent.onInfo = null; first.countDown(); held.await(10, java.util.concurrent.TimeUnit.SECONDS) }
        c.reload()
        assertTrue(first.await(5, java.util.concurrent.TimeUnit.SECONDS))
        agent.apiKeyPresent = true
        c.reload()
        waitFor("newer reload") { c.state.value.info?.apiKeyPresent == true }
        held.countDown()
        Thread.sleep(500)
        assertEquals(true, c.state.value.info?.apiKeyPresent)
    }

    // ---- Control Deck ----

    private fun host(): ClaudeHostController {
        val c = ClaudeHostController(scope, restartFirstWaitMs = 10, restartPollMs = 10, restartTimeoutMs = 2_000)
        c.open(ClaudeAccess.client(services, paired())!!)
        waitFor("folders") { c.state.value.folders.isNotEmpty() && c.state.value.stats != null }
        return c
    }

    @Test
    fun `folders, defaults, host health and folder disk use load`() {
        val c = host()
        val s = c.state.value
        assertEquals(listOf("myproject", "waiting-one"), s.folders.map { it.name })
        assertEquals("claude-sonnet-5-5", s.defaults!!.model)
        assertEquals(16, s.stats!!.host.cores)
        assertEquals(6, s.stats!!.disk("myproject")!!.worktrees.size)
        assertEquals(ClaudeHealth.INPUT_REQUIRED, s.folders[1].health)
    }

    @Test
    fun `start, log toggle, keys, autostart, stop and restart reach the agent`() {
        val c = host()
        c.start("myproject")
        waitFor("started") { c.state.value.folders.first { it.name == "myproject" }.health == ClaudeHealth.ONLINE && "myproject" !in c.state.value.busy }
        c.log("myproject")
        waitFor("log") { c.state.value.output["myproject"] == "line one\nline two" }
        c.log("myproject")
        assertNull(c.state.value.output["myproject"], "a second click folds the log away")
        c.sendKey("waiting-one", ClaudeKey.entries.first { it.wire == "y" })
        waitFor("key") { "waiting-one" !in c.state.value.busy && c.state.value.output["waiting-one"] == "sent y" }
        c.setAutostart("myproject", true)
        waitFor("autostart") { "myproject" !in c.state.value.busy && agent.actions.contains("myproject autostart true") }
        c.restart("myproject")
        waitFor("restart") { agent.actions.contains("myproject restart") && "myproject" !in c.state.value.busy }
        c.stop("myproject")
        waitFor("stopped") { agent.actions.contains("myproject stop") && "myproject" !in c.state.value.busy }
        assertEquals(ClaudeHealth.OFFLINE, c.state.value.folders.first { it.name == "myproject" }.health)
    }

    @Test
    fun `clone and new folder create cards, and a bad repo is reported`() {
        val c = host()
        c.create("owner/newrepo", clone = true)
        waitFor("clone") { c.state.value.folders.any { it.name == "newrepo" } && !c.state.value.creating }
        assertTrue(c.state.value.createOutput!!.contains("press Start"))
        c.create("not a repo", clone = true)
        waitFor("error") { c.state.value.createError != null }
        c.create("scratch", clone = false)
        waitFor("new") { c.state.value.folders.any { it.name == "scratch" } }
    }

    @Test
    fun `agent update waits for the new version to answer`() {
        val c = host()
        c.checkUpdate()
        waitFor("check") { c.state.value.update?.available == true }
        agent.staleInfoAfterUpdate = 2
        c.update()
        waitFor("updated") { c.state.value.updateStatus == "Now running agent 1.1.0." }
        waitFor("reloaded") { c.state.value.info?.agentVersion == "1.1.0" }
        assertFalse(c.state.value.updating)
    }

    @Test
    fun `the deck's refresh re-reads the chats, so Now's helper count stays current`() {
        agent.hasChat = true
        agent.hasSessions = true
        val c = host()
        waitFor("loaded") { c.state.value.info != null }
        val chat = agent.chat.start("myproject", new = true).getString("id")
        agent.chat.send(org.json.JSONObject().put("chat", chat).put("id", "msg-helpers-1").put("text", "start helpers"))
        c.poll()
        waitFor("two running") { c.state.value.chats["myproject"]?.singleOrNull()?.helpers == 2 }
        agent.chat.helperEnd(chat, "htests", "completed", "All pass.")
        agent.chat.helperEnd(chat, "hlogs", "completed", "Read them.")
        c.poll()
        waitFor("none running") { c.state.value.chats["myproject"]?.singleOrNull()?.helpers == 0 }
    }

    @Test
    fun `sessions list, rename, archive and move to Remote Control`() {
        agent.hasChat = true
        agent.hasSessions = true
        agent.hasRenameSession = true
        agent.hasMoveToRemoteControl = true
        val sid = agent.chat.addConversation("myproject", "Fix the build")
        val c = host()
        c.sessions.show("myproject")
        waitFor("sessions") { c.sessions.state.value.sessions.isNotEmpty() }
        val s = c.sessions.state.value.sessions.single()
        assertEquals(sid, s.session)
        c.sessions.rename("myproject", s, "Build fix")
        waitFor("renamed") { c.sessions.state.value.sessions.single().title == "Build fix" }
        var moved = false
        c.sessions.moveToRemoteControl("myproject", s) { moved = true }
        waitFor("moved") { moved }
        assertTrue(agent.moves.single().contains(sid))
        // Remote Control runs it now: archiving asks first, since it stops Remote Control for the folder.
        c.sessions.archive(s, true)
        waitFor("asked") { c.sessions.state.value.askStopRemoteControl == s }
        c.sessions.archive(s, true, stopRemoteControl = true)
        waitFor("archived") { c.sessions.state.value.sessions.isEmpty() && !c.sessions.state.value.loading }
        c.sessions.showArchived(true)
        waitFor("archived list") { c.sessions.state.value.sessions.any { it.session == sid } }
    }

    @Test
    fun `archiving Remote Control's conversation asks first, then stops Remote Control`() {
        agent.hasChat = true
        agent.hasSessions = true
        val sid = agent.chat.addConversation("myproject", "Fix the build")
        agent.startRemoteControl("myproject")
        val c = host()
        c.sessions.show("myproject")
        waitFor("sessions") { c.sessions.state.value.sessions.isNotEmpty() }
        val s = c.sessions.state.value.sessions.single()
        c.sessions.archive(s, true)
        waitFor("asked") { c.sessions.state.value.askStopRemoteControl == s }
        assertTrue(agent.chat.archivedIds().isEmpty())
        waitFor("back in the list") { c.sessions.state.value.sessions.any { it.session == sid } }
        c.sessions.keepRemoteControl()
        assertEquals(null, c.sessions.state.value.askStopRemoteControl)
        c.sessions.archive(s, true, stopRemoteControl = true)
        waitFor("archived") { sid in agent.chat.archivedIds() }
        waitFor("notice") { c.sessions.state.value.notice == "Archived, and Remote Control in this folder is stopped." }
        assertTrue("myproject stop" in agent.actions)
    }

    // ---- chat ----

    private fun chat(): Pair<ClaudeChatController, ServerProfile> {
        agent.hasChat = true
        agent.hasSessions = true
        agent.hasReactions = true
        agent.hasRenameSession = true
        val p = paired()
        val c = ClaudeChatController(scope, dir)
        c.open(ClaudeAccess.client(services, p)!!, "myproject", ChatTarget.New)
        waitFor("chat") { c.state.value.chat != null && c.state.value.sync.connected }
        return c to p
    }

    @Test
    fun `a typed message gets Claude's reply, kept in the history file`() {
        val (c, _) = chat()
        assertEquals(listOf("Agent reached over Tailscale", "Claude is up in ~/repos/myproject"), c.state.value.steps.map { it.label })
        c.send("hello there")
        waitFor("reply") { c.state.value.sync.view.items.any { it is ChatItem.Reply && it.text == "You said: hello there" } }
        assertEquals("hello there", agent.chat.sent.single().text)
        assertFalse(agent.chat.sent.single().voice)
        waitFor("cache") { File(dir, "claude-chats").listFiles().orEmpty().any { it.readText().contains("You said: hello there") } }
        c.close()
    }

    @Test
    fun `permission questions are answered, reactions sent, and the permission mode is never touched`() {
        val (c, _) = chat()
        c.send("needs permission please")
        waitFor("question") { c.state.value.sync.view.openPermission != null }
        val q = c.state.value.sync.view.openPermission!!
        c.answer(q.id, true)
        waitFor("answered") { agent.chat.answers.isNotEmpty() && c.state.value.sync.view.openPermission == null }
        val reply = c.state.value.sync.view.items.filterIsInstance<ChatItem.Reply>().last { it.seq != null }
        c.react(reply, "🚀")
        waitFor("reaction") { agent.chat.reactions.isNotEmpty() }
        assertTrue(agent.chat.modes.isEmpty(), "the Claude app owns permission mode")
        c.close()
    }

    @Test
    fun `attach uploads a file and a shared file downloads to a safe place`() {
        val (c, _) = chat()
        val f = File(dir, "notes.txt").apply { writeText("some notes") }
        c.attach(f)
        waitFor("uploaded") { c.state.value.attachments.singleOrNull()?.done == true }
        c.send("see attached")
        waitFor("sent") { agent.chat.sent.any { it.files.isNotEmpty() } }
        assertTrue(c.state.value.attachments.isEmpty())

        c.send("please share the report")
        waitFor("shared") { c.state.value.sync.view.items.any { it is ChatItem.SharedFile } }
        val shared = c.state.value.sync.view.items.filterIsInstance<ChatItem.SharedFile>().single().file
        var got: File? = null
        c.download(shared) { got = it }
        waitFor("downloaded") { got != null }
        assertContentEquals(agent.chat.sharedBytes, got!!.readBytes())
        assertTrue(got!!.canonicalPath.startsWith(File(dir, "claude-files").canonicalPath))
        c.close()
    }

    @Test
    fun `new session asks first once the chat has messages`() {
        val (c, _) = chat()
        val first = c.state.value.chat!!.id
        c.send("hi")
        waitFor("sent") { agent.chat.sent.isNotEmpty() }
        c.newChat()
        assertTrue(c.state.value.confirmNew)
        c.startNewChat()
        waitFor("new chat") { c.state.value.chat != null && c.state.value.chat!!.id != first }
        c.close()
    }

    @Test
    fun `renaming the open chat retitles it`() {
        val (c, _) = chat()
        c.rename("My chat")
        waitFor("renamed") { c.state.value.chat?.title == "My chat" }
        c.close()
    }

    @Test
    fun `file names from the PC cannot leave the downloads folder or run`() {
        val base = File(dir, "claude-files")
        val evil = ChatFiles.destination(base, ChatFile("../../x", "..\\..\\evil.exe", 1, "application/octet-stream"))
        assertTrue(evil.canonicalPath.startsWith(base.canonicalPath + File.separator), evil.path)
        assertEquals("evil.exe", evil.name)
        assertEquals("a_b.txt", ChatFiles.destination(base, ChatFile("id", "a:b.txt", 1, "text/plain")).name)
        assertFalse(ChatFiles.safeToOpen(evil))
        assertFalse(ChatFiles.safeToOpen(File("page.html")))
        assertTrue(ChatFiles.safeToOpen(File("shot.PNG")))
        assertEquals("file", ChatFiles.destination(base, ChatFile("..", "..", 1, "x")).name)
    }
}
