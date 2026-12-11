package com.lilayam.dellservertools.ui

import android.app.Application
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.lilayam.dellservertools.core.HostKeyStore
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.voice.VoiceName
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Saved server profiles (no secrets), in app-private storage. */
class ProfileStore(app: Application) {
    private val prefs = app.getSharedPreferences("profiles", Context.MODE_PRIVATE)

    fun load(): List<ServerProfile> = ServerProfile.listFromJson(prefs.getString(KEY, null))

    fun save(profiles: List<ServerProfile>) {
        prefs.edit().putString(KEY, ServerProfile.listToJson(profiles)).apply()
    }

    private companion object {
        const val KEY = "profiles_json"
    }
}

/**
 * Speak mode's own settings, in app-private storage (never backed up: allowBackup is off), never sent to the PC and
 * never logged. [callName] is what Claude's news lead-in calls the user ("Hey Sam, by the way, ..."); empty by default.
 */
class SpeakSettings(app: Context) {
    private val prefs = app.getSharedPreferences("speak", Context.MODE_PRIVATE)

    /** Trimmed and capped (see [VoiceName]); empty means no name. */
    var callName: String
        get() = VoiceName.clean(prefs.getString(KEY_NAME, "").orEmpty())
        set(value) { prefs.edit().putString(KEY_NAME, VoiceName.clean(value)).apply() }

    private companion object {
        const val KEY_NAME = "call_name"
    }
}

/** [CLAUDE_DEVICE]: the secret a Linux PC's agent knows this phone by (its requests are signed with it). */
enum class SecretKind { PASSWORD, API_TOKEN, CLAUDE_DEVICE }

/**
 * Passwords and API token secrets, encrypted with an AES key that never leaves
 * the Android Keystore.
 */
class SecretStore(app: Application) {
    private val prefs = app.getSharedPreferences("secrets", Context.MODE_PRIVATE)

    fun load(profileId: String, kind: SecretKind): String? =
        prefs.getString(key(profileId, kind), null)?.let(::decrypt)

    fun save(profileId: String, kind: SecretKind, value: String?) {
        val encrypted = value?.takeIf { it.isNotEmpty() }?.let(::encrypt)
        if (encrypted != null) {
            prefs.edit().putString(key(profileId, kind), encrypted).apply()
        } else {
            prefs.edit().remove(key(profileId, kind)).apply()
        }
    }

    fun deleteAll(profileId: String) {
        SecretKind.entries.forEach { save(profileId, it, null) }
    }

    private fun key(profileId: String, kind: SecretKind) = "$profileId:${kind.name}"

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val data = Base64.encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        "$iv:$data"
    }.getOrNull()

    private fun decrypt(stored: String): String? = runCatching {
        val (iv, data) = stored.split(':', limit = 2)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)), Charsets.UTF_8)
    }.getOrNull()

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "dell_server_tools_secrets"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

/** Approved SSH host keys and pinned TLS certificates (trust on first use). */
class TrustStore(app: Application) : HostKeyStore {
    private val prefs = app.getSharedPreferences("trust", Context.MODE_PRIVATE)

    override fun fingerprintFor(hostId: String): String? = prefs.getString(hostId, null)

    override fun save(hostId: String, fingerprint: String) {
        prefs.edit().putString(hostId, fingerprint).apply()
    }

    companion object {
        fun tlsId(host: String, port: Int) = "tls:$host:$port"
    }
}

/**
 * Where the app's logs go (Grafana Loki). URL and user in app-private storage; the token encrypted in [SecretStore]
 * like every other secret, under an id no server profile can have. Also what's last known about shipping.
 */
class LokiStore(private val app: Application) {
    private val prefs = app.getSharedPreferences("loki", Context.MODE_PRIVATE)
    private val secrets by lazy { SecretStore(app) }

    fun load(): com.lilayam.dellservertools.core.logs.LokiSettings =
        com.lilayam.dellservertools.core.logs.LokiSettings(
            prefs.getString(KEY_URL, "").orEmpty(), prefs.getString(KEY_USER, "").orEmpty(),
            secrets.load(SECRET_ID, SecretKind.API_TOKEN).orEmpty(),
        )

    /** Set up, without decrypting the token: cheap enough to ask on every recorded error. */
    val enabled: Boolean get() = !prefs.getString(KEY_URL, null).isNullOrBlank()

    fun save(s: com.lilayam.dellservertools.core.logs.LokiSettings?) {
        prefs.edit().putString(KEY_URL, s?.url.orEmpty()).putString(KEY_USER, s?.user.orEmpty())
            .remove(KEY_LAST_OK).remove(KEY_LAST_ERROR).apply()
        secrets.save(SECRET_ID, SecretKind.API_TOKEN, s?.token)
    }

    /** Epoch millis of the last accepted push, or 0. */
    val lastOk: Long get() = prefs.getLong(KEY_LAST_OK, 0)
    val lastError: String? get() = prefs.getString(KEY_LAST_ERROR, null)

    fun noteResult(r: com.lilayam.dellservertools.core.logs.ShipResult, nowMillis: Long) {
        val e = prefs.edit()
        if (r.error != null) e.putString(KEY_LAST_ERROR, r.error) else e.remove(KEY_LAST_ERROR)
        if (r.sent > 0 || r.error == null) e.putLong(KEY_LAST_OK, nowMillis)
        e.apply()
    }

    private companion object {
        const val SECRET_ID = "app-loki"
        const val KEY_URL = "url"
        const val KEY_USER = "user"
        const val KEY_LAST_OK = "last_ok"
        const val KEY_LAST_ERROR = "last_error"
    }
}
