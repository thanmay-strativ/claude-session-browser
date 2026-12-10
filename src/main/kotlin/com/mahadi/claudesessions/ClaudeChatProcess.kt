package com.mahadi.claudesessions

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.intellij.openapi.diagnostic.logger
import com.intellij.util.concurrency.AppExecutorUtil
import com.mahadi.claudesessions.model.ClaudeSession
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.TimeUnit

private val LOG = logger<ClaudeChatProcess>()

private const val ERROR_TAIL_LINES = 12
internal const val FORCE_KILL_AFTER_SECONDS = 3L

/** What the user picked in the input bar. A null field means "leave it to Claude Code's own settings". */
data class ChatOptions(
    val model: String? = null,
    val effort: String? = null,
    val permissionMode: String? = null,
)

/** Claude asking whether it may use a tool, before it does. */
data class PermissionRequest(
    val requestId: String,
    val toolName: String,
    val displayName: String,
    val description: String?,
    val input: JsonObject,
    /** Claude Code's own offers for remembering the answer, sent back unchanged to accept one. */
    val suggestions: JsonArray,
    /** The id of the tool call being asked about, the same one [ChatListener.onQuestionAsked] reported. */
    val toolUseId: String? = null,
)

/** Everything the process reports. Called on the process's reader thread, never on the UI thread. */
interface ChatListener {
    /** The text block being written, so far. An empty string means a new block just started. */
    fun onTextSoFar(text: String)

    /** What Claude is doing right now ("Thinking", "Using Bash"), or null when nothing in particular. */
    fun onStatus(status: String?)

    /** A whole message or tool result was written to the transcript file, so it is ready to read. */
    fun onBlockCommitted()

    fun onPermissionRequest(request: PermissionRequest)

    /**
     * Claude has written a question for the person (an `AskUserQuestion` call), before Claude Code
     * has asked whether it may run. A hook that holds the call (a notch app showing the question)
     * delays that request, so waiting for it would leave the question invisible here meanwhile.
     */
    fun onQuestionAsked(toolUseId: String, input: JsonObject) {}

    /** One turn is over. [failure] is null on success, otherwise what Claude Code reported. */
    fun onTurnFinished(failure: String?)

    fun onExit(exitCode: Int, errorTail: String)

    /** Claude Code's latest word on the usage limits, sent while it answers. */
    fun onRateLimits(limits: RateLimits) {}

    /** A model's context window in tokens, sent with the end of each turn. */
    fun onContextWindow(model: String, tokens: Long) {}

    /** Claude Code's guess at what the person will say next, sent a moment after a turn ends. */
    fun onPromptSuggestion(text: String) {}
}

/**
 * Added to Claude's instructions in every chat. This process runs Claude Code without a terminal,
 * so a connector that needs signing in cannot sign in here, and `/mcp` has nothing to show. Without
 * this, Claude guesses why a tool is missing, tells the person to type `/mcp` into a box that cannot
 * use it, and retries. (The Artifact tools used to be missing too; see [ClaudeBinaryLocator.commandLine].)
 */
internal const val PANEL_NOTE =
    "You are running inside the Claude Session Browser panel of a JetBrains IDE, which runs Claude Code " +
        "without a terminal. If a tool the person asks for is not in your tool list, for example a connector " +
        "that needs signing in, this is the likely reason: such tools, and terminal commands such as /mcp, only " +
        "work in a terminal session. Say so in one short sentence and tell them to press Open in Terminal at the " +
        "top of this tab, which continues this same conversation in a terminal. Do not ask them to type /mcp " +
        "here and do not retry the missing tool."

/**
 * The command line for one chat process.
 *
 * `--permission-prompt-tool stdio` is what turns "may Claude run this?" into a message we can
 * answer. Without it a tool that needs approval is refused on the spot with "you haven't granted it
 * yet", and the person never gets asked. `--verbose` is required for the streaming output format.
 *
 * `--chrome` is passed when [chrome] says the person has Claude in Chrome on, see [chromeDefaultEnabled].
 */
