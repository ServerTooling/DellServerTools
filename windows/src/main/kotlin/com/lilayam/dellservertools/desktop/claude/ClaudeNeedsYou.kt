package com.lilayam.dellservertools.desktop.claude

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.claude.ClaudeFolder
import com.lilayam.dellservertools.core.claude.LiveSession
import com.lilayam.dellservertools.core.claude.LiveSessionsState
import com.lilayam.dellservertools.core.claude.SessionAlerts
import com.lilayam.dellservertools.desktop.ExternalLinks

/** The Control Deck's top (as on Android): the API-key warning and the "Needs you" panel. */
fun LazyListScope.claudeAlertItems(
    apiKeyPresent: Boolean,
    live: LiveSessionsState,
    folders: List<ClaudeFolder>,
    open: (String) -> Unit = { ExternalLinks.open(it) },
    /** What may count as seen now ([SessionAlerts.seenOnDeck]); null: nothing. */
    toMark: List<LiveSession>? = null,
    onSeen: (List<LiveSession>) -> Unit = {},
    /** Opens a build that needs you. */
    onRun: (String) -> Unit = {},
) {
    // Always first and empty: a lazy list holds on to its first visible item, so without this an alert arriving above
    // that item would land off screen on a deck that is at its top.
    item(key = "deck/top") {}
    if (apiKeyPresent) item(key = "deck/api-key-warning") { ApiKeyBanner() }
    if (live.supported) item(key = "deck/needs-you") {
        NeedsYouPanel(live, folders, open, onRun)
        // Marked from inside the panel's item: a lazy list only composes it while it is on screen.
        if (toMark != null) LaunchedEffect(live.generation) { onSeen(toMark) }
    }
}

@Composable
private fun ApiKeyBanner() {
    Card(
        Modifier.fillMaxWidth().border(1.dp, DeckColors.warn, RoundedCornerShape(12.dp)).testTag("claude-api-key-warning"),
        colors = CardDefaults.cardColors(containerColor = DeckColors.warn.copy(alpha = 0.10f)),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("⚠ API KEY ON THIS PC", color = DeckColors.warn, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold)
            Text(
                "ANTHROPIC_API_KEY or ANTHROPIC_AUTH_TOKEN is set in the agent's environment. Claude started with it would " +
                    "bill that API key instead of your Claude login. The agent starts Claude without it; remove it from the " +
                    "PC's shell profile so a claude started in a terminal doesn't use it either.",
                fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

@Composable
private fun NeedsYouPanel(live: LiveSessionsState, folders: List<ClaudeFolder>, open: (String) -> Unit, onRun: (String) -> Unit) {
    val sessions = live.needsYou
    val now = System.currentTimeMillis() / 1000
    Card(
        Modifier.fillMaxWidth()
            .then(if (sessions.isEmpty()) Modifier else Modifier.border(1.dp, DeckColors.warn, RoundedCornerShape(12.dp)))
            .testTag("needs-you"),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(if (sessions.isEmpty()) "NEEDS YOU" else "NEEDS YOU [${sessions.size}]", style = MaterialTheme.typography.labelLarge,
                color = if (sessions.isEmpty()) Color.Unspecified else DeckColors.warn)
            if (!live.known) {
                Text("Couldn't check the sessions on this PC yet.", fontSize = 13.sp,
                    modifier = Modifier.padding(top = 4.dp).testTag("needs-you-unknown"))
            } else if (sessions.isEmpty()) {
                Text("No session is waiting for you.", fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp).testTag("needs-you-none"))
            }
            sessions.forEach { s ->
                val link = SessionAlerts.link(s, folders)
                Column(Modifier.fillMaxWidth().padding(top = 12.dp).testTag("needs-you-${s.sessionId}")) {
                    Text(s.name, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Text("${(s.reason?.label ?: "Waiting").uppercase()}" + (s.question?.let { " · $it" } ?: ""),
                        color = DeckColors.warn, fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 3)
                    Text(listOfNotNull(s.folder, SessionAlerts.waited(s, now)).joinToString(" · "), color = DeckColors.off,
                        fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    if (s.run != null) {
                        Button(onClick = { onRun(s.run) }, modifier = Modifier.padding(top = 6.dp).testTag("needs-you-run-${s.run}")) {
                            Text("Open build")
                        }
                    } else if (link != null) {
                        // The answer is given in the Claude app; this app never types into the session.
                        Button(onClick = { open(link) }, modifier = Modifier.padding(top = 6.dp).testTag("needs-you-open-${s.sessionId}")) {
                            Text("Answer in Claude ↗")
                        }
                    } else {
                        Text("Not on Remote Control: answer it on the PC.", fontSize = 12.sp, color = DeckColors.off,
                            modifier = Modifier.padding(top = 4.dp))
                    }
                }
            }
        }
    }
}
