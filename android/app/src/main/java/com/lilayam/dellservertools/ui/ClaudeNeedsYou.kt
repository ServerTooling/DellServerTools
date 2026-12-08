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

/** Android 13+: alerts need the notification permission; offered here rather than as a surprise dialog. */
@Composable
internal fun AlertsOffRow() {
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