internal fun chatArguments(sessionId: String, resume: Boolean, options: ChatOptions, chrome: Boolean = false): List<String> = buildList {
    add("-p")
    if (chrome) add("--chrome")
    addAll(listOf("--input-format", "stream-json", "--output-format", "stream-json"))
    addAll(listOf("--verbose", "--include-partial-messages", "--permission-prompt-tool", "stdio"))
    addAll(listOf("--prompt-suggestions", "true"))
    addAll(listOf("--append-system-prompt", PANEL_NOTE))
    addAll(if (resume) listOf("--resume", sessionId) else listOf("--session-id", sessionId))
    options.model?.let { addAll(listOf("--model", it)) }
    options.effort?.let { addAll(listOf("--effort", it)) }
    options.permissionMode?.let { addAll(listOf("--permission-mode", it)) }
}

/**
 * Whether the account's `.claude.json` turns Claude in Chrome on by default. A terminal session
 * honours that, but under `-p` Claude Code ignores it and loads no Chrome tools unless `--chrome`
 * is passed, so a chat here answered "the Chrome tools aren't loaded" while the same session in a
 * terminal could drive the browser. Off, or a file that cannot be read, leaves Chrome off.
 */
internal fun chromeDefaultEnabled(config: File): Boolean {
    if (!config.isFile) return false
    return try {
        config.reader(StandardCharsets.UTF_8).use { JsonParser.parseReader(it) }
            .asJsonObject.booleanOrNull("claudeInChromeDefaultEnabled") == true
    } catch (exception: Exception) {
        LOG.warn("Could not read the Claude in Chrome setting from ${config.absolutePath}", exception)
        false
    }
}

private fun accountConfigFile(): File =
    SessionMetadataStore.claudeConfigDir()?.let { File(it, ".claude.json") } ?: File(System.getProperty("user.home"), ".claude.json")

/**
 * The usage limits in one of Claude Code's `rate_limit_info` events: how much of the five-hour and
 * seven-day windows is spent (a fraction) and when each starts over. Null when it names neither.
 */
internal fun rateLimitsFrom(info: JsonObject): RateLimits? {
    val windows = info.objectOrNull("unifiedWindows") ?: return null
    val limits = RateLimits(rateWindowFrom(windows.objectOrNull("five_hour")), rateWindowFrom(windows.objectOrNull("seven_day")))
    return limits.takeIf { it.fiveHour != null || it.sevenDay != null }
}

private fun rateWindowFrom(window: JsonObject?): RateWindow? {
    val used = window?.doubleOrNull("utilization") ?: return null
    val resets = window.longOrZero("resetsAt").takeIf { it > 0 } ?: return null
    return RateWindow(used, resets)
}

/** Each model's context window, from the `modelUsage` a `result` event carries. */
internal fun contextWindowsFrom(result: JsonObject): Map<String, Long> {
    val usage = result.objectOrNull("modelUsage") ?: return emptyMap()
    return usage.entrySet().mapNotNull { (model, entry) ->
        (entry as? JsonObject)?.longOrZero("contextWindow")?.takeIf { it > 0 }?.let { model to it }
    }.toMap()
}

/**
 * One `claude -p` process that stays alive for a whole conversation.
 *
 * Messages go in as JSON lines on stdin and events come back as JSON lines on stdout, so a second
 * message costs no start-up and a reply can be shown while it is still being written. The
 * conversation itself is saved by Claude Code to the usual transcript file; this class only
 * carries the live parts: partial text, permission questions, the end of a turn.
 */
