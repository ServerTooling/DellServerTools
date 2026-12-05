package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeSigner
import java.io.Closeable
import java.io.File
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assumptions.assumeTrue

/** The repository's folder, found from the test's working directory (Gradle runs tests in android/app). */
fun repoRoot(): File? = generateSequence(File(System.getenv("DST_REPO") ?: System.getProperty("user.dir")).absoluteFile) { it.parentFile }
    .firstOrNull { File(it, "linux-agent/tests/contract_agent.py").isFile }

/**
 * The real claude-rc agent (linux-agent/rc-web/server.py) with its scripted stand-in for Claude
 * (linux-agent/tests/fake_claude.py), started by linux-agent/tests/contract_agent.py. Skips the test when python3
 * or the agent's folder isn't there.
 */
class RealAgent(
    /** Scripted replies for fake_claude.py: first substring of the message that matches picks the reply. */
    replies: Map<String, String> = emptyMap(),
    /** Extra environment for the agent and fake_claude.py (e.g. FAKE_CLAUDE_BG_SECONDS). */
    env: Map<String, String> = emptyMap(),
) : Closeable {
    private val process: Process
    val port: Int
    private val log: File
    val client: ClaudeHostClient

    init {
        val root = repoRoot()
        assumeTrue(root != null, "linux-agent not found")
        assumeTrue(runCatching { ProcessBuilder("python3", "--version").start().waitFor() == 0 }.getOrDefault(false),
            "python3 not installed")
        val secret = ClaudeSigner.newSecret()
        val pb = ProcessBuilder("python3", "linux-agent/tests/contract_agent.py", "Pixel-test", secret)
            .directory(root).redirectError(ProcessBuilder.Redirect.INHERIT)
        if (replies.isNotEmpty()) {
            val f = File.createTempFile("replies", ".json").apply { deleteOnExit() }
            f.writeText(JSONObject(replies).toString())
            pb.environment()["FAKE_CLAUDE_REPLIES"] = f.path
        }
        pb.environment().putAll(env)
        process = pb.start()
        val first = process.inputStream.bufferedReader().readLine() ?: error("the agent didn't start")
        val (_, p, l) = first.split(" ", limit = 3)
        port = p.toInt()
        log = File(l)
        client = ClaudeHostClient("127.0.0.1", port, "Pixel-test", secret)
    }

    /** The user messages Claude received, as the text after the agent's mode line, with the mode it asked for. */
    fun claudeHeard(): List<Pair<String, Boolean>> = if (!log.exists()) emptyList() else log.readLines()
        .map(::JSONObject).filter { it.getString("kind") == "stdin" }.map { it.getJSONObject("data") }
        .filter { it.optString("type") == "user" }
        .map { msg ->
            val content = msg.getJSONObject("message").get("content")
            val text = if (content is String) content else (content as org.json.JSONArray).let { a ->
                (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optString("type") == "text" }
                    .joinToString("\n") { it.optString("text") }
            }
            text.substringAfter("\n\n").substringBefore("\n") to text.startsWith("[Voice mode")
        }

    override fun close() {
        process.outputStream.close()
        if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly()
    }
}
