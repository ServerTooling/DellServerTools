package com.lilayam.dellservertools.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType

sealed interface Screen {
    data object Profiles : Screen
    data class Edit(val profileId: String?, val prefill: ServerProfile? = null, val notice: String? = null) : Screen
    data class Terminal(val profileId: String) : Screen
    data class IdracPreview(val profileId: String) : Screen
    data class Proxmox(val profileId: String) : Screen
}

/** Navigation root. */
@Composable
fun App(
    services: Services,
    updates: com.lilayam.dellservertools.desktop.update.UpdateController? = null,
    onExit: () -> Unit = {},
) {
    var screen by remember { mutableStateOf<Screen>(Screen.Profiles) }
    val back = { screen = Screen.Profiles }
    MaterialTheme {
        Surface {
            when (val s = screen) {
                Screen.Profiles -> ProfilesScreen(
                    services,
                    onAdd = { screen = Screen.Edit(null) },
                    onEdit = { screen = Screen.Edit(it) },
                    onOpen = { p ->
                        screen = when (p.type) {
                            ServerType.PROXMOX -> Screen.Proxmox(p.id)
                            else -> Screen.Terminal(p.id)
                        }
                    },
                    onPreview = { screen = Screen.IdracPreview(it) },
                    onImport = { screen = Screen.Edit(it.profile.id.takeIf { _ -> it.existing }, it.profile.takeIf { _ -> !it.existing }, it.message) },
                    updates = updates,
                    onExit = onExit,
                )
                is Screen.Edit -> ProfileEditScreen(services, s.profileId, onDone = back, prefill = s.prefill, notice = s.notice)
                is Screen.Terminal -> services.profile(s.profileId)?.let { TerminalScreen(services, it, back) } ?: back()
                is Screen.IdracPreview -> services.profile(s.profileId)?.let { IdracPreviewScreen(services, it, back) } ?: back()
                is Screen.Proxmox -> services.profile(s.profileId)?.let { ProxmoxScreen(services, it, back) { screen = Screen.Terminal(it.id) } } ?: back()
            }
        }
    }
}
