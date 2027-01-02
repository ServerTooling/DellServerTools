package com.lilayam.dellservertools.core.claude

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** Whether the spec's text as it is now was approved (API.md "Specs and runs"). */
enum class SpecApproval(val wire: String, val label: String) {
    NEW("new", "Not approved yet"),
    APPROVED("approved", "Approved"),
    CHANGED("changed", "Changed since you approved it"),
    ;

    companion object {
        // Unknown means not approved: the agent decides anyway.
        fun of(wire: String) = entries.firstOrNull { it.wire == wire } ?: NEW
    }
}

data class ClaudeSpec(
    val folder: String,
    val spec: String,
    val title: String,
    val hash: String,
    val approval: SpecApproval,
    /** Why it can't be approved, or null. */
    val problem: String?,
    /** Only when the spec was read by itself. */
    val text: String = "",
    /** The newest build of this spec: its id, status and the text's hash it built (null from an older agent). */
    val lastRun: String? = null,
    val lastRunStatus: RunStatus? = null,
    val lastRunHash: String? = null,
    /** The project's "Push finished builds" switch; null from an older agent, which never pushes. */
    val push: Boolean? = null,
) {
    /** What its page offers instead of a plain "Build it": the agent refuses a second start anyway. */
    val build: SpecBuild get() = when {
        lastRun == null -> SpecBuild.NONE
        lastRunStatus == RunStatus.RUNNING -> SpecBuild.BUILDING
        // A changed text was never built; an older agent doesn't say, and its done build most likely was this text.
        lastRunStatus == RunStatus.DONE && approval == SpecApproval.APPROVED && (lastRunHash == null || lastRunHash == hash) -> SpecBuild.BUILT
        else -> SpecBuild.NONE
    }

    /** The state shown under its title, in the list and on its page. */
    val stateLabel: String get() = when (build) {
        SpecBuild.BUILDING -> "Building now"
        SpecBuild.BUILT -> "Built"
        SpecBuild.NONE -> approval.label
    }
}

/** Whether a spec is being built or was built already (API.md `lastRun`). */
enum class SpecBuild { NONE, BUILDING, BUILT }

enum class RunStatus(val wire: String, val label: String) {
    RUNNING("running", "Running"),
    DONE("done", "Done"),
    FAILED("failed", "Failed"),
    TIMED_OUT("timed_out", "Timed out"),
    INTERRUPTED("interrupted", "Interrupted"),
    STOPPED("stopped", "Stopped"),
    ;

    companion object {
        fun of(wire: String) = entries.firstOrNull { it.wire == wire } ?: FAILED
    }
}

enum class RunGroup(val wire: String, val label: String) {
    ATTENTION("attention", "Needs attention"),
    ACTIVE("active", "Active"),
    HISTORY("history", "History"),
    ;

    companion object {
        fun of(wire: String) = entries.firstOrNull { it.wire == wire } ?: HISTORY
    }
}

/** A permission question of a build. */
data class RunAsk(val id: String, val tool: String, val summary: String, val detail: String)

data class RunStep(val text: String, val done: Boolean)

data class RunEvent(val seq: Long, val type: String, val text: String)

enum class PushResult(val wire: String) {
    PUSHED("pushed"),
    NOT_PUSHED("not_pushed"),
    PUSH_FAILED("push_failed"),
    ;

    companion object {
        fun of(wire: String) = entries.firstOrNull { it.wire == wire }
    }
}

/** What became of a finished build's push (API.md "Pushing a finished build"); the agent pushes, never Claude. */
data class RunPush(
    val result: PushResult,
    /** Why it wasn't pushed (`switched_off`, `uncommitted`, …), or null. */
    val reason: String?,
    /** One line to show as it is. */
    val message: String,
    /** The privacy scan's output or git's error, or null. */
    val detail: String?,
    private val url: String?,
) {
    /** GitHub's page for opening a pull request from the branch; null for other hosts. */
    val prUrl: String? get() = url?.takeIf { it.startsWith("https://github.com/") }

    /** The button that pushes on the user's tap: "Push again" after a failure, "Push" when switched off. */
    val action: String? get() = when {
        result == PushResult.PUSH_FAILED -> "Push again"
        result == PushResult.NOT_PUSHED && reason == "switched_off" -> "Push"
        else -> null
    }
}

