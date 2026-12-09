package com.mahadi.claudesessions

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.logger
import com.intellij.util.concurrency.AppExecutorUtil
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private val LOG = logger<SlashCommandCatalog>()

/** One command of the slash menu: what is typed after the `/`, and what it does. */
internal data class SlashCommand(
    val name: String,
    val description: String,
    val argumentHint: String = "",
    val aliases: List<String> = emptyList(),
    val builtin: Boolean = false,
)

/** What is known about the commands of one project right now. */
internal sealed interface SlashCommandList {

    object Loading : SlashCommandList

    /** Reading them failed at [sinceMillis]; it is tried again after a minute. */
    class Unavailable(val sinceMillis: Long) : SlashCommandList

    class Ready(val commands: List<SlashCommand>) : SlashCommandList
}

/** Which commands match what has been typed after the `/`, best match first. */
internal object SlashCommandSearch {

    private const val MIN_DESCRIPTION_QUERY = 3

    /**
     * The name matches beat the description: the whole name, then its start, then the start of any
     * part of it (`brain` finds `superpowers:brainstorming`), then any piece of it, then an alias,
     * and last a word of the description, which only counts from three letters on or `co` would
     * match nearly every command. Inside one kind of match the order of [commands] is kept.
     */
    fun filter(commands: List<SlashCommand>, query: String): List<SlashCommand> {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return commands
        return commands
            .mapNotNull { command -> rankOf(command, needle)?.let { rank -> rank to command } }
            .sortedBy { (rank, _) -> rank }
            .map { (_, command) -> command }
    }

    private fun rankOf(command: SlashCommand, needle: String): Int? {
        val name = command.name.lowercase()
        return when {
            name == needle -> 0
            name.startsWith(needle) -> 1
            name.split(':', '-').any { part -> part.startsWith(needle) } -> 2
            name.contains(needle) -> 3
            command.aliases.any { alias -> alias.lowercase().contains(needle) } -> 4
            needle.length >= MIN_DESCRIPTION_QUERY && wordsOf(command.description).any { word -> word.startsWith(needle) } -> 5
            else -> null
        }
    }

    private fun wordsOf(text: String): List<String> = text.lowercase().split(' ', ',', '.', '(', ')', ':', '-', '/')
}

/**
 * The commands behind the `/` menu of the reply box.
 *
 * Claude Code lists them, each with a description, when it is started and asked to `initialize`,
 * before any message is sent. A tab has no running process until its first message, so one short
 * `claude -p` is started just to ask, and stopped again once it has answered. The answer is kept for
 * the rest of the IDE session, once for each account folder and project, because the commands
 * (project commands, skills, plugins) differ between them. A command added while the IDE is open
 * shows up after a restart; typing it in full works at once.
 */
internal object SlashCommandCatalog {

    private const val RETRY_AFTER_MILLIS = 60_000L
    private const val TIMEOUT_MILLIS = 30_000L
    private const val REQUEST_ID = "slash-commands"
    private const val DESCRIPTION_LIMIT = 200

    private val PROBE_ARGUMENTS = listOf(
        "-p", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose", "--no-session-persistence",
    )

    /**
     * The commands Claude Code itself marks as terminal-only (the `terminal_slash_commands` of its
     * `init` event). They are in its list, but under `claude -p` they do nothing.
     */
    private val TERMINAL_ONLY = setOf("doctor", "color", "focus", "reload-plugins")

    private val states = ConcurrentHashMap<String, SlashCommandList>()

    /** How the commands are read. A test swaps it so that no real `claude` is started. */
    @Volatile
    internal var loader: (workingDirectory: String) -> List<SlashCommand>? = ::readFromClaude

    internal fun clear() = states.clear()

    /**
     * The commands for [projectPath], or [SlashCommandList.Loading] while they are being read, which
     * this call starts if nobody has. [onLoaded] runs on the UI thread when that read is over, whether
     * it worked or not. Call it on the UI thread.
     */
    fun lookup(projectPath: String?, onLoaded: () -> Unit): SlashCommandList {
        val workingDirectory = projectPath?.takeIf { File(it).isDirectory } ?: System.getProperty("user.home")
        val key = "${SessionMetadataStore.claudeConfigDir().orEmpty()}|$workingDirectory"
        when (val known = states[key]) {
            is SlashCommandList.Ready, is SlashCommandList.Loading -> return known
            is SlashCommandList.Unavailable -> if (System.currentTimeMillis() - known.sinceMillis < RETRY_AFTER_MILLIS) return known
            null -> Unit
        }
        states[key] = SlashCommandList.Loading
        ApplicationManager.getApplication().executeOnPooledThread { load(key, workingDirectory, onLoaded) }
        return SlashCommandList.Loading
    }

