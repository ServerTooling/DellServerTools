package com.lilayam.dellservertools.desktop.claude

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.voice.MicMode
import com.lilayam.dellservertools.core.voice.VoiceInput
import com.lilayam.dellservertools.core.voice.VoicePhase
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Speak mode (the Android SpeakPanel): Listening, Thinking, Speaking, Needs your OK. The mic button works like the
 * phone's: hold to talk, click to keep it open (hands-free). On a computer the space bar does the same (hold to
 * talk, tap for hands-free), and a click anywhere while Claude talks cuts in.
 */
@Composable
internal fun SpeakPanel(state: ClaudeChatUiState, folder: String, controller: ClaudeChatController) {
    val v = state.voice
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    // Plain holders, not state: key handling must not recompose the panel.
    val spaceJob = remember { arrayOfNulls<Job>(1) }
    val spaceHeld = remember { booleanArrayOf(false) }
    val panelFocused = remember { booleanArrayOf(false) }
    val word = when (v.phase) {
        VoicePhase.IDLE -> "Ready"
        VoicePhase.LISTENING -> "Listening"
        VoicePhase.THINKING -> "Thinking"
        VoicePhase.SPEAKING -> "Speaking"
        VoicePhase.NEEDS_OK -> "Needs your OK"
    }
    val tone = when (v.phase) {
        VoicePhase.LISTENING -> MaterialTheme.colorScheme.tertiary
        VoicePhase.SPEAKING -> MaterialTheme.colorScheme.primary
        VoicePhase.NEEDS_OK -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurface
    }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Column(
        Modifier
            .fillMaxSize()
            .focusRequester(focus)
            .onFocusChanged { panelFocused[0] = it.isFocused }
            .focusable()
            // Space bar = the mic button: held past a moment it is hold-to-talk, a tap keeps the mic open.
            .onKeyEvent { e ->
                // Only when the panel itself has focus: a space typed into the name field is just a space.
                if (e.key != Key.Spacebar || !panelFocused[0]) return@onKeyEvent false
                when (e.type) {
                    KeyEventType.KeyDown -> {
                        if (spaceJob[0] == null) {
                            spaceHeld[0] = false
                            spaceJob[0] = scope.launch { delay(HOLD_MS); spaceHeld[0] = true; controller.voiceInput(VoiceInput.MicPressed) }
                        }
                        true
                    }
                    KeyEventType.KeyUp -> {
                        spaceJob[0]?.cancel()
                        spaceJob[0] = null
                        controller.voiceInput(if (spaceHeld[0]) VoiceInput.MicReleased else VoiceInput.MicTapped)
                        true
                    }
                    else -> false
                }
            }
            // Click anywhere: cut Claude's voice short.
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                if (v.phase == VoicePhase.SPEAKING || v.phase == VoicePhase.NEEDS_OK) controller.voiceInput(VoiceInput.CutIn)
                runCatching { focus.requestFocus() }
            }
            .padding(24.dp)
            .testTag("speak-panel"),
    ) {
        Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().weight(1f)) {
            Text("$folder · ${state.host}", fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(24.dp))
            Text(word, color = tone, fontWeight = FontWeight.Bold, fontSize = 44.sp, modifier = Modifier.testTag("speak-state"))
            Spacer(Modifier.height(16.dp))
            when (v.phase) {
                VoicePhase.LISTENING -> {
                    Text(v.heard.ifBlank { "..." }, fontSize = 22.sp, modifier = Modifier.testTag("speak-heard"))
                    Text(if (v.mic == MicMode.OPEN) "Hands-free · pause to send" else "Release to send", fontSize = 13.sp,
                        modifier = Modifier.padding(top = 10.dp))
                }
                VoicePhase.THINKING -> {
                    Text("“${v.heard}”", fontSize = 18.sp, modifier = Modifier.testTag("speak-heard"))
                    if (v.activity.isNotBlank()) {
                        Text(v.activity, fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 10.dp).testTag("speak-activity"))
                    }
                    OutlinedButton(onClick = { controller.voiceInput(VoiceInput.StopWork) }, modifier = Modifier.padding(top = 16.dp).testTag("speak-stop-work")) {
                        Text("Stop Claude")
                    }
                }
                VoicePhase.SPEAKING -> {
                    Text(v.said, fontSize = 22.sp, modifier = Modifier.testTag("speak-said"))
                    Text("Click anywhere, the mic or press space to cut in · full answer saved to chat", fontSize = 13.sp,
                        modifier = Modifier.padding(top = 10.dp).testTag("speak-hint"))
                }
                VoicePhase.NEEDS_OK -> {
                    Text(v.said, fontSize = 20.sp, modifier = Modifier.testTag("speak-question"))
                    v.question?.let { q ->
                        Text(q.summary.substringAfter(": ", q.summary), fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                            modifier = Modifier.padding(top = 10.dp).fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surfaceVariant).padding(8.dp))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 16.dp)) {
                        Button(onClick = { controller.voiceInput(VoiceInput.Yes) }, modifier = Modifier.weight(1f).heightIn(min = 56.dp).testTag("speak-yes")) {
                            Text("Yes, allow", fontSize = 18.sp)
                        }
                        OutlinedButton(onClick = { controller.voiceInput(VoiceInput.No) }, modifier = Modifier.weight(1f).heightIn(min = 56.dp).testTag("speak-no")) {
                            Text("No", fontSize = 18.sp)
                        }
                    }
                }
                VoicePhase.IDLE -> {
                    if (v.said.isNotBlank()) Text("“${v.said}”", fontSize = 16.sp, modifier = Modifier.testTag("speak-said"))
                    Text("Hold the mic (or the space bar) to talk, or click it to keep it open.", fontSize = 13.sp,
                        modifier = Modifier.padding(top = 10.dp))
                }
            }
            v.error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp).testTag("speak-error")) }
            if (v.phase == VoicePhase.IDLE) {
                OutlinedTextField(
                    value = state.callName, onValueChange = controller::setCallName, singleLine = true,
                    label = { Text("What should Claude call you?") },
                    modifier = Modifier.fillMaxWidth().padding(top = 16.dp).testTag("speak-name"),
                )
            }
        }
        MicButton(v, onTap = { controller.voiceInput(VoiceInput.MicTapped) }, onPress = { controller.voiceInput(VoiceInput.MicPressed) },
            onRelease = { controller.voiceInput(VoiceInput.MicReleased) })
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = controller::stopSpeaking, modifier = Modifier.testTag("speak-keyboard")) { Text("Type instead") }
            if (v.phase == VoicePhase.SPEAKING) {
                TextButton(onClick = { controller.voiceInput(VoiceInput.CutIn) }, modifier = Modifier.testTag("speak-cut-in")) { Text("Cut in") }
            }
        }
    }
}

