package com.mahadi.claudesessions

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.mahadi.claudesessions.model.ClaudeSession
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * Builds transcripts in the same JSONL shape Claude Code writes, so the viewer can be exercised
 * and rendered without touching anyone's real sessions.
 */
internal object TranscriptFixtures {

    private const val SESSION_ID = "11111111-2222-3333-4444-555555555555"
    private val startedAt: Instant = Instant.parse("2026-03-04T09:00:00Z")

    private val assistantReply = """
        I found the cause. The **retry loop** never resets its counter, so after the first failure it
        keeps backing off forever.

        Two things to change:

        1. Reset `attempts` once a request succeeds.
        2. Cap the delay at 30 seconds.

        ```kotlin
        fun nextDelay(attempts: Int): Long = minOf(30_000L, 500L * (1L shl attempts))
        ```

        | Case | Before | After |
        |------|--------|-------|
        | 1st failure | 500ms | 500ms |
        | 8th failure | 64s | 30s |

        See the [retry docs](https://example.com/retry) for the background.
    """.trimIndent()

    private val bashOutput = (1..40).joinToString("\n") { "src/main/kotlin/File$it.kt | ${it % 9 + 1} ++-" }

    fun writeSession(directory: Path, turns: Int): ClaudeSession {
        val transcript = directory.resolve("$SESSION_ID.jsonl")
        val lines = ArrayList<String>()
        var clock = startedAt
        var toolCounter = 0

        fun stamp(): String {
            clock = clock.plusSeconds(7)
            return clock.toString()
        }

        for (turn in 1..turns) {
            lines.add(userLine("Please look into why requests keep failing after the first timeout (turn $turn).", stamp()))
            lines.add(thinkingLine("The user wants the retry behaviour checked. Look at the backoff code first.", stamp(), 4200))

            toolCounter++
            lines.add(toolUseLine("toolu_$toolCounter", "Bash", obj("command" to "git status && git diff --stat"), stamp()))
            lines.add(toolResultLine("toolu_$toolCounter", bashOutput, stamp()))

            toolCounter++
            lines.add(
                toolUseLine(
                    "toolu_$toolCounter",
                    "Edit",
                    obj(
                        "file_path" to "/work/app/src/Retry.kt",
                        "old_string" to "val delay = 500L * (1L shl attempts)",
                        "new_string" to "val delay = minOf(30_000L, 500L * (1L shl attempts))",
                    ),
                    stamp(),
                ),
            )
            lines.add(toolResultLine("toolu_$toolCounter", "The file /work/app/src/Retry.kt has been updated.", stamp()))
            lines.add(assistantTextLine(assistantReply, stamp(), 100_000L + turn * 90L))
        }

        Files.writeString(transcript, lines.joinToString("\n") + "\n")
        return sessionFor(directory, transcript, turns * 7)
    }

    /** A session whose file holds exactly [rawLines], for a test that needs a line shape the generator does not write. */
    fun rawSession(directory: Path, rawLines: List<String>): ClaudeSession {
        val transcript = directory.resolve("$SESSION_ID.jsonl")
        Files.writeString(transcript, rawLines.joinToString("\n") + "\n")
        return sessionFor(directory, transcript, rawLines.size)
    }

    private fun sessionFor(directory: Path, transcript: Path, messageCount: Int): ClaudeSession = ClaudeSession(
        sessionId = SESSION_ID,
        title = "Fix the retry backoff that never resets",
        firstPrompt = "Please look into why requests keep failing",
        projectPath = directory.toString(),
        projectName = "payments-api",
        encodedDirName = "-work-payments-api",
        transcriptPath = transcript,
        lastModifiedMillis = Files.getLastModifiedTime(transcript).toMillis(),
        messageCount = messageCount,
        model = "sonnet",
        gitBranch = "feature/PROJ-1234-retry-fix",
    )

    private fun userLine(text: String, timestamp: String): String = envelope("user", timestamp) {
        add("message", obj("role" to "user", "content" to text))
    }

    private fun thinkingLine(text: String, timestamp: String, millis: Long): String =
        envelope("assistant", timestamp) {
            addProperty("thinkingDurationMs", millis)
            add("message", assistantMessage(arrayOf(obj("type" to "thinking", "thinking" to text)), 90_000L))
        }

    private fun assistantTextLine(text: String, timestamp: String, contextTokens: Long): String =
        envelope("assistant", timestamp) {
            add("message", assistantMessage(arrayOf(obj("type" to "text", "text" to text)), contextTokens))
        }

    private fun toolUseLine(id: String, name: String, input: JsonObject, timestamp: String): String =
        envelope("assistant", timestamp) {
            add(
                "message",
                assistantMessage(arrayOf(obj("type" to "tool_use", "id" to id, "name" to name).also { it.add("input", input) }), 95_000L),
            )
        }

    private fun toolResultLine(id: String, text: String, timestamp: String): String = envelope("user", timestamp) {
        val block = obj("type" to "tool_result", "tool_use_id" to id, "content" to text)
        add("message", JsonObject().also { message ->
            message.addProperty("role", "user")
            message.add("content", JsonArray().also { it.add(block) })
        })
    }

    private fun assistantMessage(blocks: Array<JsonObject>, contextTokens: Long): JsonObject = JsonObject().apply {
        addProperty("role", "assistant")
        addProperty("model", "claude-sonnet-5-5")
        add("content", JsonArray().also { array -> blocks.forEach(array::add) })
        add(
            "usage",
            JsonObject().apply {
                addProperty("input_tokens", 3)
                addProperty("cache_creation_input_tokens", 1200)
                addProperty("cache_read_input_tokens", contextTokens)
                addProperty("output_tokens", 340)
            },
        )
    }

    private fun envelope(type: String, timestamp: String, fill: JsonObject.() -> Unit): String =
        JsonObject().apply {
            addProperty("type", type)
            addProperty("timestamp", timestamp)
            addProperty("sessionId", SESSION_ID)
            addProperty("cwd", "/work/app")
            addProperty("gitBranch", "main")
            fill()
        }.toString()

    private fun obj(vararg pairs: Pair<String, String>): JsonObject =
        JsonObject().also { json -> pairs.forEach { (key, value) -> json.addProperty(key, value) } }
}
