package com.lilayam.dellservertools.desktop.reminders

import com.lilayam.dellservertools.core.logs.AppLog
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Starts the app when the next reminder comes due while it is closed: Windows' stand-in for Android's alarms. One
 * Task Scheduler task for the user (no admin rights), always moved to the next pending reminder, removed when none
 * is left. "Run as soon as possible after a missed start" covers a computer that was asleep.
 */
fun interface ReminderWake {
    /** Wake the app at [atMillis]; null removes the wake-up. */
    fun set(atMillis: Long?)
}

class TaskSchedulerWake(
    private val launcher: String,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val run: (String) -> Unit = ::powershell,
) : ReminderWake {
    override fun set(atMillis: Long?) = runCatching { run(if (atMillis == null) removeScript() else scheduleScript(atMillis)) }
        .onFailure { AppLog.warn("reminders", "Couldn't update the Task Scheduler wake-up", it) }.let { }

    fun scheduleScript(atMillis: Long): String {
        val local = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").format(Instant.ofEpochMilli(atMillis).atZone(zone()))
        return wrap(removeTask(LEGACY_TASK) + "; " + "\$a = New-ScheduledTaskAction -Execute ${q(launcher)} -Argument '$WAKE_ARG'; " +
            // ParseExact with the invariant culture: the date means the same on every Windows language.
            "\$t = New-ScheduledTaskTrigger -Once -At ([datetime]::ParseExact('$local', 'yyyy-MM-ddTHH:mm:ss', " +
            "[Globalization.CultureInfo]::InvariantCulture)); " +
            "\$s = New-ScheduledTaskSettingsSet -StartWhenAvailable -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries; " +
            "Register-ScheduledTask -TaskName ${q(TASK)} -Description 'Shows a Benchyard reminder' " +
            "-Action \$a -Trigger \$t -Settings \$s -Force | Out-Null")
    }

    // Only a task that exists is removed: Unregister-ScheduledTask on a missing one fails, and even with its error
    // silenced PowerShell then exits 1 with no output (what every start with no reminders logged).
    // The task of the app's earlier name is removed with it, so a renamed app never leaves a stale entry behind.
    fun removeScript(): String = wrap(removeTask(TASK) + "; " + removeTask(LEGACY_TASK))

    companion object {
        const val TASK = "Benchyard reminder"

        /** The task's name before the app was renamed; removed whenever the task is updated. */
        const val LEGACY_TASK = "Dell Server Tools reminder"
        const val WAKE_ARG = "--reminder-wake"

        private fun q(s: String) = "'" + s.replace("'", "''") + "'"

        private fun removeTask(name: String) =
            "Get-ScheduledTask -TaskName ${q(name)} -ErrorAction SilentlyContinue | Unregister-ScheduledTask -Confirm:\$false"

        /**
         * The exit code says how [body] went, not how its last command did, and a failure prints its reason (powershell
         * -Command exits 1 whenever the last command set `$?` false, even for an error it was told to ignore).
         */
        internal fun wrap(body: String) = "\$ErrorActionPreference = 'Stop'; try { $body; exit 0 } " +
            "catch { [Console]::Error.WriteLine(\$_.Exception.Message); exit 1 }"

        internal fun failure(exit: Int, out: String) = "PowerShell exited with $exit: ${out.trim().take(500).ifEmpty { "(no output)" }}"

        private fun powershell(script: String) {
            val p = ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script).redirectErrorStream(true).start()
            val out = p.inputStream.readAllBytes().toString(Charsets.UTF_8)
            if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroy(); error("PowerShell timed out") }
            if (p.exitValue() != 0) error(failure(p.exitValue(), out))
        }

        /** The wake-up for an installed copy on Windows; none in development or tests (nothing to start). */
        fun forThisComputer(): ReminderWake? {
            if (!System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) return null
            val exe = com.lilayam.dellservertools.desktop.share.SendToShortcut.launcher() ?: return null
            return TaskSchedulerWake(exe)
        }
    }
}

/**
 * Linux's wake-up: one systemd user timer (no root), replaced by the next pending reminder and stopped when none is
 * left. `Persistent=true` starts it after a computer that was off or asleep comes back.
 *
 * A timer starts the app inside its service, so the app that a reminder woke runs in that service's cgroup. Stopping
 * the service would kill it, and its unit name stays taken while it runs. So each wake-up gets its own unit name (the
 * time it fires) and only timers are ever stopped.
 */
class SystemdWake(
    private val launcher: String,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val run: (List<String>) -> Int = ::exec,
) : ReminderWake {
    override fun set(atMillis: Long?) = runCatching {
        run(stopCommand()) // fails harmlessly when no timer is set
        if (atMillis != null) run(scheduleCommand(atMillis)).let { if (it != 0) error("systemd-run exited with $it") }
    }.onFailure { AppLog.warn("reminders", "Couldn't update the systemd wake-up", it) }.let { }

    /** Stops every pending wake-up timer of the app (never a service: that may be the running app). */
    fun stopCommand() = listOf("systemctl", "--user", "stop", "$UNIT-*.timer")

    fun scheduleCommand(atMillis: Long): List<String> {
        val local = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").format(Instant.ofEpochMilli(atMillis).atZone(zone()))
        return listOf("systemd-run", "--user", "--unit=$UNIT-${atMillis / 1000}", "--collect", "--on-calendar=$local",
            "--timer-property=Persistent=true", "--description=Shows a Benchyard reminder",
            launcher, TaskSchedulerWake.WAKE_ARG)
    }

    companion object {
        const val UNIT = "benchyard-reminder"

        private fun exec(cmd: List<String>): Int {
            val p = ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroy(); error("${cmd[0]} timed out") }
            return p.exitValue()
        }

        /** The wake-up for an installed copy on Linux; none in development or tests. */
        fun forThisComputer(): ReminderWake? =
            com.lilayam.dellservertools.desktop.linux.LinuxInstall.installedLauncher()?.let { SystemdWake(it) }
    }
}
