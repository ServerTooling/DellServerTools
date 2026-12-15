package com.lilayam.dellservertools.core.claude

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SpecSectionsTest {
    private fun titles(text: String) = SpecSections.split(text).map { it.title }

    @Test
    fun `cuts at headings outside code blocks`() {
        assertEquals(listOf("Dark mode", "Goal", "Tests"),
            titles("# Dark mode\n\nIntro\n## Goal\nx\n### Detail\n```\n## not a heading\n```\n## Tests\ny"))
        assertEquals(listOf("Start"), titles("only text"))
        assertEquals(listOf("Start", "A"), titles("before\r\n# A\r\nx"))
        assertEquals(listOf("A"), titles("\n\n# A\n"))
        assertEquals(listOf("Start"), titles(""))
    }

    @Test
    fun `the sections are the whole text, to the character`() {
        for (text in listOf("", "\n\n", "# A\r\n\r\n## B\r\nx", "x\n# A\n~~~~\n# b\n~~~\n# c\n~~~~\n# D\n<!-- hidden -->", "# A\n```\n# never closed\n")) {
            assertEquals(text, SpecSections.split(text).joinToString("") { it.text })
        }
    }

    @Test
    fun `a spec is approved only after its last section was shown`() {
        val spec = ClaudeSpec("myproject", "x", "X", "h", SpecApproval.NEW, null, "# A\n## B\n## C\n")
        val start = SpecReading(spec)
        assertFalse(start.canApprove || start.go(1).canApprove)
        assertTrue(start.go(1).go(2).canApprove)
        assertTrue(start.go(2).go(0).canApprove)
        assertEquals(2, start.go(9).index)
        assertFalse(start.copy(spec = spec.copy(problem = "hidden characters")).go(2).canApprove)
        assertFalse(start.copy(spec = spec.copy(approval = SpecApproval.APPROVED)).go(2).canApprove)
        assertTrue(SpecReading(spec.copy(text = "one part")).canApprove)
    }

    @Test
    fun `progress comes from the plan's checkboxes`() {
        val run = ClaudeBuildsJson.run(org.json.JSONObject("""{"id":"a","status":"running","group":"active","created":100.5,"ended":null,
            "done":0,"total":0,"title":"X","commits":null,"error":null}"""))
        assertNull(run.fraction)
        assertNull(run.commits)
        assertEquals("Running · Planning · 1m", run.headline(160))
        val later = run.copy(done = 3, total = 4)
        assertEquals(0.75f, later.fraction)
        assertEquals("Needs permission · 3 of 4 steps · 2m", later.copy(asks = listOf(RunAsk("1", "Bash", "", ""))).headline(220))
        assertEquals("Failed · 3 of 4 steps · 5m", later.copy(status = RunStatus.FAILED, group = RunGroup.ATTENTION, ended = 400).headline(9999))
    }

    @Test
    fun `a finished run's push result is read, and only an older agent's runs have none`() {
        fun run(push: String) = ClaudeBuildsJson.run(org.json.JSONObject("""{"id":"a","status":"done","group":"history","created":1,
            "ended":2,"done":3,"total":3,"title":"X","push":$push}"""))
        val pushed = run("""{"result":"pushed","reason":null,"message":"Pushed","detail":null,
            "url":"https://github.com/example-org/example-repo/compare/claude-run/x?expand=1"}""").push!!
        assertEquals(PushResult.PUSHED to "Pushed", pushed.result to pushed.message)
        assertEquals("https://github.com/example-org/example-repo/compare/claude-run/x?expand=1", pushed.prUrl)
        assertNull(pushed.action)
        assertNull(run("""{"result":"pushed","message":"Pushed","url":"javascript:alert(1)"}""").push!!.prUrl, "only GitHub pages open")
        assertNull(run("""{"result":"pushed","message":"Pushed","url":null}""").push!!.prUrl)
        val off = run("""{"result":"not_pushed","reason":"switched_off","message":"Not pushed: switched off","detail":null,"url":null}""").push!!
        assertEquals("Push" to "Not pushed: switched off", off.action to off.message)
        assertNull(run("""{"result":"not_pushed","reason":"uncommitted","message":"Not pushed: the worktree has uncommitted changes"}""").push!!.action)
        val failed = run("""{"result":"push_failed","reason":null,"message":"Push failed","detail":"rejected","url":null}""").push!!
        assertEquals(Triple(PushResult.PUSH_FAILED, "Push again", "rejected"), Triple(failed.result, failed.action, failed.detail))
        assertNull(run("null").push)
        assertNull(run("""{"result":"something new"}""").push)
        assertNull(ClaudeBuildsJson.spec(org.json.JSONObject("""{"folder":"f","spec":"s"}""")).push, "an older agent never pushes")
        assertEquals(false, ClaudeBuildsJson.spec(org.json.JSONObject("""{"folder":"f","spec":"s","push":false}""")).push)
    }
}
