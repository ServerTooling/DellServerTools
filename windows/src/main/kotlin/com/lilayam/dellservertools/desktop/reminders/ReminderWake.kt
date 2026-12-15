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
        return wrap("\$a = New-ScheduledTaskAction -Execute ${q(launcher)} -Argument '$WAKE_ARG'; " +
            // ParseExact with the invariant culture: the date means the same on every Windows language.
            "\$t = New-ScheduledTaskTrigger -Once -At ([datetime]::ParseExact('$local', 'yyyy-MM-ddTHH:mm:ss', " +
            "[Globalization.CultureInfo]::InvariantCulture)); " +
            "\$s = New-ScheduledTaskSettingsSet -StartWhenAvailable -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries; " +
            "Register-ScheduledTask -TaskName ${q(TASK)} -Description 'Shows a Dell Server Tools reminder' " +
            "-Action \$a -Trigger \$t -Settings \$s -Force | Out-Null")
    }

    // Only a task that exists is removed: Unregister-ScheduledTask on a missing one fails, and even with its error
    // silenced PowerShell then exits 1 with no output (what every start with no reminders logged).
    fun removeScript(): String =
        wrap("Get-ScheduledTask -TaskName ${q(TASK)} -ErrorAction SilentlyContinue | Unregister-ScheduledTask -Confirm:\$false")

    companion object {
        const val TASK = "Dell Server Tools reminder"
        const val WAKE_ARG = "--reminder-wake"

        private fun q(s: String) = "'" + s.replace("'", "''") + "'"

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
