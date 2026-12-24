package com.lilayam.dellservertools.desktop.update

import com.lilayam.dellservertools.desktop.linux.LinuxInstall
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/**
 * Self-update of the per-user Linux install ([LinuxInstall]) from this app's `linux-v*` releases, each carrying
 * `DellServerTools-linux-<version>.tar.gz` and its `.sha256`. Listing, download and checksum are [WindowsUpdate]'s; the
 * install needs no root and no helper: the verified tarball is unpacked next to the running version, `current` is
 * switched to it in one rename, and the app restarts from it once this process has exited. The version that was
 * running stays on disk (one step back by pointing `current` at it); older ones are removed.
 */
object LinuxUpdate {
    const val TAG_PREFIX = "linux-v"

    private val tarball = Regex("""^DellServerTools-linux-(\d+(?:\.\d+){1,3})\.tar\.gz$""")

    fun parseNewest(json: String): WindowsRelease? = WindowsUpdate.parseNewest(json, TAG_PREFIX, tarball, ".tar.gz.sha256")

    fun checkForUpdate(installed: String, url: String = WindowsUpdate.RELEASES_URL): WindowsRelease? =
        WindowsUpdate.checkForUpdate(installed, url) { parseNewest(it) }

    fun fileName(release: WindowsRelease) = "DellServerTools-linux-${release.displayName}.tar.gz"

    /**
     * Installs the downloaded, verified [file]: unpacks it into `<root>/app/<version>`, points `current` at it, writes
     * "<version> 0" to [WindowsUpdate.RESULT_FILE] next to [file] for the next start to report, and starts the
     * restart (waits for process [pid], then runs the new launcher). The caller exits right after.
     */
    fun install(
        file: File,
        root: File = LinuxInstall.root(),
        pid: Long = ProcessHandle.current().pid(),
        installed: Boolean = LinuxInstall.installedLauncher(root = root) != null,
        untar: (File, File) -> Unit = ::untar,
        start: (List<String>) -> Unit = { ProcessBuilder(it).start() },
    ) {
        if (!installed) throw IOException("Only an installed copy can update itself; run install.sh from the release")
        val version = tarball.matchEntire(file.name)?.groupValues?.get(1) ?: throw IOException("Not a Linux release: ${file.name}")
        val apps = File(root, "app").apply { mkdirs() }
        val staging = File(apps, ".unpack-$version")
        staging.deleteRecursively()
        staging.mkdirs()
        try {
            untar(file, staging)
            val top = staging.listFiles()?.singleOrNull { it.isDirectory } ?: throw IOException("The package has no app folder")
            if (!File(top, LinuxInstall.LAUNCHER).isFile) throw IOException("The package has no launcher")
            val target = File(apps, version)
            target.deleteRecursively()
            Files.move(top.toPath(), target.toPath())
        } finally {
            staging.deleteRecursively()
        }
        val current = File(root, "current").toPath()
        val running = runCatching { Files.readSymbolicLink(current).fileName.toString() }.getOrNull()
        val next = File(root, "current.new").toPath()
        Files.deleteIfExists(next)
        Files.createSymbolicLink(next, File("app", version).toPath())
        Files.move(next, current, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        apps.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") && it.name != version && it.name != running }
            ?.forEach { it.deleteRecursively() }
        File(file.absoluteFile.parentFile, WindowsUpdate.RESULT_FILE).writeText("$version 0\n")
        start(restartCommand(pid, LinuxInstall.launcher(root).path))
    }

    /** In its own session (so it outlives the app): wait for [pid] to exit, then start [launcher]. */
    fun restartCommand(pid: Long, launcher: String): List<String> = listOf(
        "setsid", "-f", "sh", "-c", "while kill -0 \"\$1\" 2>/dev/null; do sleep 0.2; done; exec \"\$2\"",
        "sh", pid.toString(), launcher,
    )

    private fun untar(file: File, dir: File) {
        val p = ProcessBuilder("tar", "-xzf", file.absolutePath, "-C", dir.absolutePath, "--no-same-owner")
            .redirectErrorStream(true).start()
        val out = p.inputStream.readAllBytes().toString(Charsets.UTF_8)
        if (!p.waitFor(5, TimeUnit.MINUTES)) { p.destroy(); throw IOException("Unpacking the update timed out") }
        if (p.exitValue() != 0) throw IOException("Unpacking the update failed: ${out.trim().take(300)}")
    }
}
