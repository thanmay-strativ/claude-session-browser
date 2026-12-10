package com.mahadi.claudesessions

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Path
import java.time.Instant

/** [COMMAND_OUTPUT] is what a slash command printed (`/context`, `/cost`): Claude Code's own answer, not Claude's. */
enum class EntryKind { USER, ASSISTANT, THINKING, TOOL_USE, TOOL_RESULT, COMMAND_OUTPUT }

/** One changed region of a file, as an Edit, MultiEdit or Write tool call described it. */
data class FileEdit(val path: String, val oldText: String, val newText: String)

data class TranscriptEntry(
    val kind: EntryKind,
    val text: String,
    val toolName: String? = null,
    /** Set when [text] is only the head of a longer result, so the viewer can say so. */
    val truncated: Boolean = false,
    val timestampMillis: Long? = null,
    /** Links a tool call to its result: both carry the same id. */
    val toolUseId: String? = null,
    /** The tool call's full input as readable text, where [text] only has its first line. */
    val detail: String? = null,
    val edits: List<FileEdit> = emptyList(),
    val isError: Boolean = false,
    val thinkingMillis: Long? = null,
    /** Pictures that came with a person's message, as small copies to draw. */
    val images: List<EntryImage> = emptyList(),
) {
    /** A command the person ran themselves with `!`, as opposed to a tool call Claude made. */
    val isShellCommand: Boolean get() = toolUseId?.startsWith(SHELL_ID_PREFIX) == true
}

/** What a transcript says about the session itself, as opposed to any one message. */
data class TranscriptMeta(
    val model: String? = null,
    val permissionMode: String? = null,
    val effort: String? = null,
    /** Tokens the model read on its latest turn: the size of the conversation it was working from. */
    val contextTokens: Long? = null,
) {
    /** Newer values win; a field the newer one does not know keeps its old value. */
    fun mergedWith(newer: TranscriptMeta): TranscriptMeta = TranscriptMeta(
        model = newer.model ?: model,
        permissionMode = newer.permissionMode ?: permissionMode,
        effort = newer.effort ?: effort,
        contextTokens = newer.contextTokens ?: contextTokens,
    )
}

data class ParsedLine(val entries: List<TranscriptEntry>, val meta: TranscriptMeta)

private const val TOOL_RESULT_LIMIT = 4000
private const val DETAIL_LIMIT = 6000
private const val EDIT_LIMIT = 6000
private const val SUMMARY_LIMIT = 200
private const val SHELL_ID_PREFIX = "shell:"
private val ANSI_CODES = Regex("\u001B\\[[0-9;]*[A-Za-z]")

/**
 * The file changes a tool call describes, for tools that change files: Edit and MultiEdit carry the
 * before and after text, Write carries only the new content. Shared with the permission prompt,
 * which shows the same change before it is approved.
 */
internal fun fileEditsOf(toolName: String, input: JsonObject): List<FileEdit> {
    val path = input.stringOrNull("file_path") ?: return emptyList()
    return when (toolName) {
        "Edit" -> listOf(fileEditOf(path, input))
        "MultiEdit" -> (input.get("edits") as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.let { edit -> fileEditOf(path, edit) } }
            .orEmpty()

        "Write" -> listOf(FileEdit(path, "", input.stringOrNull("content").orEmpty().take(EDIT_LIMIT)))
        else -> emptyList()
    }
}

private fun fileEditOf(path: String, edit: JsonObject): FileEdit = FileEdit(
    path = path,
    oldText = edit.stringOrNull("old_string").orEmpty().take(EDIT_LIMIT),
    newText = edit.stringOrNull("new_string").orEmpty().take(EDIT_LIMIT),
)

/**
 * Reads a session transcript `.jsonl` into an ordered, human-readable list of
 * [TranscriptEntry] — the conversation as it would appear on screen. Sidechain
 * (subagent) and injected meta lines are skipped.
 *
 * A line is parsed on its own by [parseLine], so the same code serves a whole file here and a
 * file that is still growing in [TranscriptTail].
 */
class ClaudeTranscriptReader {

    fun read(transcript: Path): List<TranscriptEntry> =
        TranscriptTail(transcript).poll()?.entries ?: emptyList()

