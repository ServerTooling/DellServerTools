package com.lilayam.dellservertools.desktop.update

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import org.json.JSONArray

/** A published desktop build: the release's package (the MSI, or the Linux `.tar.gz`) and its SHA-256 checksum asset. */
data class WindowsRelease(val version: List<Int>, val tag: String, val msiUrl: String, val sha256Url: String, val pageUrl: String) {
    /** The version as the tag spells it, so a date version keeps its zero-padded month (2027.01.5, not 2027.1.5). */
    val displayName: String
        get() = tag.substringAfterLast('v').takeIf { WindowsUpdate.parseVersion(it) == version } ?: version.joinToString(".")
}

/**
 * Self-update from this app's own GitHub releases (tag prefix `windows-v`). It lists releases and keeps only
 * those: `releases/latest` belongs to the Android app and is never read here. Each release carries
 * `Benchyard-<version>.msi` and `Benchyard-<version>.msi.sha256` (also published as `DellServerTools-<version>.msi`
 * and its `.sha256` for apps from before the rename, which only look for those names); the download is checked against
 * the checksum before msiexec sees it (the checksum guards against a corrupted or truncated download over the
 * HTTPS the release is served from; Authenticode signing of the MSI is a follow-up needing a certificate).
 *
 * Every network call blocks; run it off the main thread.
 */
object WindowsUpdate {
    const val TAG_PREFIX = "windows-v"
    const val RELEASES_URL = "https://api.github.com/repos/ServerTooling/DellServerTools/releases?per_page=50"

    /** Package names in order of preference: the product name, then the one releases had before the rename. */
    private val msiNames = listOf(
        Regex("""^Benchyard-(\d+(?:\.\d+){1,3})\.msi$"""),
        Regex("""^DellServerTools-(\d+(?:\.\d+){1,3})\.msi$"""),
    )

    fun parseVersion(text: String): List<Int>? = text.split('.').map { it.toIntOrNull() ?: return null }.takeIf { it.isNotEmpty() }

