package com.lilayam.dellservertools.desktop

import com.lilayam.dellservertools.core.JnlpParser
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import java.io.File

/** Android's ServersViewModel.importJnlp: a viewer.jnlp becomes a pre-filled iDRAC6 profile (or the saved one). */
object JnlpImport {
    const val MAX_BYTES = 256 * 1024

    /** [existing] means this iDRAC (same host) is already saved and [profile] is that saved profile. */
    data class Outcome(val profile: ServerProfile, val existing: Boolean, val message: String)

    fun fromFile(file: File, saved: List<ServerProfile>): Result<Outcome> =
        runCatching {
            require(file.length() <= MAX_BYTES) { "File is too large to be a viewer.jnlp" }
            file.readText(Charsets.UTF_8)
        }.fold(
            { fromText(it, saved) },
            { e -> Result.failure(IllegalArgumentException("Could not read that file: ${e.message}")) },
        )

    fun fromText(text: String, saved: List<ServerProfile>): Result<Outcome> =
        runCatching { JnlpParser.parse(text) }.map { info ->
            val existing = saved.firstOrNull { it.type == ServerType.IDRAC6 && it.host == info.host }
            Outcome(
                profile = existing ?: ServerProfile.fromJnlp(info),
                existing = existing != null,
                message = if (existing != null) "This iDRAC is already saved." else "Loaded ${info.host}. Enter your iDRAC password and save.",
            )
        }.recoverCatching { e -> throw IllegalArgumentException(e.message ?: "Not a valid viewer.jnlp file") }
}
