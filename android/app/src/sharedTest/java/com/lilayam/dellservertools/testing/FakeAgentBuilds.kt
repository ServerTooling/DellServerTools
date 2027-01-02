package com.lilayam.dellservertools.testing

import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONArray
import org.json.JSONObject

/** What [FakeClaudeHost] answers for specs and runs (API.md "Specs and runs"). Calls come in one at a time. */
class FakeAgentBuilds {
    /** True plays an agent with `runs` in its features. */
    @Volatile
    var enabled = false

    class Spec(val folder: String, val name: String, val title: String, @Volatile var text: String) {
        @Volatile var problem: String? = null
        /** The project's "Push finished builds" switch. */
        @Volatile var push = true
        @Volatile var approvedHash: String? = null
        val hash: String get() = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        val state: String get() = when (approvedHash) { null -> "new"; hash -> "approved"; else -> "changed" }
    }

    /** [spec] and [hash]: the spec it builds and the text's hash, for the spec's `lastRun`; null for a run of no listed spec. */
    class Run(val id: String, val folder: String, val title: String, val spec: String? = null, val hash: String? = null) {
        @Volatile var status = "running"
        @Volatile var group = "active"
        @Volatile var error: String? = null
        @Volatile var summary: String? = null
        @Volatile var mode = "acceptEdits"
        /** Ticked steps of three; null before there is a plan. */
        @Volatile var done: Int? = null
        /** The open permission question's command. */
        @Volatile var ask: String? = null
        /** What became of its push (API.md "Pushing a finished build"), or null. */
        @Volatile var push: JSONObject? = null
        val events = CopyOnWriteArrayList<Pair<String, String>>()

        fun end(status: String, error: String? = null) {
            this.status = status
            this.error = error
            ask = null
            group = if (status == "done" || status == "stopped") "history" else "attention"
        }
    }

    val specs = CopyOnWriteArrayList<Spec>()
    val runs = CopyOnWriteArrayList<Run>()

    /** Whether origin takes a push from `runs/<id>/push`. */
    @Volatile
    var remoteAccepts = true

    /** Every POST: the path after /api/v1/ and its body. */
    val posts = CopyOnWriteArrayList<Pair<String, JSONObject>>()

    fun handles(path: String) = enabled && (path.startsWith("/api/v1/specs") || path.startsWith("/api/v1/runs"))

    /** (HTTP status, body) */
    fun handle(method: String, path: String, query: Map<String, String>, req: JSONObject): Pair<Int, JSONObject> {
        val route = path.substringBefore('?').removePrefix("/api/v1/")
        if (method == "POST") posts += route to req
        val parts = route.split("/")
        val run = parts.getOrNull(1)?.let { id -> runs.firstOrNull { it.id == id } }
        fun spec(folder: String?, name: String?) = specs.firstOrNull { it.folder == folder && it.name == name }
        return when {
            method == "GET" && route == "specs" && query.isEmpty() -> 200 to JSONObject().put("specs", JSONArray(specs.map { json(it) }))
            method == "GET" && route == "specs" -> spec(query["folder"], query["spec"])
                ?.let { 200 to JSONObject().put("spec", json(it).put("text", if (it.problem == null) it.text else "")) } ?: fail(404, "unknown_spec")
            route == "specs/approve" -> {
                val s = spec(req.optString("folder"), req.optString("spec")) ?: return fail(404, "unknown_spec")
                if (req.optString("hash") != s.hash) return fail(409, "spec_changed", "The spec changed while you were reading. Read it again.")
                s.approvedHash = s.hash
                200 to JSONObject().put("spec", json(s))
            }
            route == "specs/settings" -> {
                val folder = req.optString("folder")
                val mine = specs.filter { it.folder == folder }
                if (mine.isEmpty() || !req.has("push")) return fail(400, "bad_request")
                mine.forEach { it.push = req.getBoolean("push") }
                200 to JSONObject().put("settings", JSONObject().put("folder", folder).put("push", req.getBoolean("push")))
            }
            method == "GET" && route == "runs" -> 200 to JSONObject().put("runs", JSONArray(runs.reversed().map { json(it) }))
            method == "POST" && route == "runs" -> {
                val s = spec(req.optString("folder"), req.optString("spec")) ?: return fail(404, "unknown_spec")
                if (s.state != "approved") return fail(409, "spec_changed", "The spec changed after you approved it. Read and approve it again.")
                if (req.keys().asSequence().any { it !in setOf("folder", "spec", "again") }) return fail(400, "bad_request")
                val last = lastRun(s)
                if (last?.status == "running") return fail(409, "already_running", "This design is being built now. Open its build under Active.")
                if (last?.status == "done" && last.hash == s.hash && !req.optBoolean("again")) {
                    return fail(409, "already_built", "This design was built already. Use Build again to build it once more.")
                }
                if (runs.any { it.status == "running" }) return fail(409, "busy", "Another build is running. Wait for it, or stop it first.")
                val new = Run("%016x".format(runs.size + 1), s.folder, s.title, s.name, s.hash)
                runs += new
                201 to JSONObject().put("run", json(new))
            }
            run == null -> fail(404, "unknown_run")
            method == "GET" -> {
                val after = query["after"]?.toLong() ?: 0
                200 to JSONObject().put("run", json(run)).put("more", false).put("events", JSONArray(run.events.mapIndexed { i, (type, text) ->
                    JSONObject().put("seq", i + 1).put("t", 1.5).put("type", type).put("text", text)
                }.filter { it.getLong("seq") > after }))
            }
            else -> {
                when (parts.getOrNull(2)) {
                    "stop" -> run.end("stopped", "You stopped it.")
                    "dismiss" -> run.group = "history"
                    "permission" -> run.ask = null
                    "permission_mode" -> run.mode = req.getString("mode")
                    "push" -> {
                        if (run.status != "done") return fail(409, "not_done", "Only a finished build is pushed.")
                        run.push = if (remoteAccepts) pushed(PR_URL) else pushFailed("! [remote rejected] (pre-receive hook declined)")
                    }
                    else -> return fail(404, "not_found")
                }
                200 to JSONObject().put("ok", true).put("run", json(run))
            }
        }
    }

