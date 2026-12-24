package com.lilayam.dellservertools.core

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

enum class ServerType(val label: String) {
    IDRAC6("iDRAC6"),
    PROXMOX("Proxmox VE"),
    /** A Linux PC running the Benchyard Agent (linux-agent/), reached over Tailscale; no Proxmox involved. */
    LINUX_CLAUDE("Linux · Claude"),
    /**
     * pve-runners' GitHub runner manager on a Linux PC (`gh-runner-manager`), reached over Tailscale and paired like
     * [LINUX_CLAUDE], with its own pairing: the same runners screens as on Proxmox, without Proxmox.
     */
    RUNNER_MANAGER("GitHub runner manager"),
}

/**
 * A saved server. Secrets (password, API token secret, Linux PC device secret) are not part of the
 * profile; they live encrypted in [com.lilayam.dellservertools.ui.SecretStore].
 */
data class ServerProfile(
    val id: String = UUID.randomUUID().toString(),
    val type: ServerType,
    val name: String,
    val host: String,
    val username: String,
    /** iDRAC6: SSH port. Proxmox: HTTPS API / web UI port. Linux PC: the agent's port (tailscale serve). */
    val port: Int = defaultPort(type),
    /** Proxmox only: SSH port of the host, for the shell. */
    val sshPort: Int = 22,
    /** Proxmox only: authentication realm, `pam` or `pve`. */
    val realm: String = "pam",
    /** Proxmox only: optional API token ID (`user@realm!name`) used instead of the password for the API. */
    val apiTokenId: String = "",
    val rememberPassword: Boolean = false,
    /**
     * iDRAC6 only: optional web page showing the graphical console, e.g. the noVNC page of the
     * Java viewer running in a container on another machine (see README).
     */
    val consoleUrl: String = "",
    /** iDRAC6 only: HTTPS port of the iDRAC web interface, used for the screen preview. */
    val webPort: Int = 443,
    /** Proxmox only: port of the pve-runners service on the host (its `web.listen`). */
    val runnersPort: Int = DEFAULT_RUNNERS_PORT,
    /** Linux PC and runner manager: the name this phone paired with (X-CC-Device); blank until paired. */
    val deviceName: String = "",
    /** Kept but not listed with the other servers on Home: they sit in its collapsed "Hidden" section. */
    val hidden: Boolean = false,
) {
    val displayName: String get() = name.ifBlank { host }

    /** Reached over Tailscale with a paired secret (no username or password). */
    val isPaired: Boolean get() = type == ServerType.LINUX_CLAUDE || type == ServerType.RUNNER_MANAGER

    /** Proxmox API user, e.g. `root@pam`. */
    val proxmoxUser: String
        get() = if (username.contains('@')) username else "$username@${realm.ifBlank { "pam" }}"

    /** Username for SSH; Proxmox users are written `root@pam` in the API but `root` for SSH. */
    val sshUsername: String get() = username.substringBefore('@')

    val usesApiToken: Boolean get() = type == ServerType.PROXMOX && apiTokenId.isNotBlank()

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("type", type.name)
        .put("name", name)
        .put("host", host)
        .put("username", username)
        .put("port", port)
        .put("sshPort", sshPort)
        .put("realm", realm)
        .put("apiTokenId", apiTokenId)
        .put("rememberPassword", rememberPassword)
        .put("consoleUrl", consoleUrl)
        .put("webPort", webPort)
        .put("runnersPort", runnersPort)
        .put("deviceName", deviceName)
        .put("hidden", hidden)

    companion object {
        const val DEFAULT_RUNNERS_PORT = 8765
        const val DEFAULT_CLAUDE_AGENT_PORT = 8787
        const val DEFAULT_RUNNER_MANAGER_PORT = 8788

        fun defaultPort(type: ServerType): Int = when (type) {
            ServerType.IDRAC6 -> 22
            ServerType.PROXMOX -> 8006
            ServerType.LINUX_CLAUDE -> DEFAULT_CLAUDE_AGENT_PORT
            ServerType.RUNNER_MANAGER -> DEFAULT_RUNNER_MANAGER_PORT
        }

        fun fromJson(json: JSONObject): ServerProfile? {
            val type = runCatching { ServerType.valueOf(json.getString("type")) }.getOrNull() ?: return null
            return ServerProfile(
                id = json.optString("id").ifBlank { UUID.randomUUID().toString() },
                type = type,
                name = json.optString("name"),
                host = json.optString("host"),
                username = json.optString("username"),
                port = json.optInt("port", defaultPort(type)),
                sshPort = json.optInt("sshPort", 22),
                realm = json.optString("realm", "pam"),
                apiTokenId = json.optString("apiTokenId"),
                rememberPassword = json.optBoolean("rememberPassword", false),
                consoleUrl = json.optString("consoleUrl"),
                webPort = json.optInt("webPort", 443),
                runnersPort = json.optInt("runnersPort", DEFAULT_RUNNERS_PORT),
                deviceName = json.optString("deviceName"),
                hidden = json.optBoolean("hidden", false),
            )
        }

        fun listToJson(profiles: List<ServerProfile>): String =
            JSONArray().apply { profiles.forEach { put(it.toJson()) } }.toString()

        fun listFromJson(text: String?): List<ServerProfile> {
            if (text.isNullOrBlank()) return emptyList()
            val array = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
            return (0 until array.length()).mapNotNull { i -> array.optJSONObject(i)?.let(::fromJson) }
        }

        /** A new iDRAC6 profile pre-filled from a viewer.jnlp file. */
        fun fromJnlp(info: JnlpInfo): ServerProfile = ServerProfile(
            type = ServerType.IDRAC6,
            name = listOfNotNull(info.serverName, info.model).joinToString(" · ").ifBlank { info.host },
            host = info.host,
            username = info.username.orEmpty(),
        )
    }
}
