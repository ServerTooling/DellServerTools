package com.lilayam.dellservertools.desktop.share

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The "Send to > Claude memory" entry in Explorer's right-click menu: a shortcut in the user's own SendTo folder
 * (no admin rights) that starts the app with `--remember`. Created through Windows' own WScript.Shell, so no shortcut
 * library is needed. Only on Windows, only from an installed copy (a launcher .exe), and only when missing or made for
 * another launcher: the MSI's launcher was renamed from DellServerTools.exe to Benchyard.exe (and its folder moved), so
 * a shortcut made by an earlier version would point at a file that the upgrade removed.
 */
object SendToShortcut {
    const val NAME = "Claude memory (Benchyard).lnk"

    /** The shortcut's name before the app was renamed; deleted when the new one is made. */
    const val LEGACY_NAME = "Claude memory (Dell Server Tools).lnk"

    fun folder(env: Map<String, String> = System.getenv()): File? =
        env["APPDATA"]?.takeIf { it.isNotBlank() }?.let { File(it, "Microsoft\\Windows\\SendTo") }

    /** The installed launcher, or null when running from Gradle or a plain JVM. */
    fun launcher(): String? = ProcessHandle.current().info().command().orElse(null)
        ?.takeIf { it.endsWith(".exe", ignoreCase = true) && !File(it).name.equals("java.exe", ignoreCase = true) &&
            !File(it).name.equals("javaw.exe", ignoreCase = true) }

    /** The PowerShell that makes the shortcut; quotes in paths are doubled for PowerShell's single-quoted strings. */
    fun script(link: File, target: String): String {
        fun q(s: String) = "'" + s.replace("'", "''") + "'"
        return "\$s = (New-Object -ComObject WScript.Shell).CreateShortcut(${q(link.path)}); " +
            "\$s.TargetPath = ${q(target)}; \$s.Arguments = '--remember'; " +
            "\$s.Description = 'Save the text of the selected files as a Claude memory'; \$s.Save()"
    }

    /**
     * Remembers which launcher the shortcut was made for. It lives in the app's data folder, not in SendTo: every
     * file there shows up in the Send to menu.
     */
    const val MARKER = "sendto-target.txt"

    fun ensure(dataDir: File) {
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) return
        val target = launcher() ?: return
        val dir = folder() ?: return
        ensure(dir, target, File(dataDir, MARKER)) { link ->
            val p = ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script(link, target))
                .redirectErrorStream(true).start()
            p.inputStream.readAllBytes()
            p.waitFor(20, TimeUnit.SECONDS)
        }
    }

    /**
     * Makes the shortcut in [dir] with [create] when missing or when [marker] says it was made for another launcher
     * than [target] (or doesn't say: shortcuts from before the marker), and removes the one of the earlier name, so an
     * updated install ends up with one entry, not two, pointing at the launcher that exists now.
     */
    fun ensure(dir: File, target: String, marker: File, create: (File) -> Unit) {
        runCatching { File(dir, LEGACY_NAME).delete() }
        val link = File(dir, NAME)
        val madeFor = runCatching { marker.readText().trim() }.getOrNull()
        if (link.isFile && madeFor.equals(target, ignoreCase = true)) return
        runCatching {
            create(link)
            if (link.isFile) {
                marker.parentFile?.mkdirs()
                marker.writeText(target)
            }
        }.onFailure { com.lilayam.dellservertools.core.logs.AppLog.warn("share", "Couldn't add the Send to shortcut", it) }
    }
}