data class ClaudeRun(
    val id: String,
    val folder: String,
    val title: String,
    val status: RunStatus,
    val group: RunGroup,
    val error: String?,
    /** Claude's last message. */
    val summary: String?,
    val branch: String,
    val worktree: String,
    val commits: Int?,
    val created: Long,
    val ended: Long?,
    /** The ticked and all checkboxes of the plan; 0 of 0 until Claude has written it. */
    val done: Int,
    val total: Int,
    val tokensWritten: Long,
    val tokensRead: Long,
    val asks: List<RunAsk>,
    val steps: List<RunStep> = emptyList(),
    val mode: PermissionMode? = null,
    /** Only for a run that ended done. */
    val push: RunPush? = null,
) {
    val active: Boolean get() = group == RunGroup.ACTIVE

    /** 0..1, or null while there is no plan to count. */
    val fraction: Float? get() = if (total > 0) done.toFloat() / total else null

    val progress: String
        get() = when {
            total > 0 -> "$done of $total steps"
            active -> "Planning"
            else -> "No plan"
        }

    fun headline(nowSeconds: Long): String = listOf(
        if (active && asks.isNotEmpty()) "Needs permission" else status.label, progress,
        ClaudeStatsFormat.duration(maxOf(0L, (ended ?: nowSeconds) - created)),
    ).joinToString(" · ")
}

data class RunPage(val run: ClaudeRun, val events: List<RunEvent>, val more: Boolean)

object ClaudeBuildsJson {
    private fun JSONObject.text(name: String) = if (isNull(name)) null else optString(name).ifBlank { null }

    private fun <T> JSONArray?.map(f: (JSONObject) -> T): List<T> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }.map(f)

    fun spec(o: JSONObject) = ClaudeSpec(
        o.optString("folder"), o.optString("spec"), o.text("title") ?: o.optString("spec"), o.optString("hash"),
        SpecApproval.of(o.optString("state")), o.text("problem"), o.optString("text"),
        lastRun = o.optJSONObject("lastRun")?.text("id"),
        lastRunStatus = o.optJSONObject("lastRun")?.text("status")?.let(RunStatus::of),
        lastRunHash = o.optJSONObject("lastRun")?.text("hash"),
        push = if (o.has("push") && !o.isNull("push")) o.optBoolean("push") else null,
    )

    private fun push(o: JSONObject?): RunPush? {
        if (o == null) return null
        val result = PushResult.of(o.optString("result")) ?: return null
        return RunPush(result, o.text("reason"), o.text("message") ?: result.wire, o.text("detail"), o.text("url"))
    }

    fun specs(o: JSONObject) = o.optJSONArray("specs").map(::spec)

    fun run(o: JSONObject): ClaudeRun {
        val t = o.optJSONObject("tokens") ?: JSONObject()
        return ClaudeRun(
            id = o.optString("id"), folder = o.optString("folder"), title = o.text("title") ?: o.optString("spec"),
            status = RunStatus.of(o.optString("status")), group = RunGroup.of(o.optString("group")),
            error = o.text("error"), summary = o.text("summary"), branch = o.optString("branch"), worktree = o.optString("worktree"),
            commits = if (o.isNull("commits")) null else o.optInt("commits"),
            created = o.optDouble("created", 0.0).toLong(), ended = if (o.isNull("ended")) null else o.optDouble("ended").toLong(),
            done = o.optInt("done"), total = o.optInt("total"), tokensWritten = t.optLong("output"),
            tokensRead = t.optLong("input") + t.optLong("cacheRead") + t.optLong("cacheWrite"),
            asks = o.optJSONArray("asks").map { RunAsk(it.optString("id"), it.optString("tool"), it.optString("summary"), it.optString("detail")) },
            steps = o.optJSONArray("steps").map { RunStep(it.optString("text"), it.optBoolean("done")) },
            mode = PermissionMode.fromWire(o.text("permissionMode")),
            push = push(o.optJSONObject("push")),
        )
    }

    fun runs(o: JSONObject) = o.optJSONArray("runs").map(::run)

    fun page(o: JSONObject) = RunPage(
        run(o.getJSONObject("run")),
        o.optJSONArray("events").map { RunEvent(it.optLong("seq"), it.optString("type"), it.optString("text")) },
        o.optBoolean("more"),
    )
}

