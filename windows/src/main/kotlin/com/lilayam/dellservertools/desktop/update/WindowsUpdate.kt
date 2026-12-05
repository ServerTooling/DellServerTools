package com.lilayam.dellservertools.desktop.update

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import org.json.JSONArray

/** A published Windows build: the release's MSI and its SHA-256 checksum asset. */
data class WindowsRelease(val version: List<Int>, val tag: String, val msiUrl: String, val sha256Url: String, val pageUrl: String) {
    val displayName: String get() = version.joinToString(".")
}

/**
 * Self-update from this app's own GitHub releases (tag prefix `windows-v`). It lists releases and keeps only
 * those: `releases/latest` belongs to the Android app and is never read here. Each release carries
 * `DellServerTools-<version>.msi` and `DellServerTools-<version>.msi.sha256`; the download is checked against
 * the checksum before msiexec sees it (the checksum guards against a corrupted or truncated download over the
 * HTTPS the release is served from; Authenticode signing of the MSI is a follow-up needing a certificate).
 *
 * Every network call blocks; run it off the main thread.
 */
object WindowsUpdate {
    const val TAG_PREFIX = "windows-v"
    const val RELEASES_URL = "https://api.github.com/repos/ServerTooling/DellServerTools/releases?per_page=50"

    private val msiName = Regex("""^DellServerTools-(\d+(?:\.\d+){1,3})\.msi$""")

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

    /** The newest non-draft, non-prerelease `windows-v*` release that has an MSI and a checksum, or null. */
    fun parseNewest(json: String): WindowsRelease? {
        val releases = JSONArray(json)
        var best: WindowsRelease? = null
        for (i in 0 until releases.length()) {
            val r = releases.getJSONObject(i)
            val tag = r.optString("tag_name")
            if (!tag.startsWith(TAG_PREFIX) || r.optBoolean("draft") || r.optBoolean("prerelease")) continue
            val version = parseVersion(tag.removePrefix(TAG_PREFIX)) ?: continue
            val assets = r.optJSONArray("assets") ?: continue
            var msi: String? = null
            var sum: String? = null
            for (j in 0 until assets.length()) {
                val a = assets.getJSONObject(j)
                val name = a.optString("name")
                if (msiName.matches(name)) msi = a.optString("browser_download_url")
                if (name.endsWith(".msi.sha256")) sum = a.optString("browser_download_url")
            }
            if (msi == null || sum == null) continue
            if (best == null || isNewer(version, best.version)) {
                best = WindowsRelease(version, tag, msi, sum, r.optString("html_url"))
            }
        }
        return best
    }

    /** The newest Windows release if it is newer than [installed], else null. */
    fun checkForUpdate(installed: String, url: String = RELEASES_URL): WindowsRelease? {
        val current = parseVersion(installed) ?: return null
        val conn = open(url)
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        val body = try {
            if (conn.responseCode != 200) throw IOException("GitHub answered HTTP ${conn.responseCode}")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
        return parseNewest(body)?.takeIf { isNewer(it.version, current) }
    }

    /** Downloads the MSI to [dest] and verifies its SHA-256; deletes it and throws when it does not match. */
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

    /** The command that installs [msi] (msiexec shows its own UI; the running app should exit afterwards). */
    fun installCommand(msi: File): List<String> = listOf("msiexec", "/i", msi.absolutePath)

    fun launchInstaller(msi: File, start: (List<String>) -> Unit = { ProcessBuilder(it).start() }) = start(installCommand(msi))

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
        setRequestProperty("User-Agent", "DellServerTools")
    }
}