/** Click: keep the mic open (hands-free). Hold: talk while held, send on release. */
@Composable
private fun MicButton(v: com.lilayam.dellservertools.core.voice.VoiceState, onTap: () -> Unit, onPress: () -> Unit, onRelease: () -> Unit) {
    val scope = rememberCoroutineScope()
    val live = v.phase == VoicePhase.LISTENING
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .size(104.dp)
                .background(if (live) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary, CircleShape)
                .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
                // Its own node with a click action: screen readers and keyboard users can open the mic without a gesture.
                .semantics(mergeDescendants = true) {
                    contentDescription = if (live) "Mic open" else "Mic"
                    role = Role.Button
                    onClick(label = if (live) "Close the mic" else "Open the mic") { onTap(); true }
                }
                .pointerInput(Unit) {
                    detectTapGestures(onPress = {
                        var held = false
                        val job = scope.launch { delay(HOLD_MS); held = true; onPress() }
                        tryAwaitRelease()
                        job.cancel()
                        if (held) onRelease() else onTap()
                    })
                }
                .testTag("speak-mic"),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Mic, if (live) "Mic open" else "Mic", tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(44.dp))
            if (live && v.mic == MicMode.OPEN) {
                Icon(Icons.Filled.Lock, "Hands-free", tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp).size(18.dp))
            }
        }
    }
    Text(
        when {
            live && v.mic == MicMode.OPEN -> "Mic open · click to close"
            live -> "Listening while held"
            else -> "Hold to talk · click for hands-free"
        },
        fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("speak-mic-hint"),
    )
}

private const val HOLD_MS = 350L