/** What "Build it" does with the branch; [push] is the project's switch, null from an agent that never pushes. */
fun buildNote(push: Boolean?): String = "Claude builds it on a new branch from the project's last commit. Your own files " +
    when (push) {
        null -> "stay as they are, and nothing is pushed or merged."
        true -> "stay as they are. When the build finishes cleanly, its branch is pushed to GitHub; nothing is merged."
        false -> "stay as they are. Its branch stays on the PC until you push it; nothing is merged."
    } + " This uses your Claude plan."

/** One part of a spec: its heading and its exact text, heading line included. */
data class SpecSection(val title: String, val text: String)

object SpecSections {
    private val heading = Regex("#{1,2}\\s+(.*)")
    private val fence = Regex("\\s*(`{3,}|~{3,}).*")

    /**
     * Cuts a spec at its `#` and `##` headings (not those in code blocks). The sections joined are the whole text, to the
     * character: what the user approves is what they were shown.
     */
    fun split(text: String): List<SpecSection> {
        val parts = mutableListOf(StringBuilder())
        var open: String? = null
        for (line in text.split(Regex("(?<=\n)"))) {
            val mark = fence.matchEntire(line.trimEnd())?.groupValues?.get(1)
            if (mark != null) {
                val o = open
                if (o == null) open = mark else if (mark[0] == o[0] && mark.length >= o.length) open = null
            }
            if (open == null && heading.matches(line.trimEnd()) && parts.last().isNotBlank()) parts += StringBuilder()
            parts.last().append(line)
        }
        return parts.map { p ->
            val first = p.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trimEnd()
            SpecSection(heading.matchEntire(first)?.groupValues?.get(1)?.trim()?.ifBlank { null } ?: "Start", p.toString())
        }
    }
}

/** A spec being read, one section at a time. */
data class SpecReading(val spec: ClaudeSpec, val index: Int = 0, val furthest: Int = 0) {
    val sections: List<SpecSection> = SpecSections.split(spec.text)
    val section: SpecSection get() = sections[index]
    val hasNext: Boolean get() = index < sections.lastIndex

    /** Only once every section was on screen. */
    val canApprove: Boolean get() = spec.problem == null && spec.approval != SpecApproval.APPROVED && furthest == sections.lastIndex

    fun go(to: Int) = to.coerceIn(0, sections.lastIndex).let { copy(index = it, furthest = maxOf(furthest, it)) }
}

sealed interface BuildsPane {
    data object Browse : BuildsPane
    data class Spec(val folder: String, val spec: String) : BuildsPane
    data class Run(val id: String) : BuildsPane
}

data class BuildsState(
    val pane: BuildsPane = BuildsPane.Browse,
    /** The lists were read at least once. */
    val loaded: Boolean = false,
    val specs: List<ClaudeSpec> = emptyList(),
    val runs: List<ClaudeRun> = emptyList(),
    val reading: SpecReading? = null,
    val run: ClaudeRun? = null,
    val events: List<RunEvent> = emptyList(),
    /** [run] was read after it ended, so there is nothing more to come. */
    val complete: Boolean = false,
    /** An action is on its way: no second tap. */
    val busy: Boolean = false,
    /** The last read failed; what is shown may be old. */
    val error: String? = null,
    /** The last action failed. */
    val actionError: String? = null,
) {
    fun runs(group: RunGroup) = runs.filter { it.group == group }

    /** Designs still to approve or build (one being built included); a built one moves to [built]. */
    val designs: List<ClaudeSpec> get() = specs.filter { it.build != SpecBuild.BUILT }

    val built: List<ClaudeSpec> get() = specs.filter { it.build == SpecBuild.BUILT }
}