    private fun load(key: String, workingDirectory: String, onLoaded: () -> Unit) {
        val commands = try {
            loader(workingDirectory)
        } catch (exception: Exception) {
            LOG.warn("Could not read the slash commands for $workingDirectory", exception)
            null
        }
        states[key] = commands?.let { SlashCommandList.Ready(it) } ?: SlashCommandList.Unavailable(System.currentTimeMillis())
        ApplicationManager.getApplication().invokeLater(onLoaded, ModalityState.any())
    }

    /** The commands in the order the menu shows them: Claude Code's own first, then yours, then those of plugins. */
    internal fun parse(commands: JsonArray): List<SlashCommand> = commands
        .mapNotNull { entry -> (entry as? JsonObject)?.let(::commandOf) }
        .filter { command -> command.name !in TERMINAL_ONLY }
        .sortedWith(compareBy<SlashCommand>({ !it.builtin }, { it.name.contains(':') }, { it.name.lowercase() }))

    private fun commandOf(entry: JsonObject): SlashCommand? {
        val name = entry.stringOrNull("name")?.takeIf { it.isNotBlank() } ?: return null
        val description = entry.stringOrNull("menuDescription")?.takeIf { it.isNotBlank() } ?: entry.stringOrNull("description").orEmpty()
        return SlashCommand(
            name = name,
            description = description.lineSequence().firstOrNull().orEmpty().trim().take(DESCRIPTION_LIMIT),
            argumentHint = entry.stringOrNull("argumentHint").orEmpty(),
            aliases = (entry.get("aliases") as? JsonArray)?.mapNotNull { alias -> alias.takeIf { it.isJsonPrimitive }?.asString }.orEmpty(),
            builtin = entry.booleanOrNull("builtin") == true,
        )
    }

    private fun readFromClaude(workingDirectory: String): List<SlashCommand>? {
        val process = ClaudeBinaryLocator.commandLine(PROBE_ARGUMENTS, workingDirectory).createProcess()
        val watchdog = AppExecutorUtil.getAppScheduledExecutorService().schedule({ process.destroyForcibly() }, TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        try {
            process.outputStream.write((initializeRequest().toString() + "\n").toByteArray(StandardCharsets.UTF_8))
            process.outputStream.flush()
            for (line in process.inputStream.bufferedReader(StandardCharsets.UTF_8).lineSequence()) {
                val answer = answerOf(line) ?: continue
                return (answer.get("commands") as? JsonArray)?.let(::parse)
            }
            LOG.info("claude ended without listing its commands for $workingDirectory")
            return null
        } finally {
            watchdog.cancel(false)
            stop(process)
        }
    }

    /** The payload of the reply to our `initialize` request, or null for any other line. */
    private fun answerOf(line: String): JsonObject? {
        val event = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return null
        if (event.stringOrNull("type") != "control_response") return null
        val response = event.objectOrNull("response") ?: return null
        if (response.stringOrNull("request_id") != REQUEST_ID) return null
        return response.objectOrNull("response") ?: JsonObject()
    }

    private fun initializeRequest(): JsonObject = JsonObject().apply {
        addProperty("type", "control_request")
        addProperty("request_id", REQUEST_ID)
        add("request", JsonObject().apply { addProperty("subtype", "initialize") })
    }

    /** Stdin first so that Claude Code can end tidily and take its helper processes with it, then the process itself. */
    private fun stop(process: Process) {
        runCatching { process.outputStream.close() }
        process.destroy()
        AppExecutorUtil.getAppScheduledExecutorService().schedule(
            { if (process.isAlive) process.destroyForcibly() },
            FORCE_KILL_AFTER_SECONDS,
            TimeUnit.SECONDS,
        )
    }
}