    fun parseLine(rawLine: String): ParsedLine? {
        val line = rawLine.trim()
        if (line.isEmpty()) return null
        val json = try {
            JsonParser.parseString(line).asJsonObject
        } catch (exception: Exception) {
            return null
        }
        return when (val type = json.stringOrNull("type")) {
            "user", "assistant" -> parseMessageLine(type, json)
            "system" -> commandOutputOf(json)?.let { ParsedLine(listOf(it), TranscriptMeta()) }
            "attachment" -> queuedPromptOf(json)
            "permission-mode" -> json.stringOrNull("permissionMode")
                ?.let { ParsedLine(emptyList(), TranscriptMeta(permissionMode = it)) }

            else -> null
        }
    }

    private fun parseMessageLine(type: String, json: JsonObject): ParsedLine? {
        if (json.booleanOrNull("isSidechain") == true) return null
        if (json.booleanOrNull("isMeta") == true) return null
        val message = json.objectOrNull("message") ?: return null

        val entries = ArrayList<TranscriptEntry>()
        appendMessage(type, message, json, entries)
        return ParsedLine(entries, metaOf(type, message, json))
    }

    /**
     * A message the person sent while Claude was still working. Claude Code saves it as an
     * `attachment` of type `queued_command`, not as a user message, so it was never shown and the
     * panel's early copy of it stayed at the bottom until the turn ended. Messages from agents and
     * background tasks travel the same way and are left out.
     */
    private fun queuedPromptOf(line: JsonObject): ParsedLine? {
        if (line.booleanOrNull("isSidechain") == true) return null
        val attachment = line.objectOrNull("attachment") ?: return null
        if (attachment.stringOrNull("type") != "queued_command") return null
        if (attachment.stringOrNull("commandMode") != "prompt") return null
        if (attachment.booleanOrNull("isMeta") == true) return null
        val originKind = attachment.objectOrNull("origin")?.stringOrNull("kind")
        if (originKind != null && originKind != "human") return null
        val prompt = attachment.get("prompt") ?: return null

        val entries = ArrayList<TranscriptEntry>()
        appendMessage("user", JsonObject().apply { add("content", prompt) }, line, entries)
        return ParsedLine(entries, TranscriptMeta())
    }

    private fun metaOf(type: String, message: JsonObject, json: JsonObject): TranscriptMeta {
        val usage = message.objectOrNull("usage")
        val contextTokens = usage?.let {
            it.longOrZero("input_tokens") + it.longOrZero("cache_creation_input_tokens") +
                it.longOrZero("cache_read_input_tokens")
        }?.takeIf { it > 0 }
        return TranscriptMeta(
            model = message.stringOrNull("model")?.takeIf { type == "assistant" && !it.startsWith("<") },
            permissionMode = json.stringOrNull("permissionMode"),
            effort = json.stringOrNull("effort"),
            contextTokens = contextTokens,
        )
    }

    private fun appendMessage(type: String, message: JsonObject, line: JsonObject, out: MutableList<TranscriptEntry>) {
        val roleKind = if (type == "user") EntryKind.USER else EntryKind.ASSISTANT
        val timestamp = timestampOf(line)
        val content = message.get("content") ?: return

        if (content.isJsonPrimitive) {
            val text = content.asString.trim()
            val shell = shellEntryOf(text, line, timestamp)
            if (shell != null) {
                out.add(shell)
            } else if (text.isNotEmpty() && !isNoise(text)) {
                out.add(TranscriptEntry(roleKind, text, timestampMillis = timestamp))
            }
            return
        }
        if (!content.isJsonArray) return

        val firstIndex = out.size
        val images = ArrayList<EntryImage>()
        for (element in content.asJsonArray) {
            val block = element as? JsonObject ?: continue
            when (block.stringOrNull("type")) {
                "image" -> imageOf(block)?.let(images::add)

                "text" -> block.stringOrNull("text")?.trim()?.let { text ->
                    val shell = shellEntryOf(text, line, timestamp)
                    if (shell != null) {
                        out.add(shell)
                    } else if (text.isNotEmpty() && !isNoise(text)) {
                        out.add(TranscriptEntry(roleKind, text, timestampMillis = timestamp))
                    }
                }

                "thinking" -> block.stringOrNull("thinking")?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let {
                        val thinkingMillis = line.longOrZero("thinkingDurationMs").takeIf { millis -> millis > 0 }
                        out.add(TranscriptEntry(EntryKind.THINKING, it, timestampMillis = timestamp, thinkingMillis = thinkingMillis))
                    }

                "tool_use" -> out.add(toolUseEntry(block, timestamp))

                "tool_result" -> toolResultEntry(block, timestamp)?.let(out::add)
            }
        }
        if (images.isNotEmpty() && roleKind == EntryKind.USER) attachImages(images, firstIndex, timestamp, out)
    }