/** The Builds screen (specs to approve, and the builds started from them), shared by the Android and Windows apps. */
class ClaudeBuilds(private val scope: CoroutineScope, private val pollMs: Long = 3_000) {
    private val _state = MutableStateFlow(BuildsState())
    val state: StateFlow<BuildsState> = _state.asStateFlow()

    @Volatile
    private var client: ClaudeHostClient? = null
    private var polling: Job? = null

    val isOpen: Boolean get() = client != null

    /** Shows this PC's builds, from the list or straight at [runId]. */
    fun open(client: ClaudeHostClient, runId: String? = null) {
        this.client = client
        _state.value = BuildsState(pane = runId?.let { BuildsPane.Run(it) } ?: BuildsPane.Browse)
        resume()
    }

    /** Polls while the screen is in view; [pause] when it isn't. */
    fun resume() {
        val c = client ?: return
        polling?.cancel()
        polling = scope.launch(Dispatchers.IO) {
            while (true) {
                read(c)
                delay(pollMs)
            }
        }
    }

    fun pause() {
        polling?.cancel()
        polling = null
    }

    fun showSpec(s: ClaudeSpec) = show(BuildsPane.Spec(s.folder, s.spec))

    fun showRun(id: String) = show(BuildsPane.Run(id))

    /** Back to the list; false when it is already there. */
    fun back(): Boolean {
        if (_state.value.pane == BuildsPane.Browse) return false
        show(BuildsPane.Browse)
        return true
    }

    fun section(index: Int) = _state.update { it.copy(reading = it.reading?.go(index)) }

    /** Approves exactly the text on screen: the agent refuses when the file says something else by now. */
    fun approve() {
        val s = _state.value.reading?.takeIf { it.canApprove }?.spec ?: return
        act({ c ->
            val approved = c.approveSpec(s)
            _state.update { st -> st.copy(reading = st.reading?.let { if (it.spec.hash == s.hash) it.copy(spec = it.spec.copy(approval = approved.approval)) else it }) }
        }, onError = { e ->
            // Changed meanwhile: show the new text, from its start.
            if (e.code == "spec_changed") _state.update { if (it.reading?.spec == s) it.copy(reading = null) else it }
        })
    }

    /**
     * The user's tap that starts a build of the approved spec on screen; [again] (the confirmed "Build again") builds
     * a design that was built already. Never while it is being built.
     */
    fun build(again: Boolean = false) {
        val s = _state.value.reading?.spec?.takeIf { it.approval == SpecApproval.APPROVED } ?: return
        if (s.build == SpecBuild.BUILDING || (s.build == SpecBuild.BUILT && !again)) return
        act({ c ->
            val run = c.startRun(s.folder, s.spec, again)
            if (_state.value.pane == BuildsPane.Spec(s.folder, s.spec)) showRun(run.id)
        }, onError = { e ->
            // already_running / already_built: the next read shows that build instead.
            if (e.code == "spec_changed") _state.update { if (it.reading?.spec?.hash == s.hash) it.copy(reading = null) else it }
        })
    }

    /** Opens the spec's newest build, the one running or the one that built it. */
    fun openLastRun() {
        _state.value.reading?.spec?.lastRun?.let(::showRun)
    }

    /** Goes out even while another action is on its way: a confirmed stop must never be dropped. */
    fun stop() = onRun(always = true) { c, id -> c.stopRun(id) }

    fun dismiss() = onRun { c, id -> c.dismissRun(id) }

    /** The user's "Push again" or "Push": the agent repeats its checks and pushes the build's branch. */
    fun push() = onRun { c, id -> c.pushRun(id) }

