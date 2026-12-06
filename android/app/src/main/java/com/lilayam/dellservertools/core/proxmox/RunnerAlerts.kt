package com.lilayam.dellservertools.core.proxmox

import org.json.JSONArray
import org.json.JSONObject

/** One thing wrong with the pve-runners service or a runner, with a [key] that stays the same while it lasts. */
data class RunnerFailure(val key: String, val title: String, val text: String)

/** What one look at a host found: its failures, or nothing conclusive (the network or the login was the problem). */
sealed interface RunnerCheck {
    data class Found(val failures: List<RunnerFailure>) : RunnerCheck

    /** The host couldn't be asked (unreachable, certificate, login, no pve-runners there). Never a failure by itself. */
    data object Inconclusive : RunnerCheck
}

/**
 * What counts as a runner failure, from pve-runners' own `/status`:
 * - a runner whose service the cleanup plan lists as `failed` (its job runner died; `pending` holds `<id> (<reason>)`);
 * - a warning the service reports (spawning is refused, no gateway, storage not found);
 * - the service answering with a 5xx (it is up but cannot do its job, for example reach Proxmox).
 * An unreachable network or host, a refused login, a certificate change or a 404 (no service there) are not runner
 * failures: [check] says [RunnerCheck.Inconclusive] and the alert memory is left alone.
 */
object RunnerFailures {
    private val PENDING = Regex("""^(\d+) \((.*)\)$""")

    fun from(status: RunnersStatus): List<RunnerFailure> {
        val out = mutableListOf<RunnerFailure>()
        val names = status.runners.associate { it.id to it.name }
        for (p in status.pending) {
            val m = PENDING.matchEntire(p.trim()) ?: continue
            val id = m.groupValues[1].toInt()
            // "runner service failed" is the failure; "inactive", "finished" or "older than ..." are normal housekeeping.
            if (m.groupValues[2] != "runner service failed") continue
            out += RunnerFailure("runner:$id", "A runner failed", "${names[id] ?: "Runner $id"} on ${status.host.ifBlank { "the host" }}: its service failed.")
        }
        for (w in status.warnings) {
            val text = w.trim().take(300)
            if (text.isNotEmpty()) out += RunnerFailure("warning:$text", "Runners need attention", "${status.host.ifBlank { "pve-runners" }}: $text")
        }
        return out
    }

    fun check(client: RunnersClient): RunnerCheck = try {
        RunnerCheck.Found(from(client.status()))
    } catch (e: RunnersApiException) {
        if (e.httpStatus in 500..599) {
            RunnerCheck.Found(listOf(RunnerFailure("service:${e.httpStatus}", "The runners service has a problem", e.message.orEmpty().take(300))))
        } else {
            RunnerCheck.Inconclusive
        }
    } catch (e: java.io.IOException) {
        RunnerCheck.Inconclusive
    } catch (e: RuntimeException) {
        RunnerCheck.Inconclusive
    }
}

/** The failures already alerted for one host, so a failure that lasts alerts once. */
data class RunnerAlertMemory(val alerted: Set<String> = emptySet())

data class RunnerAlertDecision(val memory: RunnerAlertMemory, val notify: List<RunnerFailure>)

object RunnerAlerts {
    /**
     * [check] is what one poll found. An inconclusive poll keeps [previous] as it is, so a network that comes and goes
     * can't make a failure that never went away alert again. After a conclusive poll the memory is exactly the failures
     * present: one that clears and later returns is new again.
     */
    fun decide(previous: RunnerAlertMemory, check: RunnerCheck): RunnerAlertDecision = when (check) {
        RunnerCheck.Inconclusive -> RunnerAlertDecision(previous, emptyList())
        is RunnerCheck.Found -> RunnerAlertDecision(
            RunnerAlertMemory(check.failures.map { it.key }.toSet()),
            check.failures.filter { it.key !in previous.alerted },
        )
    }

    /** One notification's text for a decision's failures; null when there are none. */
    fun summary(failures: List<RunnerFailure>): Pair<String, String>? = when (failures.size) {
        0 -> null
        1 -> failures[0].title to failures[0].text
        else -> "${failures.size} runner problems" to failures.joinToString("\n") { it.text }
    }
}

/**
 * What the background check remembers: which Proxmox hosts have pve-runners (a status read worked once, so hosts
 * without it are never polled) and the alert memory of each.
 */
data class RunnerWatch(val hosts: Map<String, RunnerAlertMemory> = emptyMap()) {
    fun watching(profileId: String) = profileId in hosts

    /** Starts watching [profileId] (kept as is when it already is). */
    fun watch(profileId: String) = if (watching(profileId)) this else copy(hosts = hosts + (profileId to RunnerAlertMemory()))

    fun memory(profileId: String) = hosts[profileId] ?: RunnerAlertMemory()

    fun with(profileId: String, m: RunnerAlertMemory) = copy(hosts = hosts + (profileId to m))

    fun forget(profileId: String) = copy(hosts = hosts - profileId)

    fun toJson(): JSONObject = JSONObject().put("hosts", JSONObject().also { o ->
        hosts.forEach { (id, m) -> o.put(id, JSONArray(m.alerted.toList())) }
    })

    companion object {
        fun fromJson(text: String?): RunnerWatch {
            val o = text?.let { runCatching { JSONObject(it) }.getOrNull() }?.optJSONObject("hosts") ?: return RunnerWatch()
            return RunnerWatch(o.keys().asSequence().associateWith { id ->
                val a = o.optJSONArray(id)
                RunnerAlertMemory(if (a == null) emptySet() else (0 until a.length()).map { a.optString(it) }.toSet())
            })
        }
    }
}