    private fun imageOf(block: JsonObject): EntryImage? {
        val source = block.objectOrNull("source") ?: return null
        if (source.stringOrNull("type") != "base64") return null
        val data = source.stringOrNull("data") ?: return null
        return EntryImage(source.stringOrNull("media_type").orEmpty(), ChatAttachments.previewOf(data))
    }

    /** Pictures ride on the message's own text; a message of only pictures gets an entry with no text. */
    private fun attachImages(images: List<EntryImage>, firstIndex: Int, timestamp: Long?, out: MutableList<TranscriptEntry>) {
        val textIndex = (firstIndex until out.size).firstOrNull { out[it].kind == EntryKind.USER }
        if (textIndex != null) {
            out[textIndex] = out[textIndex].copy(images = images)
        } else {
            out.add(TranscriptEntry(EntryKind.USER, "", timestampMillis = timestamp, images = images))
        }
    }

    private fun toolUseEntry(block: JsonObject, timestamp: Long?): TranscriptEntry {
        val name = block.stringOrNull("name") ?: "tool"
        val input = block.get("input") as? JsonObject
        return TranscriptEntry(
            kind = EntryKind.TOOL_USE,
            text = summarizeToolInput(name, input),
            toolName = name,
            timestampMillis = timestamp,
            toolUseId = block.stringOrNull("id"),
            detail = input?.let { toolDetail(name, it) },
            edits = input?.let { fileEditsOf(name, it) } ?: emptyList(),
        )
    }

    private fun toolResultEntry(block: JsonObject, timestamp: Long?): TranscriptEntry? {
        val text = toolResultText(block)
        if (text.isEmpty()) return null
        return TranscriptEntry(
            kind = EntryKind.TOOL_RESULT,
            text = text.take(TOOL_RESULT_LIMIT),
            truncated = text.length > TOOL_RESULT_LIMIT,
            timestampMillis = timestamp,
            toolUseId = block.stringOrNull("tool_use_id"),
            isError = block.booleanOrNull("is_error") == true,
        )
    }

    private fun timestampOf(line: JsonObject): Long? =
        line.stringOrNull("timestamp")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

