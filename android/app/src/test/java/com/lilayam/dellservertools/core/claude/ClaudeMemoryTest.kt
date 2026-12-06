package com.lilayam.dellservertools.core.claude

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ClaudeMemoryTest {
    @Test
    fun `names follow the agent's slug rule`() {
        listOf("tea", "tea-preference", "a1-b2-c3", "x".repeat(60)).forEach { assertNull(MemoryRules.nameError(it), it) }
        listOf("", "Tea", "tea_pref", "tea--pref", "-tea", "tea-", "tea pref", "../etc", "tea.md", "é", "x".repeat(61)).forEach {
            assertNotNull(MemoryRules.nameError(it), "'$it'")
        }
    }

    @Test
    fun `description is one line of 1 to 240 characters after collapsing whitespace`() {
        assertEquals("a b c", MemoryRules.collapse("  a\n b\t\tc  "))
        assertNull(MemoryRules.descriptionError("one\nline"))
        assertNotNull(MemoryRules.descriptionError("   \n "))
        assertNull(MemoryRules.descriptionError("x".repeat(240)))
        assertNotNull(MemoryRules.descriptionError("x".repeat(241)))
        // The count is taken after collapsing, as the agent does.
        assertNull(MemoryRules.descriptionError("x".repeat(120) + "\n\n\n\n" + "y".repeat(119)))
    }

    @Test
    fun `body is limited in bytes, not characters`() {
        assertNull(MemoryRules.bodyError("x".repeat(16 * 1024)))
        assertNotNull(MemoryRules.bodyError("x".repeat(16 * 1024 + 1)))
        assertNotNull(MemoryRules.bodyError("é".repeat(8 * 1024 + 1)))
        assertNull(MemoryRules.bodyError("é".repeat(8 * 1024)))
    }

    @Test
    fun `slug lowercases, keeps words and cuts at a word boundary`() {
        assertEquals("prefers-green-tea-no-sugar", MemoryRules.slug("Prefers GREEN tea, no sugar!"))
        assertEquals("note", MemoryRules.slug("???"))
        assertEquals("the-wifi-password", MemoryRules.slug("  the   wifi_password "))
        val long = MemoryRules.slug("word ".repeat(40))
        assertTrue(long.length <= 60 && !long.endsWith("-"), long)
        assertNull(MemoryRules.nameError(long))
        assertEquals(60, MemoryRules.slug("a".repeat(100)).length)
    }

    @Test
    fun `unique adds a counter and still fits`() {
        assertEquals("tea", MemoryRules.unique("tea", emptySet()))
        assertEquals("tea-2", MemoryRules.unique("tea", setOf("tea")))
        assertEquals("tea-3", MemoryRules.unique("tea", setOf("tea", "tea-2")))
        val base = "x".repeat(60)
        val u = MemoryRules.unique(base, setOf(base))
        assertEquals(60, u.length)
        assertNull(MemoryRules.nameError(u))
    }

    @Test
    fun `filter needs every word in the name, description or type`() {
        val a = ClaudeMemory("tea-preference", "Prefers green tea", MemoryType.USER, 10, 1)
        val b = ClaudeMemory("deploy-notes", "Runs on the NAS", MemoryType.PROJECT, 10, 2)
        val all = listOf(a, b)
        assertEquals(all, MemoryFilter.apply(all, "  "))
        assertEquals(listOf(a), MemoryFilter.apply(all, "GREEN"))
        assertEquals(listOf(b), MemoryFilter.apply(all, "nas deploy"))
        assertEquals(listOf(b), MemoryFilter.apply(all, "project"))
        assertEquals(emptyList<ClaudeMemory>(), MemoryFilter.apply(all, "green nas"))
    }

    @Test
    fun `capture makes a valid reference memory from free text`() {
        val d = MemoryCapture.draft("Buy oat milk\nand the good bread", taken = setOf("buy-oat-milk"))!!
        assertEquals("buy-oat-milk-2", d.name)
        assertEquals("Buy oat milk", d.description)
        assertEquals(MemoryType.REFERENCE, d.type)
        assertEquals("Buy oat milk\nand the good bread", d.body)
        assertNull(MemoryRules.error(d))
        assertNull(MemoryCapture.draft("  \n "))
    }

    @Test
    fun `capture takes the share's subject as the description and name`() {
        val d = MemoryCapture.draft("https://example.org/a", subject = "A great  article")!!
        assertEquals("a-great-article", d.name)
        assertEquals("A great article", d.description)
    }

    @Test
    fun `capture shortens a long first line to fit the description`() {
        val d = MemoryCapture.draft("word ".repeat(100))!!
        assertEquals(240, d.description.length)
        assertTrue(d.description.endsWith("…"))
        assertNull(MemoryRules.error(d))
    }

    @Test
    fun `capture of a symbol-only text still gets a valid name`() {
        val d = MemoryCapture.draft("🙂🙂")!!
        assertNull(MemoryRules.error(d))
        assertEquals("note", d.name)
    }

    @Test
    fun `memory json reads the fields, with and without a body`() {
        val m = ClaudeMemoryJson.memory(
            JSONObject("""{"name":"tea","description":"d","type":"feedback","size":5,"updated":99,"body":"hello"}"""),
        )
        assertEquals(ClaudeMemory("tea", "d", MemoryType.FEEDBACK, 5, 99, "hello"), m)
        val list = ClaudeMemoryJson.list(JSONObject("""{"memories":[{"name":"a","description":"d","type":"mystery","size":1,"updated":2}]}"""))
        assertEquals(MemoryType.REFERENCE, list.single().type)
        assertNull(list.single().body)
        assertEquals(emptyList<ClaudeMemory>(), ClaudeMemoryJson.list(JSONObject("{}")))
    }

    @Test
    fun `draft json sends a collapsed description and the wire type`() {
        val j = ClaudeMemoryJson.draft(MemoryDraft("tea", "a\nb", MemoryType.PROJECT, "x"))
        assertEquals("""{"name":"tea","description":"a b","type":"project","body":"x"}""", JSONObject(j.toString()).let {
            JSONObject().put("name", it.get("name")).put("description", it.get("description")).put("type", it.get("type"))
                .put("body", it.get("body")).toString()
        })
    }

    @Test
    fun `errors say what to do`() {
        fun e(status: Int, code: String) = ClaudeApiException(status, code, "msg")
        assertTrue(MemoryErrors.describe(e(409, "exists")).contains("already exists"))
        assertTrue(MemoryErrors.describe(e(404, "unknown_memory")).contains("gone"))
        assertTrue(MemoryErrors.describe(e(409, "too_many")).contains("500"))
        assertTrue(MemoryErrors.describe(e(404, "not_found")).contains("Update the agent"))
        assertEquals("msg", MemoryErrors.describe(e(500, "other")))
    }
}
