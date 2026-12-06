package com.lilayam.dellservertools.desktop

import java.awt.Desktop
import java.net.URI

/**
 * Web pages open in the user's default browser rather than an embedded one (the Android WebScreen exists because a phone
 * has no other browser to hand; embedding JCEF would add ~100 MB for nothing here). Only http(s) is ever opened.
 */
object ExternalLinks {
    const val PC_CONSOLE_URL = "https://github.com/ServerTooling/DellServerTools/tree/main/pc-console"

    fun isSafe(url: String): Boolean = runCatching { URI(url.trim()) }.getOrNull()
        ?.let { it.scheme?.lowercase() in setOf("http", "https") && !it.host.isNullOrBlank() } == true

    /** Opens [url] with [browse]; returns false (and opens nothing) for anything but an http(s) address. */
    fun open(url: String, browse: (URI) -> Unit = { Desktop.getDesktop().browse(it) }): Boolean {
        if (!isSafe(url)) return false
        return runCatching { browse(URI(url.trim())) }.isSuccess
    }
}
