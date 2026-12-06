package com.lilayam.dellservertools.desktop.reminders

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.core.JsonFileStore
import com.lilayam.dellservertools.core.reminders.ReminderBook
import com.lilayam.dellservertools.desktop.App
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.node.pollUntil
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Reminders screen on the desktop: create, edit, done, delete, and the notice for ones missed while closed. */
@OptIn(ExperimentalTestApi::class)
class RemindersUiTest {
    private fun ComposeUiTest.shows(tag: String) = pollUntil("tag $tag to show") { onNodeWithTag(tag).assertIsDisplayed(); true }
    private fun ComposeUiTest.has(tag: String) = onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.open(dir: File): Services {
        val s = Services.open(dir)
        setContent { App(s) }
        shows("open-reminders")
        onNodeWithTag("open-reminders").performClick()
        shows("reminders-list")
        return s
    }

    @Test
    fun `create, edit, mark done, reopen and delete`() = runComposeUiTest {
        val s = open(Files.createTempDirectory("dst-rem").toFile())
        shows("reminders-empty")
        shows("reminders-info")

        onNodeWithTag("reminder-add").performClick()
        shows("reminder-field-title")
        onNodeWithTag("reminder-field-title").performTextInput("Call the plumber")
        onNodeWithTag("reminder-field-note").performTextInput("about the tap")
        onNodeWithTag("reminder-quick-0").performClick() // in one hour
        onNodeWithTag("reminder-save").performClick()
        pollUntil("the new reminder to show") { s.reminders.state.value.reminders.size == 1 }
        val id = s.reminders.state.value.reminders.single().id
        shows("reminder-row-$id")
        assertEquals("about the tap", s.reminders.state.value.reminders.single().note)

        onNodeWithTag("reminder-edit-$id").performClick()
        shows("reminder-field-title")
        onNodeWithTag("reminder-field-title").performTextReplacement("Call the boiler guy")
        onNodeWithTag("reminder-save").performClick()
        pollUntil("the edit to save") { s.reminders.state.value.reminders.single().title == "Call the boiler guy" }

        onNodeWithTag("reminder-done-$id").performClick()
        shows("reminder-undone-$id")
        onNodeWithTag("reminder-undone-$id").performClick()
        shows("reminder-done-$id")

        onNodeWithTag("reminder-delete-$id").performClick()
        shows("reminders-empty")
    }

    @Test
    fun `a bad date is explained and a missed reminder is announced in the UI until dismissed`() = runComposeUiTest {
        val dir = Files.createTempDirectory("dst-rem2").toFile()
        // A reminder that was set earlier and came due while the app was closed.
        var clock = System.currentTimeMillis() - 7_200_000L
        val book = ReminderBook(JsonFileStore(File(dir, "reminders.json")), { clock }, { "m1" })
        book.add("Pay rent", "", clock + 3_600_000L)
        clock = System.currentTimeMillis()

        val s = Services.open(dir)
        val tray = mutableListOf<String>()
        s.reminders.catchUp { tray += it.title } // what the app does when it starts
        assertEquals(listOf("Missed reminder: Pay rent"), tray)
        setContent { App(s) }
        shows("open-reminders")
        onNodeWithTag("open-reminders").performClick()
        shows("reminders-missed-banner")
        onNodeWithTag("reminder-when-m1").assertTextContains("missed while closed", substring = true)

        onNodeWithTag("reminders-dismiss-missed").performClick()
        pollUntil("the notice to go") { !has("reminders-missed-banner") }
        assertTrue(has("reminder-row-m1"))

        onNodeWithTag("reminder-add").performClick()
        shows("reminder-field-title")
        onNodeWithTag("reminder-field-title").performTextInput("x")
        onNodeWithTag("reminder-field-date").performTextReplacement("soon")
        onNodeWithTag("reminder-save").performClick()
        shows("reminder-form-error")
        onNodeWithTag("reminder-form-error").assertTextContains("yyyy-MM-dd", substring = true)
        onNodeWithTag("reminder-cancel").performClick()
        assertFalse(has("reminder-save"))
    }
}
