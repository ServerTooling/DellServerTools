package com.lilayam.dellservertools

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.lilayam.dellservertools.alerts.NeedsYouNotifier
import com.lilayam.dellservertools.ui.AppViewModels
import com.lilayam.dellservertools.ui.ClaudeChatViewModel
import com.lilayam.dellservertools.ui.ClaudeHostViewModel
import com.lilayam.dellservertools.ui.DellServerToolsApp
import com.lilayam.dellservertools.ui.IdracScreenViewModel
import com.lilayam.dellservertools.ui.ProxmoxViewModel
import com.lilayam.dellservertools.ui.RunnersViewModel
import com.lilayam.dellservertools.ui.ServersViewModel
import com.lilayam.dellservertools.ui.TerminalViewModel
import com.lilayam.dellservertools.ui.UpdateViewModel

class MainActivity : ComponentActivity() {
    private val servers: ServersViewModel by viewModels()
    private val terminal: TerminalViewModel by viewModels()
    private val proxmox: ProxmoxViewModel by viewModels()
    private val idracScreen: IdracScreenViewModel by viewModels()
    private val update: UpdateViewModel by viewModels()
    private val runners: RunnersViewModel by viewModels()
    private val claude: ClaudeHostViewModel by viewModels()
    private val chat: ClaudeChatViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleIntent(intent)
        setContent {
            DellServerToolsApp(AppViewModels(servers, terminal, proxmox, idracScreen, update, runners, claude, chat), onExit = ::finish)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** A viewer.jnlp opened with / shared to the app creates an iDRAC6 server entry. */
    private fun handleIntent(intent: Intent?) {
        // A Claude alert without a Remote Control link: that PC's Control Deck, or the session it is about.
        intent?.getStringExtra(NeedsYouNotifier.EXTRA_PROFILE)?.let { id ->
            // The deck remembers its page between visits: an alert lands on Now, where what happened is.
            claude.nav.select(com.lilayam.dellservertools.core.claude.DeckPage.NOW)
            servers.openAlert(id, NeedsYouNotifier.refOf(intent))
            return
        }
        // A reminder notification: the reminders list.
        if (intent?.getBooleanExtra(com.lilayam.dellservertools.reminders.ReminderNotifier.EXTRA_OPEN, false) == true) {
            if (servers.state.value.screen != com.lilayam.dellservertools.ui.Screen.Reminders) servers.navigate(com.lilayam.dellservertools.ui.Screen.Reminders)
            return
        }
        when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data?.let(servers::importJnlp)
            Intent.ACTION_SEND -> {
                val stream: Uri? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                when {
                    stream != null -> servers.importJnlp(stream)
                    // Shared text that isn't a viewer.jnlp is something to remember.
                    !text.isNullOrBlank() && !text.contains("<jnlp", ignoreCase = true) ->
                        servers.shareToMemory(text, intent.getStringExtra(Intent.EXTRA_SUBJECT))
                    !text.isNullOrBlank() -> servers.importJnlpText(text)
                }
            }
        }
    }
}
