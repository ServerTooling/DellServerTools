package com.lilayam.dellservertools.desktop.linux

import com.lilayam.dellservertools.core.logs.AppLog
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/**
 * The per-user Linux install (no root): every version unpacked under `~/.local/share/dellservertools/app/<version>`,
 * `current` a symlink to the one in use (an update switches it, see [com.lilayam.dellservertools.desktop.update.LinuxUpdate]),
 * and the desktop's entries pointing at `current/bin/DellServerTools`, so they never change with a version. The
 * release's `install.sh` makes the first copy; the app keeps the entries in place from then on ([ensureIntegration]).
 */
object LinuxInstall {
    const val LAUNCHER = "bin/DellServerTools"
    const val DESKTOP_FILE = "dellservertools.desktop"
    const val NAUTILUS_SCRIPT = "Claude memory (Dell Server Tools)"
    const val THUNAR_SENDTO = "dellservertools-memory.desktop"

    val isLinux: Boolean get() = System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true)

    /** `$XDG_DATA_HOME`, else `~/.local/share`. */
    fun dataHome(env: Map<String, String> = System.getenv(), home: String = System.getProperty("user.home")): File =
        File(env["XDG_DATA_HOME"]?.takeIf { it.isNotBlank() } ?: File(home, ".local/share").path)

    fun root(dataHome: File = dataHome()): File = File(dataHome, "dellservertools")

    fun launcher(root: File = root()): File = File(root, "current/$LAUNCHER")

    /**
     * The stable launcher (`current/bin/DellServerTools`) when this process is an installed copy, i.e. its launcher
     * sits under `<root>/app`; null when run from Gradle, a plain JVM, the tests, or not on Linux.
     */
    fun installedLauncher(
        command: String? = ProcessHandle.current().info().command().orElse(null),
        root: File = root(),
        linux: Boolean = isLinux,
    ): String? {
        if (!linux || command == null) return null
        val apps = File(root, "app").canonicalPath + File.separator
        return if (File(command).canonicalPath.startsWith(apps)) launcher(root).path else null
    }

    /** A value for a desktop entry's Exec key: quoted per the Desktop Entry spec, then escaped as a string. */
    fun execArg(s: String): String {
        val quoted = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("`", "\\`").replace("$", "\\$") + "\""
        return quoted.replace("\\", "\\\\").replace("%", "%%")
    }

    private fun icon(root: File): String? = File(root, "current/lib/DellServerTools.png").takeIf { it.isFile }?.path

    /** The app menu entry. */
    fun desktopEntry(launcher: String, icon: String?): String = buildString {
        append("[Desktop Entry]\n")
        append("Type=Application\n")
        append("Name=Dell Server Tools\n")
        append("Comment=Manage a Dell iDRAC6, Proxmox VE and Claude on your Linux PCs\n")
        append("Exec=${execArg(launcher)}\n")
        icon?.let { append("Icon=$it\n") }
        append("Terminal=false\n")
        append("Categories=Network;System;\n")
    }

    /** Thunar's (XFCE) Send To entry: the selected files' text as a Claude memory, like Windows' Send to. */
    fun thunarSendTo(launcher: String, icon: String?): String = buildString {
        append("[Desktop Entry]\n")
        append("Type=Application\n")
        append("Version=1.0\n")
        append("Name=Claude memory (Dell Server Tools)\n")
        append("Exec=${execArg(launcher)} --remember %F\n")
        icon?.let { append("Icon=$it\n") }
    }

    /** Nautilus' (GNOME Files) Scripts entry for the same; Nautilus passes the selected files as arguments. */
    fun nautilusScript(launcher: String): String =
        "#!/bin/sh\n# Saves the text of the selected files as a Claude memory (Dell Server Tools).\n" +
            "exec '${launcher.replace("'", "'\\''")}' --remember \"$@\"\n"

    /**
     * Puts the menu entry and the two Send to entries in place (and fixes them if they changed), for an installed copy
     * only. Only files of the app's own names are written.
     */
    fun ensureIntegration(launcher: String? = installedLauncher(), dataHome: File = dataHome(), root: File = root(dataHome)) {
        launcher ?: return
        val icon = icon(root)
        runCatching {
            write(File(dataHome, "applications/$DESKTOP_FILE"), desktopEntry(launcher, icon))
            write(File(dataHome, "Thunar/sendto/$THUNAR_SENDTO"), thunarSendTo(launcher, icon))
            write(File(dataHome, "nautilus/scripts/$NAUTILUS_SCRIPT"), nautilusScript(launcher), executable = true)
        }.onFailure { AppLog.warn("install", "Couldn't add the menu and Send to entries", it) }
    }

    private fun write(file: File, text: String, executable: Boolean = false) {
        if (!(file.isFile && file.readText() == text)) {
            file.parentFile.mkdirs()
            file.writeText(text)
        }
        if (executable) Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
    }
}
