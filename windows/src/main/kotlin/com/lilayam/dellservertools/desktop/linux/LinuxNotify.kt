package com.lilayam.dellservertools.desktop.linux

import com.lilayam.dellservertools.core.logs.AppLog
import java.util.concurrent.TimeUnit

/**
 * Desktop notifications on Linux through `notify-send` (libnotify, on every Ubuntu desktop): GNOME shows no AWT tray
 * notifications. Each one has an "Open" button that does what a click on a Windows tray notification does.
 */
class LinuxNotify(
    private val onOpen: () -> Unit,
    private val run: (List<String>) -> String? = ::exec,
) {
    enum class Urgency(val value: String) { LOW("low"), NORMAL("normal"), CRITICAL("critical") }

    /** Shows the notification and waits for it in the background; a click on "Open" calls [onOpen]. */
    fun show(title: String, text: String, urgency: Urgency = Urgency.NORMAL) {
        Thread({
            val answer = runCatching { run(command(title, text, urgency)) }
                .onFailure { AppLog.warn("notify", "notify-send failed", it) }.getOrNull()
            if (answer?.trim() == OPEN) onOpen()
        }, "linux-notify").apply { isDaemon = true }.start()
    }

    companion object {
        const val OPEN = "open"

        fun command(title: String, text: String, urgency: Urgency) = listOf("notify-send", "--app-name=Dell Server Tools",
            "--urgency=${urgency.value}", "--action=$OPEN=Open", "--wait", "--", title, text)

        /** The action notify-send printed, or null when the notification closed without one (or timed out). */
        private fun exec(cmd: List<String>): String? {
            val p = ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            if (!p.waitFor(1, TimeUnit.HOURS)) { p.destroy(); return null }
            return p.inputStream.readAllBytes().toString(Charsets.UTF_8)
        }
    }
}
