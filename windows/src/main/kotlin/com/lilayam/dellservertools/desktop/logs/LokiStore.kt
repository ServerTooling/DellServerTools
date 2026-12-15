package com.lilayam.dellservertools.desktop.logs

import com.lilayam.dellservertools.core.logs.LokiSettings
import com.lilayam.dellservertools.core.logs.ShipResult
import com.lilayam.dellservertools.desktop.storage.SecretKind
import com.lilayam.dellservertools.desktop.storage.SecretStore
import com.lilayam.dellservertools.desktop.storage.writeAtomically
import java.io.File
import org.json.JSONObject

/**
 * Where the app's logs go (Grafana Loki), as Android's LokiStore: URL, user and the last result in `loki.json` in the
 * data folder; the token only in [SecretStore] (DPAPI), never in the JSON.
 */
class LokiStore(private val file: File?, private val secrets: SecretStore?) {
    // Without a data folder (some tests) the settings live in memory only.
    private var memory = JSONObject()

    @Synchronized
    private fun read(): JSONObject =
        file?.let { f -> runCatching { JSONObject(f.readText()) }.getOrDefault(JSONObject()) } ?: JSONObject(memory.toString())

    @Synchronized
    private fun write(o: JSONObject) {
        if (file != null) file.writeAtomically(o.toString()) else memory = o
    }

    fun load(): LokiSettings {
        val o = read()
        return LokiSettings(o.optString(KEY_URL), o.optString(KEY_USER), secrets?.load(SECRET_ID, SecretKind.API_TOKEN).orEmpty())
    }

    /** Set up, without decrypting the token: cheap enough to ask on every recorded error. */
    val enabled: Boolean get() = read().optString(KEY_URL).isNotBlank()

    fun save(s: LokiSettings?) {
        write(JSONObject().put(KEY_URL, s?.url.orEmpty()).put(KEY_USER, s?.user.orEmpty()))
        secrets?.save(SECRET_ID, SecretKind.API_TOKEN, s?.token)
    }

    /** Epoch millis of the last accepted push, or 0. */
    val lastOk: Long get() = read().optLong(KEY_LAST_OK, 0)
    val lastError: String? get() = read().optString(KEY_LAST_ERROR).ifBlank { null }

    @Synchronized
    fun noteResult(r: ShipResult, nowMillis: Long) {
        val o = read()
        if (r.error != null) o.put(KEY_LAST_ERROR, r.error) else o.remove(KEY_LAST_ERROR)
        if (r.sent > 0 || r.error == null) o.put(KEY_LAST_OK, nowMillis)
        write(o)
    }

    private companion object {
        const val SECRET_ID = "app-loki"
        const val KEY_URL = "url"
        const val KEY_USER = "user"
        const val KEY_LAST_OK = "last_ok"
        const val KEY_LAST_ERROR = "last_error"
    }
}