class ClaudeChatProcess(
    private val session: ClaudeSession,
    val options: ChatOptions,
    private val listener: ChatListener,
) {

    private lateinit var process: Process
    private val writeLock = Any()
    private val errorLines = ArrayDeque<String>()
    private val textBuffer = StringBuilder()

    @Volatile
    private var closed = false

    val isAlive: Boolean get() = !closed && ::process.isInitialized && process.isAlive

    fun start() {
        val resume = session.transcriptPath.toFile().isFile
        val workingDirectory = session.projectPath.takeIf { File(it).isDirectory } ?: System.getProperty("user.home")

        process = ClaudeBinaryLocator.commandLine(chatArguments(session.sessionId, resume, options, chrome = chromeDefaultEnabled(accountConfigFile())), workingDirectory).createProcess()
        LOG.info("Started Claude chat for session ${session.sessionId} (resume=$resume) in $workingDirectory")
        startThread("stdout", ::readEvents)
        startThread("stderr", ::drainErrors)
    }

    fun send(text: String) = send(JsonPrimitive(text))

    /** [content] is the message's text, or a list of content blocks when it carries images. */
    fun send(content: JsonElement) {
        write(
            JsonObject().apply {
                addProperty("type", "user")
                add("message", JsonObject().apply {
                    addProperty("role", "user")
                    add("content", content)
                })
            },
        )
    }

    fun interrupt() {
        write(controlRequest("interrupt"))
    }

    fun allow(request: PermissionRequest, rememberSuggestions: Boolean) {
        val decision = JsonObject().apply {
            addProperty("behavior", "allow")
            add("updatedInput", request.input)
            if (rememberSuggestions && request.suggestions.size() > 0) add("updatedPermissions", request.suggestions)
        }
        write(controlResponse(request.requestId, decision))
    }

    /** Answers a question Claude asked: [answers] maps each question's text to the choice made or the words typed. */
    fun answer(request: PermissionRequest, answers: Map<String, String>) {
        val decision = JsonObject().apply {
            addProperty("behavior", "allow")
            add("updatedInput", inputWithAnswers(request.input, answers))
        }
        write(controlResponse(request.requestId, decision))
    }

    fun deny(request: PermissionRequest, message: String) {
        val decision = JsonObject().apply {
            addProperty("behavior", "deny")
            addProperty("message", message)
        }
        write(controlResponse(request.requestId, decision))
    }

    /** Ends the conversation: stdin first so Claude Code can finish tidily, then the process itself. */
    fun close() {
        if (closed) return
        closed = true
        if (!::process.isInitialized) return
        runCatching { process.outputStream.close() }
        process.destroy()
        AppExecutorUtil.getAppScheduledExecutorService().schedule(
            { if (process.isAlive) process.destroyForcibly() },
            FORCE_KILL_AFTER_SECONDS,
            TimeUnit.SECONDS,
        )
    }

    private fun controlRequest(subtype: String): JsonObject = JsonObject().apply {
        addProperty("type", "control_request")
        addProperty("request_id", UUID.randomUUID().toString())
        add("request", JsonObject().apply { addProperty("subtype", subtype) })
    }

    private fun controlResponse(requestId: String, decision: JsonObject): JsonObject = JsonObject().apply {
        addProperty("type", "control_response")
        add("response", JsonObject().apply {
            addProperty("subtype", "success")
            addProperty("request_id", requestId)
            add("response", decision)
        })
    }

    private fun write(message: JsonObject) {
        synchronized(writeLock) {
            try {
                process.outputStream.write((message.toString() + "\n").toByteArray(StandardCharsets.UTF_8))
                process.outputStream.flush()
            } catch (exception: IOException) {
                LOG.warn("Could not write to Claude chat for session ${session.sessionId}", exception)
            }
        }
    }

    private fun startThread(name: String, body: () -> Unit) {
        Thread(body, "Claude chat $name ${session.sessionId.take(8)}").apply { isDaemon = true }.start()
    }

    private fun readEvents() {
        process.inputStream.bufferedReader(StandardCharsets.UTF_8).forEachLine { line ->
            try {
                handleEvent(JsonParser.parseString(line).asJsonObject)
            } catch (exception: Exception) {
                LOG.debug("Ignoring a Claude chat line that could not be read: ${line.take(120)}", exception)
            }
        }
        val exitCode = process.waitFor()
        if (!closed) {
            LOG.warn("Claude chat for session ${session.sessionId} exited with code $exitCode")
            listener.onExit(exitCode, synchronized(errorLines) { errorLines.joinToString("\n") })
        }
    }

    private fun drainErrors() {
        process.errorStream.bufferedReader(StandardCharsets.UTF_8).forEachLine { line ->
            synchronized(errorLines) {
                errorLines.addLast(line)
                if (errorLines.size > ERROR_TAIL_LINES) errorLines.removeFirst()
            }
        }
    }

    private fun handleEvent(event: JsonObject) {
        when (event.stringOrNull("type")) {
            "stream_event" -> event.objectOrNull("event")?.let(::handleStreamEvent)
            "assistant" -> {
                reportQuestions(event)
                listener.onBlockCommitted()
            }

            "user" -> listener.onBlockCommitted()
            "control_request" -> handleControlRequest(event)
            "rate_limit_event" -> event.objectOrNull("rate_limit_info")?.let(::rateLimitsFrom)?.let(listener::onRateLimits)
            "prompt_suggestion" -> event.stringOrNull("suggestion")?.takeIf { it.isNotBlank() }?.let(listener::onPromptSuggestion)
            "result" -> {
                textBuffer.setLength(0)
                reportContextWindows(event)
                listener.onTurnFinished(failureOf(event))
            }
        }
    }

    private fun reportQuestions(assistantEvent: JsonObject) {
        val content = assistantEvent.objectOrNull("message")?.get("content")?.takeIf { it.isJsonArray }?.asJsonArray ?: return
        for (element in content) {
            val block = element as? JsonObject ?: continue
            if (block.stringOrNull("type") != "tool_use" || block.stringOrNull("name") != "AskUserQuestion") continue
            val toolUseId = block.stringOrNull("id") ?: continue
            listener.onQuestionAsked(toolUseId, block.objectOrNull("input") ?: JsonObject())
        }
    }

    private fun reportContextWindows(result: JsonObject) {
        contextWindowsFrom(result).forEach { (model, tokens) -> listener.onContextWindow(model, tokens) }
    }

    private fun handleStreamEvent(event: JsonObject) {
        when (event.stringOrNull("type")) {
            "content_block_start" -> handleBlockStart(event.objectOrNull("content_block"))
            "content_block_delta" -> {
                val delta = event.objectOrNull("delta")
                if (delta?.stringOrNull("type") == "text_delta") {
                    textBuffer.append(delta.stringOrNull("text").orEmpty())
                    listener.onTextSoFar(textBuffer.toString())
                }
            }
        }
    }

    private fun handleBlockStart(block: JsonObject?) {
        when (block?.stringOrNull("type")) {
            "text" -> {
                textBuffer.setLength(0)
                listener.onStatus("Writing")
                listener.onTextSoFar("")
            }

            "thinking" -> listener.onStatus("Thinking")
            "tool_use" -> listener.onStatus("Using ${block.stringOrNull("name") ?: "a tool"}")
        }
    }

    private fun handleControlRequest(event: JsonObject) {
        val request = event.objectOrNull("request") ?: return
        if (request.stringOrNull("subtype") != "can_use_tool") return
        val requestId = event.stringOrNull("request_id") ?: return
        val toolName = request.stringOrNull("tool_name") ?: "a tool"
        listener.onPermissionRequest(
            PermissionRequest(
                requestId = requestId,
                toolName = toolName,
                displayName = request.stringOrNull("display_name") ?: toolName,
                description = request.stringOrNull("description"),
                input = request.objectOrNull("input") ?: JsonObject(),
                suggestions = request.get("permission_suggestions")?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray(),
                toolUseId = request.stringOrNull("tool_use_id"),
            ),
        )
    }

    private fun failureOf(result: JsonObject): String? {
        if (result.booleanOrNull("is_error") != true) return null
        return result.stringOrNull("result")?.takeIf { it.isNotBlank() }
            ?: result.stringOrNull("subtype")
            ?: "Claude Code reported an error"
    }
}
