package com.lilayam.dellservertools.desktop

import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.desktop.storage.ProfileStore
import com.lilayam.dellservertools.desktop.storage.SecretKind
import com.lilayam.dellservertools.desktop.storage.SecretStore
import com.lilayam.dellservertools.desktop.storage.TrustStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The app's persistence in one place; the UI holds no business logic. */
class Services(
    private val profileStore: ProfileStore,
    val secrets: SecretStore,
    val trust: TrustStore,
    /** The app-data folder, for files that aren't settings (Claude chat histories and downloads); null in some tests. */
    val dataDir: java.io.File? = null,
) {
    private val _profiles = MutableStateFlow(profileStore.load())
    val profiles: StateFlow<List<ServerProfile>> = _profiles.asStateFlow()

    /** Which Proxmox hosts the runner-failure alerts watch (a file next to the profiles; memory only without a data folder). */
    val runnerWatch: com.lilayam.dellservertools.desktop.runners.RunnerWatchStore by lazy {
        com.lilayam.dellservertools.desktop.runners.RunnerWatchStore(
            dataDir?.let { com.lilayam.dellservertools.core.JsonFileStore(java.io.File(it, "runner-alerts.json")) })
    }

    /** The computer's reminders (a file in the data folder; memory only without one, as in tests). */
    val reminders: com.lilayam.dellservertools.desktop.reminders.ReminderController by lazy {
        com.lilayam.dellservertools.desktop.reminders.ReminderController(
            dataDir?.let { com.lilayam.dellservertools.core.JsonFileStore(java.io.File(it, "reminders.json")) }
                ?: com.lilayam.dellservertools.core.MemoryTextStore(),
            // Task Scheduler starts a closed app for a reminder (installed copies on Windows only).
            wake = if (dataDir != null) com.lilayam.dellservertools.desktop.reminders.TaskSchedulerWake.forThisComputer()
                ?: com.lilayam.dellservertools.desktop.reminders.SystemdWake.forThisComputer() else null)
    }

    /** The app's log for Grafana Loki: the spool file and the settings (token in [secrets]). */
    val logs: com.lilayam.dellservertools.desktop.logs.DesktopLogs by lazy {
        com.lilayam.dellservertools.desktop.logs.DesktopLogs(
            com.lilayam.dellservertools.desktop.logs.DesktopLogs.spoolFor(dataDir),
            com.lilayam.dellservertools.desktop.logs.LokiStore(dataDir?.let { java.io.File(it, "loki.json") }, secrets))
    }

    /** Text handed to the app to remember (Send to, the tray, the command line); memory-only without a data folder. */
    val share: com.lilayam.dellservertools.desktop.share.ShareInbox by lazy {
        com.lilayam.dellservertools.desktop.share.ShareInbox(dataDir ?: java.nio.file.Files.createTempDirectory("dst-share").toFile())
    }

    fun profile(id: String): ServerProfile? = _profiles.value.firstOrNull { it.id == id }

    /** Adds or replaces [profile]. The password (or Proxmox API token secret) is kept only when the profile remembers it. */
    fun save(profile: ServerProfile, secret: String?) {
        val list = _profiles.value
        _profiles.value = if (list.any { it.id == profile.id }) list.map { if (it.id == profile.id) profile else it } else list + profile
        profileStore.save(_profiles.value)
        val kind = secretKind(profile)
        if (profile.rememberPassword) {
            // A blank field on edit keeps the stored secret.
            if (!secret.isNullOrEmpty()) secrets.save(profile.id, kind, secret)
        } else {
            secrets.save(profile.id, kind, null)
        }
    }

    /** Moves a server into or out of the Servers screen's "Hidden" section; its secrets are not touched. */
    fun setHidden(id: String, hidden: Boolean) {
        _profiles.value = _profiles.value.map { if (it.id == id) it.copy(hidden = hidden) else it }
        profileStore.save(_profiles.value)
    }

    fun delete(id: String) {
        _profiles.value = _profiles.value.filterNot { it.id == id }
        profileStore.save(_profiles.value)
        secrets.deleteAll(id)
    }

    fun storedSecret(profile: ServerProfile): String? = secrets.load(profile.id, secretKind(profile))

    companion object {
        fun secretKind(profile: ServerProfile) = if (profile.usesApiToken) SecretKind.API_TOKEN else SecretKind.PASSWORD

        fun open(dir: java.io.File) = Services(
            ProfileStore(java.io.File(dir, "profiles.json")),
            SecretStore.forCurrentOs(dir),
            TrustStore(java.io.File(dir, "trust.json")),
            dir,
        )
    }
}
