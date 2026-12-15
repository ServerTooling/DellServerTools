package com.lilayam.dellservertools.desktop.claude

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.desktop.App
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.node.pollUntil
import com.lilayam.dellservertools.testing.FakeClaudeHost
import com.lilayam.dellservertools.testing.ScriptedSpeech
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Speak mode on Windows, end to end through the UI: the folder's Speak button, words heard go to Claude exactly,
 * exactly the reply's spoken part is said, a permission question is asked and answered out loud, and Type instead
 * goes back to the typed chat. A scripted voice stands in for Windows speech (no microphone in CI).
 */
@OptIn(ExperimentalTestApi::class)
class SpeakUiTest {
    private fun ComposeUiTest.shows(tag: String) = pollUntil("tag $tag to show") { onNodeWithTag(tag).assertIsDisplayed(); true }

    @Test
    fun `speak with Claude from the folder's Speak button`() = runComposeUiTest {
        val speech = ScriptedSpeech()
        FakeClaudeHost().use { agent ->
            agent.hasChat = true
            agent.hasSessions = true
            val s = Services.open(Files.createTempDirectory("dst-speak").toFile())
            setContent { App(s, speechForTests = { speech.input to speech.output }) }
            onNodeWithTag("addLinuxPc").performClick()
            onNodeWithTag("field:name").performTextInput("Workstation")
            onNodeWithTag("field:host").performTextInput("127.0.0.1")
            onNodeWithTag("field:port").performTextReplacement(agent.port.toString())
            onNodeWithTag("field:pairCode").performTextInput("123456")
            onNodeWithTag("savePc").performClick()
            shows("deck-menu")
            with(DeckTest) { go("speak-myproject") }
            onNodeWithTag("speak-myproject").performClick()
            shows("start-chat-dialog")
            onNodeWithTag("start-new").performClick()
            shows("speak-panel")
            onNodeWithTag("speak-state", useUnmergedTree = true).assertTextContains("Ready")

            // Click the mic: hands-free, the words go out when the speaker pauses.
            onNodeWithTag("speak-mic").performClick()
            pollUntil("the mic to open") { speech.input.listening }
            speech.input.say("Hi, hello, can you hear me?")
            pollUntil("the message") { agent.chat.sent.any { it.text == "Hi, hello, can you hear me?" && it.voice } }
            pollUntil("the reply said") { speech.output.spoken.contains("Yes, I can hear you.") }

            pollUntil("the mic again") { speech.input.listening }
            speech.input.say("run the permission check")
            pollUntil("the question") { speech.output.spoken.any { it.startsWith("Claude wants to run a command.") } }
            shows("speak-yes")
            onNodeWithTag("speak-yes").performClick()
            pollUntil("the answer") { agent.chat.answers.isNotEmpty() }
            pollUntil("the result said") { speech.output.spoken.contains("Done, all 12 tests pass.") }
            assertTrue(speech.echoRisks.isEmpty(), speech.echoRisks.toString())

            // Back to typing: the full replies are in the chat.
            onNodeWithTag("speak-keyboard").performClick()
            shows("chat-input")
            assertEquals(false, speech.input.listening)
            onNodeWithTag("chat-speak").assertIsDisplayed()
        }
        speech.close()
    }
}
