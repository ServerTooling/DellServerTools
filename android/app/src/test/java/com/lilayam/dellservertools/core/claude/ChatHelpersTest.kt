package com.lilayam.dellservertools.core.claude

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ChatHelpersTest {
    private var seq = 0L

    private fun helper(id: String, state: String = "running", started: Double = 1000.0, ended: Double? = null,
                       step: String = "", summary: String = "", tool: String? = "toolu_$id", tools: Int = 0) =
        ChatEvent.Helper(++seq, started, ChatHelper(id, tool, HelperKind.AGENT, "Helper $id", HelperState.fromWire(state),
            step, tools, started, ended, summary))

    @Test
    fun `the newest event for a helper is its state, running ones first in the order they started`() {
        val events = listOf(
            helper("a", started = 1000.0),
            helper("b", started = 1010.0),
            helper("c", started = 990.0),
            helper("a", "completed", started = 1000.0, ended = 1100.0, summary = "All pass."),
            helper("d", "failed", started = 900.0, ended = 1050.0),
        )
        val hs = ChatHelpers.from(events)
        assertEquals(listOf("c", "b", "a", "d"), hs.map { it.id })
        assertEquals(HelperState.COMPLETED, hs.first { it.id == "a" }.state)
        assertEquals("Done · All pass.", hs.first { it.id == "a" }.detail)
        assertEquals("Failed", hs.first { it.id == "d" }.detail)
    }

    @Test
    fun `the strip names how many run and the one running longest, and is gone when none runs`() {
        val one = ChatHelpers.from(listOf(helper("a", started = 1000.0, step = "Bash: go test ./...")))
        assertEquals("1 helper · Helper a · 4m 10s", ChatHelpers.strip(one, 1253.0))
        val three = ChatHelpers.from(listOf(helper("a", started = 1000.0), helper("b", started = 900.0), helper("c")))
        assertEquals("3 helpers · Helper b · 5m 30s", ChatHelpers.strip(three, 1235.0))
        val done = ChatHelpers.from(listOf(helper("a", "completed", ended = 1001.0)))
        assertNull(ChatHelpers.strip(done, 2000.0))
        assertNull(ChatHelpers.strip(emptyList(), 2000.0))
    }

    @Test
    fun `elapsed time moves in tens of seconds so the clock doesn't tick every second`() {
        assertEquals("0s", ChatHelpers.elapsed(0))
        assertEquals("9s", ChatHelpers.elapsed(9))
        assertEquals("10s", ChatHelpers.elapsed(19))
        assertEquals("50s", ChatHelpers.elapsed(59))
        assertEquals("1m 0s", ChatHelpers.elapsed(60))
        assertEquals("59m 50s", ChatHelpers.elapsed(3599))
        assertEquals("1h 5m", ChatHelpers.elapsed(3900))
        assertEquals("Starting", ChatHelpers.from(listOf(helper("a"))).single().detail)
        assertEquals(null, ChatHelpers.runningLabel(0))
        assertEquals("1 helper running", ChatHelpers.runningLabel(1))
        assertEquals("2 helpers running", ChatHelpers.runningLabel(2))
    }

    @Test
    fun `the agent call that started a helper opens its log, and helper events add no rows`() {
        val events = listOf(
            ChatEvent.User(++seq, 0.0, "m1", "run the tests", false, emptyList()),
            ChatEvent.Tool(++seq, 0.0, "toolu_a", "Agent", "Agent: Run the tests"),
            helper("a"),
            ChatEvent.ToolDone(++seq, 0.0, "toolu_a", false),
            ChatEvent.Tool(++seq, 0.0, "toolu_x", "Bash", "Bash: ls"),
        )
        val view = ChatTimeline.build(events, null, emptyList())
        val tools = view.items.filterIsInstance<ChatItem.Tools>().single().tools
        assertEquals(listOf("a", null), tools.map { it.helper })
        assertEquals(2, view.items.size)
        assertEquals(listOf("a"), view.helpers.map { it.id })
    }

    @Test
    fun `helper events and logs read from the agent's JSON and survive the phone's cache`() {
        val o = JSONObject("""{"seq": 7, "t": 1.5, "type": "helper", "id": "a1b2", "tool": "toolu_1", "kind": "agent",
            "description": "Run the tests", "state": "running", "step": "Bash: go test ./...", "tools": 3,
            "started": 1000.0, "ended": null, "summary": ""}""")
        val e = ClaudeChatJson.event(o) as ChatEvent.Helper
        assertEquals(ChatHelper("a1b2", "toolu_1", HelperKind.AGENT, "Run the tests", HelperState.RUNNING,
            "Bash: go test ./...", 3, 1000.0, null, ""), e.helper)
        assertEquals(e, ClaudeChatJson.event(ClaudeChatJson.toJson(e)))
        val cmd = ClaudeChatJson.event(JSONObject("""{"seq": 8, "type": "helper", "id": "b", "tool": null,
            "kind": "command", "state": "stopped", "started": 1, "ended": 2}""")) as ChatEvent.Helper
        assertEquals(HelperKind.COMMAND, cmd.helper.kind)
        assertEquals(null, cmd.helper.tool)
        assertEquals(2.0, cmd.helper.ended)
        assertEquals("Helper", cmd.helper.description)

        val log = ChatHelpers.log(JSONObject("""{"helper": {"id": "a1b2", "state": "completed", "started": 1, "ended": 9},
            "lines": [{"n": 1, "t": 2, "kind": "tool", "text": "Bash: go test"}, {"n": 2, "kind": "text", "text": "Done."},
                      {"n": 3, "kind": "error", "text": "exit 1"}], "last": 3, "more": false}"""))
        assertEquals(listOf(HelperLine.Kind.TOOL, HelperLine.Kind.TEXT, HelperLine.Kind.ERROR), log.lines.map { it.kind })
        assertEquals(3, log.last)
        assertEquals(HelperState.COMPLETED, log.helper.state)
        assertEquals(2, ClaudeChatJson.chat(JSONObject("""{"id": "c", "helpers": 2}""")).helpers)
        assertEquals(0, ClaudeChatJson.chat(JSONObject("""{"id": "c"}""")).helpers)
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 5000
        while (!cond()) {
            check(System.currentTimeMillis() < until) { "timed out waiting for $what" }
            Thread.sleep(10)
        }
    }

    @Test
    fun `an open log follows a running helper and stops once it has ended`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val calls = java.util.concurrent.CopyOnWriteArrayList<Int>()
        fun h(state: String) = ChatHelper("a", null, HelperKind.AGENT, "Run", HelperState.fromWire(state), "", 0, 0.0, null, "")
        val pages = java.util.concurrent.ConcurrentLinkedDeque(listOf(
            HelperLog(h("running"), listOf(HelperLine(1, 0.0, HelperLine.Kind.TOOL, "Bash: ls")), 1, false),
            HelperLog(h("running"), emptyList(), 1, false),
            HelperLog(h("completed"), listOf(HelperLine(2, 0.0, HelperLine.Kind.TEXT, "Done.")), 2, false),
        ))
        val f = HelperLogFollower(scope, pollMs = 30) { _, after -> calls += after; pages.removeFirst() }
        f.open("a")
        waitFor("the helper to end") { f.state.value?.helper?.state == HelperState.COMPLETED }
        assertEquals(listOf("Bash: ls", "Done."), f.state.value!!.lines.map { it.text })
        assertEquals(listOf(0, 1, 1), calls.toList())
        Thread.sleep(200)
        assertEquals(3, calls.size)  // ended: no more reads
        f.close()
        assertTrue(f.state.value == null)
        scope.cancel()
    }

    @Test
    fun `a log the PC no longer has says so and stops`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val f = HelperLogFollower(scope, pollMs = 30) { _, _ ->
            calls.incrementAndGet()
            throw ClaudeApiException(404, "unknown_helper", "unknown helper")
        }
        f.open("gone")
        waitFor("the error") { f.state.value?.error != null }
        assertEquals("This helper's log is no longer on the PC.", f.state.value!!.error)
        Thread.sleep(200)
        assertEquals(1, calls.get())
        scope.cancel()
    }
}
