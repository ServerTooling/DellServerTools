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
}