    /** The "Push finished builds" switch of the project whose spec is on screen. */
    fun setPush(on: Boolean) {
        val folder = _state.value.reading?.spec?.folder ?: return
        act({ c ->
            val now = c.setPushSetting(folder, on)
            _state.update { st ->
                st.copy(
                    reading = st.reading?.let { r -> if (r.spec.folder == folder) r.copy(spec = r.spec.copy(push = now)) else r },
                    specs = st.specs.map { if (it.folder == folder) it.copy(push = now) else it },
                )
            }
        })
    }

    fun answer(ask: RunAsk, allow: Boolean) = onRun { c, id -> c.answerRun(id, ask.id, allow) }

    fun setMode(mode: PermissionMode) = onRun { c, id ->
        c.setRunMode(id, mode)
        c.run(id, _state.value.events.lastOrNull()?.seq ?: 0).run
    }

    private fun onRun(always: Boolean = false, call: (ClaudeHostClient, String) -> ClaudeRun) {
        val id = (_state.value.pane as? BuildsPane.Run)?.id ?: return
        act({ c ->
            val run = call(c, id)
            _state.update { if (it.pane == BuildsPane.Run(id)) it.copy(run = run) else it }
        }, always)
    }

    private fun show(pane: BuildsPane) {
        _state.update { it.copy(pane = pane, reading = null, run = null, events = emptyList(), complete = false, error = null, actionError = null) }
        if (polling != null) resume()
    }

    private fun act(call: (ClaudeHostClient) -> Unit, always: Boolean = false, onError: (ClaudeApiException) -> Unit = {}) {
        val c = client ?: return
        if (_state.value.busy && !always) return
        val pane = _state.value.pane
        _state.update { it.copy(busy = true, actionError = null) }
        scope.launch(Dispatchers.IO) {
            val e = runCatching { call(c) }.exceptionOrNull()
            if (c !== client) return@launch
            (e as? ClaudeApiException)?.let(onError)
            _state.update { it.copy(busy = false, actionError = if (it.pane == pane) e?.let(::say) else it.actionError) }
            if (e != null && polling != null) resume() // show how things really are
        }
    }

    private fun read(c: ClaudeHostClient) {
        val pane = _state.value.pane
        fun put(change: (BuildsState) -> BuildsState) = _state.update { if (c === client && it.pane == pane) change(it) else it }
        runCatching {
            when (pane) {
                BuildsPane.Browse -> {
                    val specs = c.specs()
                    val runs = c.runs()
                    put { it.copy(loaded = true, specs = specs, runs = runs, error = null) }
                }
                // The text is read once: it must not change under the reader (an approval checks it anyway). Its build
                // state is kept fresh, so a build started elsewhere, or one ending, shows.
                is BuildsPane.Spec -> if (_state.value.reading == null) {
                    val spec = c.spec(pane.folder, pane.spec)
                    put { it.copy(reading = it.reading ?: SpecReading(spec), error = null) }
                } else {
                    // The list, without the texts: smaller than the spec itself.
                    val spec = c.specs().firstOrNull { it.folder == pane.folder && it.spec == pane.spec } ?: return
                    put { st ->
                        val r = st.reading
                        st.copy(error = null, reading = when {
                            r == null || r.spec.hash != spec.hash -> r
                            else -> r.copy(spec = r.spec.copy(lastRun = spec.lastRun, lastRunStatus = spec.lastRunStatus,
                                lastRunHash = spec.lastRunHash))
                        })
                    }
                }
                is BuildsPane.Run -> if (!_state.value.complete) {
                    do {
                        val page = c.run(pane.id, _state.value.events.lastOrNull()?.seq ?: 0)
                        put { s ->
                            val last = s.events.lastOrNull()?.seq ?: 0
                            s.copy(run = page.run, complete = !page.run.active, error = null,
                                events = (s.events + page.events.filter { it.seq > last }).takeLast(MAX_EVENTS))
                        }
                    } while (page.more && c === client && _state.value.pane == pane)
                }
            }
        }.onFailure { e -> put { it.copy(error = say(e)) } }
    }

    private fun say(e: Throwable) = (e as? ClaudeApiException)?.userMessage() ?: "Couldn't reach the PC."

    companion object {
        const val MAX_EVENTS = 1000
    }
}