    /** True when [a] is newer than [b] (missing trailing parts count as 0). */
    fun isNewer(a: List<Int>, b: List<Int>): Boolean {
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /**
     * The newest non-draft, non-prerelease release tagged [prefix] that has a package matching one of [packages] and
     * that package's own checksum asset (`<package name>.sha256`), or null. [packages] are in order of preference: a
     * release published under two names (the rename) is read through the first whose package and checksum are both
     * there, so a checksum is never paired with a package of the other name. The defaults are the Windows stream;
     * [LinuxUpdate] passes its own.
     */
    fun parseNewest(
        json: String,
        prefix: String = TAG_PREFIX,
        packages: List<Regex> = msiNames,
    ): WindowsRelease? {
        val releases = JSONArray(json)
        var best: WindowsRelease? = null
        for (i in 0 until releases.length()) {
            val r = releases.getJSONObject(i)
            val tag = r.optString("tag_name")
            if (!tag.startsWith(prefix) || r.optBoolean("draft") || r.optBoolean("prerelease")) continue
            val version = parseVersion(tag.removePrefix(prefix)) ?: continue
            val assets = r.optJSONArray("assets") ?: continue
            val urls = (0 until assets.length()).map { assets.getJSONObject(it) }
                .associate { it.optString("name") to it.optString("browser_download_url") }
            val pkg = packages.firstNotNullOfOrNull { re ->
                urls.keys.firstOrNull { re.matches(it) && "$it.sha256" in urls }
            } ?: continue
            if (best == null || isNewer(version, best.version)) {
                best = WindowsRelease(version, tag, urls.getValue(pkg), urls.getValue("$pkg.sha256"), r.optString("html_url"))
            }
        }
        return best
    }

    /** The newest release ([parse] picks the stream, Windows by default) if it is newer than [installed], else null. */
    fun checkForUpdate(
        installed: String,
        url: String = RELEASES_URL,
        parse: (String) -> WindowsRelease? = { parseNewest(it) },
    ): WindowsRelease? {
        val current = parseVersion(installed) ?: return null
        val conn = open(url)
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        val body = try {
            if (conn.responseCode != 200) throw IOException("GitHub answered HTTP ${conn.responseCode}")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
        return parse(body)?.takeIf { isNewer(it.version, current) }
    }

    /** Downloads the package to [dest] and verifies its SHA-256; deletes it and throws when it does not match. */
    fun download(release: WindowsRelease, dest: File, onProgress: (Float) -> Unit = {}) {
        val expected = fetchText(release.sha256Url).trim().substringBefore(' ').lowercase()
        if (!Regex("[0-9a-f]{64}").matches(expected)) throw IOException("The checksum file is not a SHA-256")
        val conn = open(release.msiUrl)
        val partial = File(dest.path + ".part")
        try {
            if (conn.responseCode != 200) throw IOException("Download failed: HTTP ${conn.responseCode}")
            val total = conn.contentLengthLong
            dest.parentFile?.mkdirs()
            val digest = MessageDigest.getInstance("SHA-256")
            conn.inputStream.use { input ->
                partial.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        done += n
                        onProgress(if (total > 0) done.toFloat() / total else -1f)
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != expected) throw IOException("The download does not match its checksum")
            dest.delete()
            if (!partial.renameTo(dest)) throw IOException("Could not save the update")
        } finally {
            conn.disconnect()
            partial.delete()
        }
    }

    /** Where the quiet installer writes "<version> <msiexec exit code>" for the next start to report. */
    const val RESULT_FILE = "last-install.txt"

    /**
     * The PowerShell that installs [msi] once the app (process [pid]) has exited: msiexec with no UI (`/qn`; the MSI
     * is per user, so no admin prompt), a verbose log next to the MSI, the exit code into [RESULT_FILE], then [appExe]
     * (the old copy if the install failed, so the user is never left without the app). Paths are single-quoted for
     * PowerShell and double-quoted for msiexec, since the temp folder can contain spaces.
     */
    fun installScript(msi: File, version: String, pid: Long, appExe: String?): String {
        fun q(s: String) = "'" + s.replace("'", "''") + "'"
        val dir = msi.absoluteFile.parentFile
        val log = File(dir, "install-$version.log").path
        val result = File(dir, RESULT_FILE).path
        return buildString {
            append("\$ErrorActionPreference = 'Continue'\n")
            append("Wait-Process -Id $pid -Timeout 120 -ErrorAction SilentlyContinue\n")
            append("\$msiArgs = '/i \"' + ${q(msi.absolutePath)} + '\" /qn /norestart /l*v \"' + ${q(log)} + '\"'\n")
            append("try { \$p = Start-Process -FilePath 'msiexec.exe' -ArgumentList \$msiArgs -Wait -PassThru; \$code = \$p.ExitCode }")
            append(" catch { \$code = 'error' }\n")
            append("Set-Content -LiteralPath ${q(result)} -Value (${q(version)} + ' ' + \$code) -Encoding ASCII\n")
            if (!appExe.isNullOrBlank()) append("Start-Process -FilePath ${q(appExe)}\n")
        }
    }

    /** The command line for [installScript] (encoded, so no quoting reaches cmd). */
    fun installCommand(script: String): List<String> = listOf(
        "powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
        "-EncodedCommand", java.util.Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE)),
    )

    /** Starts the quiet install of [msi]; the caller exits right after. The version is read from the file name. */
    fun launchInstaller(
        msi: File,
        pid: Long = ProcessHandle.current().pid(),
        // Set by the jpackage launcher of the installed app; absent when run from Gradle (then nothing restarts).
        appExe: String? = System.getProperty("jpackage.app-path"),
        start: (List<String>) -> Unit = { ProcessBuilder(it).start() },
    ) {
        val version = msi.name.removePrefix("Benchyard-").removePrefix("DellServerTools-").removeSuffix(".msi")
        start(installCommand(installScript(msi, version, pid, appExe)))
    }

    private fun fetchText(url: String): String {
        val conn = open(url)
        try {
            if (conn.responseCode != 200) throw IOException("Download failed: HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 30_000
        setRequestProperty("User-Agent", "Benchyard")
    }
}