    /**
     * What a slash command printed. Claude Code saves the command as a user message of tags, and its
     * answer as a separate `system` line of subtype `local_command`, which is not part of the
     * conversation, so without this the answer would never be shown. Terminal colour codes are dropped.
     */
    private fun commandOutputOf(line: JsonObject): TranscriptEntry? {
        if (line.booleanOrNull("isSidechain") == true) return null
        if (line.stringOrNull("subtype") != "local_command") return null
        val content = line.stringOrNull("content") ?: return null
        if (!content.contains("<local-command-std")) return null
        val output = listOf("local-command-stdout", "local-command-stderr")
            .map { ANSI_CODES.replace(shellTagBody(content, it), "").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .ifEmpty { "(no output)" }
        return TranscriptEntry(
            kind = EntryKind.COMMAND_OUTPUT,
            text = output.take(TOOL_RESULT_LIMIT),
            truncated = output.length > TOOL_RESULT_LIMIT,
            timestampMillis = timestampOf(line),
        )
    }

    /**
     * A command the person ran themselves. Claude Code saves it as tagged user messages.
     *
     * With `!` in the terminal it is two of them, the command and then its output, shown as a quiet
     * Bash row with its output rather than as two things "you" said. The output line's parent is the
     * command line, which is how the two find each other again.
     *
     * A slash command is one: the `/mcp` that was typed. It is shown as what the person said.
     */
    private fun shellEntryOf(text: String, line: JsonObject, timestamp: Long?): TranscriptEntry? {
        if (text.startsWith("<command-name>")) {
            val name = unescapeShell(shellTagBody(text, "command-name")).trim()
            val arguments = unescapeShell(shellTagBody(text, "command-args")).trim()
            return TranscriptEntry(EntryKind.USER, "$name $arguments".trim(), timestampMillis = timestamp)
        }
        if (text.startsWith("<bash-input>")) {
            val command = unescapeShell(shellTagBody(text, "bash-input")).trim()
            return TranscriptEntry(
                kind = EntryKind.TOOL_USE,
                text = "Bash: ${command.lineSequence().firstOrNull().orEmpty().take(SUMMARY_LIMIT)}",
                toolName = "Bash",
                timestampMillis = timestamp,
                toolUseId = "$SHELL_ID_PREFIX${line.stringOrNull("uuid")}",
                detail = command.take(DETAIL_LIMIT),
            )
        }
        if (text.startsWith("<bash-stdout>")) {
            val output = listOf("bash-stdout", "bash-stderr")
                .map { unescapeShell(shellTagBody(text, it)).trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
                .ifEmpty { "(no output)" }
            return TranscriptEntry(
                kind = EntryKind.TOOL_RESULT,
                text = output.take(TOOL_RESULT_LIMIT),
                truncated = output.length > TOOL_RESULT_LIMIT,
                timestampMillis = timestamp,
                toolUseId = "$SHELL_ID_PREFIX${line.stringOrNull("parentUuid")}",
            )
        }
        return null
    }

    private fun shellTagBody(text: String, tag: String): String =
        Regex("<$tag>(.*?)</$tag>", RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1).orEmpty()

    /** Claude Code escapes the angle brackets and ampersands in what it stores, so `->` arrives as `-&gt;`. */
    private fun unescapeShell(text: String): String =
        text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")

    private fun isNoise(text: String): Boolean {
        val head = text.trimStart()
        return head.startsWith("<local-command") ||
            head.startsWith("<command-name") ||
            head.startsWith("<command-message") ||
            head.startsWith("<system-reminder") ||
            head.startsWith("Caveat:")
    }

    private fun summarizeToolInput(name: String, input: JsonObject?): String {
        input ?: return name
        val detail = when (name) {
            "Bash" -> input.stringOrNull("command")
            "Read", "Write", "Edit", "MultiEdit", "NotebookEdit" -> input.stringOrNull("file_path")
            "Grep" -> input.stringOrNull("pattern")
            "Glob" -> input.stringOrNull("pattern")
            "Task", "Agent" -> input.stringOrNull("description")
            "WebFetch" -> input.stringOrNull("url")
            "WebSearch" -> input.stringOrNull("query")
            "AskUserQuestion" -> askedQuestionsOf(input).firstOrNull()?.question
            else -> null
        }
        return if (detail.isNullOrBlank()) name else "$name: ${detail.lineSequence().first().take(SUMMARY_LIMIT)}"
    }

    /** A question and its choices as plain lines, so an opened row reads as what was asked. */
    private fun askedQuestionsText(input: JsonObject): String? =
        askedQuestionsOf(input).joinToString("\n\n") { asked ->
            val choices = asked.options.map { option -> "- ${option.label}" + (option.description?.let { ": $it" } ?: "") }
            (listOf(asked.question) + choices).joinToString("\n")
        }.ifBlank { null }

    /** The whole input, readable: a full shell command, a prompt, a checklist, or compact JSON. */
    private fun toolDetail(name: String, input: JsonObject): String? {
        val detail = when (name) {
            "Bash" -> input.stringOrNull("command")
            "Read", "Write", "Edit", "MultiEdit", "NotebookEdit" -> input.stringOrNull("file_path")
            "Grep" -> listOfNotNull(input.stringOrNull("pattern"), input.stringOrNull("path")?.let { "in $it" })
                .joinToString(" ")

            "Glob" -> input.stringOrNull("pattern")
            "Task", "Agent" -> listOfNotNull(input.stringOrNull("description"), input.stringOrNull("prompt"))
                .joinToString("\n\n")

            "WebFetch" -> input.stringOrNull("url")
            "WebSearch" -> input.stringOrNull("query")
            "TodoWrite" -> checklistOf(input.get("todos"))
            "AskUserQuestion" -> askedQuestionsText(input)
            else -> input.takeIf { it.size() > 0 }?.toString()
        }
        return detail?.takeIf { it.isNotBlank() }?.take(DETAIL_LIMIT)
    }

    private fun checklistOf(todos: JsonElement?): String? {
        if (todos == null || !todos.isJsonArray) return null
        return todos.asJsonArray.mapNotNull { item ->
            val todo = item as? JsonObject ?: return@mapNotNull null
            val content = todo.stringOrNull("content") ?: return@mapNotNull null
            val marker = when (todo.stringOrNull("status")) {
                "completed" -> "[x]"
                "in_progress" -> "[~]"
                else -> "[ ]"
            }
            "$marker $content"
        }.joinToString("\n").ifBlank { null }
    }

    private fun toolResultText(block: JsonObject): String {
        val content = block.get("content") ?: return ""
        if (content.isJsonPrimitive) return content.asString.trim()
        if (content.isJsonArray) {
            val builder = StringBuilder()
            for (element in content.asJsonArray) {
                val part = element as? JsonObject ?: continue
                if (part.stringOrNull("type") == "text") part.stringOrNull("text")?.let { builder.append(it).append('\n') }
            }
            return builder.toString().trim()
        }
        return ""
    }
}