    private fun fail(status: Int, code: String, message: String = code) = status to JSONObject().put("error", message).put("code", code)

    private fun json(s: Spec) = JSONObject().put("folder", s.folder).put("spec", s.name).put("title", s.title).put("hash", s.hash)
        .put("state", s.state).put("problem", s.problem ?: JSONObject.NULL).put("push", s.push)
        .put("lastRun", lastRun(s)?.let { JSONObject().put("id", it.id).put("status", it.status).put("hash", it.hash) } ?: JSONObject.NULL)

    /** The newest run of this spec: [runs] holds them oldest first. */
    private fun lastRun(s: Spec) = runs.lastOrNull { it.folder == s.folder && it.spec == s.name }

    private fun json(r: Run) = JSONObject().put("id", r.id).put("folder", r.folder).put("spec", "x").put("title", r.title)
        .put("status", r.status).put("group", r.group).put("error", r.error ?: JSONObject.NULL).put("summary", r.summary ?: JSONObject.NULL)
        .put("branch", "claude-run/x").put("worktree", ".claude/worktrees/run-x").put("created", 1_700_000_000.5)
        .put("commits", if (r.group == "active") JSONObject.NULL else 2)
        .put("ended", if (r.group == "active") JSONObject.NULL else 1_700_000_600.5)
        .put("done", r.done ?: 0).put("total", if (r.done == null) 0 else 3)
        .put("tokens", JSONObject().put("input", 1000).put("output", 1500).put("cacheRead", 8000).put("cacheWrite", 1000))
        .put("asks", JSONArray(listOfNotNull(r.ask).map {
            JSONObject().put("id", "00000000000000aa").put("tool", "Bash").put("summary", "Bash: $it").put("detail", "{\"command\": \"$it\"}").put("t", 1.5)
        }))
        .put("steps", JSONArray((0 until if (r.done == null) 0 else 3).map { JSONObject().put("text", "Step ${it + 1}").put("done", it < (r.done ?: 0)) }))
        .put("permissionMode", if (r.group == "active") r.mode else JSONObject.NULL)
        .put("push", r.push ?: JSONObject.NULL)

    companion object {
        const val PR_URL = "https://github.com/example-org/example-repo/compare/claude-run/x?expand=1"

        fun pushed(url: String?) = push("pushed", null, "Pushed", null, url)

        fun notPushed(reason: String, message: String, detail: String? = null) = push("not_pushed", reason, message, detail, null)

        fun pushFailed(error: String) = push("push_failed", null, "Push failed", error, null)

        private fun push(result: String, reason: String?, message: String, detail: String?, url: String?) = JSONObject()
            .put("result", result).put("reason", reason ?: JSONObject.NULL).put("message", message)
            .put("detail", detail ?: JSONObject.NULL).put("url", url ?: JSONObject.NULL)
    }
}
