package com.lilayam.dellservertools.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.lilayam.dellservertools.alerts.NeedsYouNotifier
import com.lilayam.dellservertools.alerts.NeedsYouWorker
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.claude.ClaudeFolder
import com.lilayam.dellservertools.core.claude.LiveSession
import com.lilayam.dellservertools.core.claude.LiveSessionsState
import com.lilayam.dellservertools.core.claude.SessionAlerts
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.BlueprintFonts
import com.lilayam.dellservertools.ui.theme.Button

/**
 * The Control Deck's top: the API-key warning and the "Needs you" panel. Kept apart from ClaudeHostScreen so the deck's
 * other sections change independently.
 */
fun LazyListScope.claudeAlertItems(
    apiKeyPresent: Boolean,
    live: LiveSessionsState,
    folders: List<ClaudeFolder>,
    profileId: String? = null,
    /** What may count as seen now ([ClaudeAlertEffects]); null: nothing. */
    toMark: List<LiveSession>? = null,
    /** Opens a build that needs you. */
    onRun: (String) -> Unit = {},
) {
    // Always first and empty: a lazy list holds on to its first visible item, so without this an alert arriving above
    // that item would land off screen on a deck that is at its top.
    item(key = "deck/top") {}
    if (apiKeyPresent) item(key = "deck/api-key-warning") { ApiKeyBanner() }
    if (live.supported) item(key = "deck/needs-you") {
        NeedsYouPanel(live, folders, onRun)
        // Marked from inside the panel's item: a lazy list only composes it while it is on screen.
        if (profileId != null && toMark != null) {
            val context = LocalContext.current
            LaunchedEffect(profileId, live.generation) {
                NeedsYouNotifier(context.applicationContext).seen(profileId, toMark)
            }
        }
    }
}

/**
 * Keeps the background poll scheduled, and returns the waits the deck may count as seen
 * ([SessionAlerts.seenOnDeck]): only a list read after this deck opened, while the app is in the foreground.
 */
@Composable
fun ClaudeAlertEffects(profile: ServerProfile, live: LiveSessionsState, current: () -> LiveSessionsState): List<LiveSession>? {
    val context = LocalContext.current
    LaunchedEffect(live.supported) {
        if (live.supported) NeedsYouWorker.schedule(context)
    }
    val openedAt = remember(profile.id) { current().generation }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    return SessionAlerts.seenOnDeck(live, openedAt, lifecycle.isAtLeast(Lifecycle.State.STARTED))
}

@Composable
private fun ApiKeyBanner() {
    val c = Blueprint.colors
    val shape = RoundedCornerShape(4.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .background(c.warnBg, shape)
            .border(BorderStroke(1.dp, c.warn), shape)
            .padding(16.dp)
            .testTag("claude-api-key-warning"),
    ) {
        Text("⚠ API KEY ON THIS PC", color = c.warnText, fontFamily = BlueprintFonts.mono, fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp)
        Text(
            "ANTHROPIC_API_KEY or ANTHROPIC_AUTH_TOKEN is set in the agent's environment. Claude started with it would " +
                "bill that API key instead of your Claude login. The agent starts Claude without it; remove it from the " +
                "PC's shell profile so a claude started in a terminal doesn't use it either.",
            color = c.text, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp),
        )
    }
}

@Composable
private fun NeedsYouPanel(live: LiveSessionsState, folders: List<ClaudeFolder>, onRun: (String) -> Unit) {
    val sessions = live.needsYou
    val c = Blueprint.colors
    val shape = RoundedCornerShape(4.dp)
    val uri = LocalUriHandler.current
    val now = System.currentTimeMillis() / 1000
    Column(
        Modifier
            .fillMaxWidth()
            .background(c.card, shape)
            .border(BorderStroke(1.dp, if (sessions.isEmpty()) c.line else c.warn), shape)
            .padding(16.dp)
            .testTag("needs-you"),
    ) {
        Text(
            if (sessions.isEmpty()) "NEEDS YOU" else "NEEDS YOU [${sessions.size}]",
            color = if (sessions.isEmpty()) c.muted else c.warnText, fontFamily = BlueprintFonts.mono, fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 2.sp,
        )
        if (!live.known) {
            Text("Couldn't check the sessions on this PC yet.", color = c.muted, fontSize = 13.sp,
                modifier = Modifier.padding(top = 4.dp).testTag("needs-you-unknown"))
        } else if (sessions.isEmpty()) {
            Text("No session is waiting for you.", color = c.muted, fontSize = 13.sp,
                modifier = Modifier.padding(top = 4.dp).testTag("needs-you-none"))
        }
        sessions.forEach { s ->
            val link = SessionAlerts.link(s, folders)
            Column(Modifier.fillMaxWidth().padding(top = 12.dp).testTag("needs-you-${s.sessionId}")) {
                Text(s.name, color = c.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text(
                    "${(s.reason?.label ?: "Waiting").uppercase()}" + (s.question?.let { " · $it" } ?: ""),
                    color = c.warnText, fontFamily = BlueprintFonts.mono, fontSize = 12.sp, maxLines = 3,
                    modifier = Modifier.padding(top = 2.dp),
                )
                Text(
                    listOfNotNull(s.folder, SessionAlerts.waited(s, now)).joinToString(" · "),
                    color = c.muted, fontFamily = BlueprintFonts.mono, fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp),
                )
                if (s.run != null) {
                    Button(onClick = { onRun(s.run) }, modifier = Modifier.padding(top = 6.dp).testTag("needs-you-run-${s.run}")) {
                        Text("Open build")
                    }
                } else if (link != null) {
                    // The answer is given in the Claude app; this app never types into the session.
                    Button(
                        onClick = { uri.openUri(link) },
                        colors = ButtonDefaults.buttonColors(containerColor = c.okBg, contentColor = c.okText),
                        modifier = Modifier.padding(top = 6.dp).testTag("needs-you-open-${s.sessionId}"),
                    ) { Text("ANSWER IN CLAUDE ↗", fontFamily = BlueprintFonts.mono, fontSize = 12.sp) }
                } else {
                    Text("Not on Remote Control: answer it on the PC.", color = c.muted, fontSize = 12.sp,
                        modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
        AlertsOffRow()
    }
}

/** Android 13+: alerts need the notification permission; offered here rather than as a surprise dialog. */
@Composable
private fun AlertsOffRow() {
    if (Build.VERSION.SDK_INT < 33) return
    val context = LocalContext.current
    val notifier = remember { NeedsYouNotifier(context.applicationContext) }
    var allowed by remember { mutableStateOf(notifier.allowed()) }
    var refused by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        allowed = granted
        refused = !granted
    }
    if (allowed) return
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
    ) {
        Text("Alerts are off on this phone.", color = Blueprint.colors.muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = {
            if (refused) {
                // Android won't ask again after a refusal: the app's notification settings are the way back.
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                }
            } else {
                runCatching { ask.launch(Manifest.permission.POST_NOTIFICATIONS) }
            }
        }, modifier = Modifier.testTag("needs-you-enable-alerts")) { Text("Turn on") }
    }
}
