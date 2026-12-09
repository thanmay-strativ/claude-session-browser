package com.mahadi.claudesessions

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.intellij.openapi.diagnostic.logger
import com.mahadi.claudesessions.model.ClaudeSession
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

private val LOG = logger<ClaudeSessionScanner>()

private const val NEWLINE = '\n'.code.toByte()
private const val CHUNK_BYTES = 1 shl 16
private const val SAVE_INTERVAL_MILLIS = 60_000L

/**
 * What reading a transcript yields, kept so an unchanged file is not read again. [readBytes] is
 * where the last whole line ended: Claude Code only appends to a transcript, so a file that grew
 * is read on from there instead of from the start.
 */
private data class SessionSummary(
    val modifiedMillis: Long,
    val sizeBytes: Long,
    val readBytes: Long,
    val aiTitle: String?,
    val firstPrompt: String?,
    val cwd: String?,
    val gitBranch: String?,
    val model: String?,
    val messageCount: Int,
)

/**
 * Scans the configured session directory (Claude Code's `~/.claude/projects/` unless
 * pointed elsewhere) and reconstructs one [ClaudeSession] per transcript `.jsonl` file.
 * Parsing is line-by-line and defensive: a malformed line or file is skipped rather than
 * aborting the whole scan.
 *
 * Reading every transcript takes seconds (700 of them, 1.5 GB, took 6.7 s), while the list refreshes
 * every few seconds and most files have not changed. So each file's summary is remembered against its
 * modified time and size, a file that grew is read only from where the last read stopped, and with a
 * [cacheFile] the summaries are saved so the next IDE start skips the long first read. A custom title
 * is not part of the summary, since renaming a session does not touch its file.
 */
class ClaudeSessionScanner(
    private val cacheFile: File? = null,
    private val projectsRoot: () -> Path = { Path.of(SessionMetadataStore.sessionRoot()) },
) {

    private val summaries = ConcurrentHashMap<String, SessionSummary>()
    private var loadedCache = false
    private var savedAtMillis = 0L

    @Volatile
    private var changed = false

    /** One scan at a time, so a second window waiting on the first gets its results from memory instead of reading again. */
    @Synchronized
    fun scan(): List<ClaudeSession> {
        loadCache()
        val root = projectsRoot().toFile()
        if (!root.isDirectory) {
            LOG.info("No Claude projects directory at ${root.path}")
            return emptyList()
        }

        val projectDirs = root.listFiles { file -> file.isDirectory } ?: return emptyList()
        val transcripts = projectDirs.flatMap { projectDir ->
            projectDir.listFiles { file -> file.isFile && file.name.endsWith(".jsonl") }.orEmpty().map { projectDir.name to it }
        }
        val sessions = transcripts.parallelStream().map { (encodedDirName, transcript) ->
            try {
                parseSession(encodedDirName, transcript)
            } catch (throwable: Throwable) {
                LOG.warn("Failed to parse session ${transcript.path}", throwable)
                null
            }
        }.toList().filterNotNull()

        val seen = transcripts.mapTo(HashSet()) { (_, transcript) -> transcript.path }
        val rootPrefix = root.path + File.separator
        if (summaries.keys.removeIf { it.startsWith(rootPrefix) && it !in seen }) changed = true
        saveCache()
        return sessions
    }

    private fun parseSession(encodedDirName: String, transcript: File): ClaudeSession? {
        val sessionId = transcript.nameWithoutExtension
        val summary = summaryOf(transcript)

        val resolvedCwd = summary.cwd ?: decodeDirName(encodedDirName)
        val projectName = resolvedCwd.trimEnd('/').substringAfterLast('/')
            .ifEmpty { encodedDirName }

        val title = SessionMetadataStore.customTitle(sessionId)
            ?: summary.aiTitle?.takeIf { it.isNotBlank() }
            ?: summary.firstPrompt?.take(80)
            ?: "(untitled session)"

        return ClaudeSession(
            sessionId = sessionId,
            title = title,
            firstPrompt = summary.firstPrompt.orEmpty(),
            projectPath = resolvedCwd,
            projectName = projectName,
            encodedDirName = encodedDirName,
            transcriptPath = transcript.toPath(),
            lastModifiedMillis = summary.modifiedMillis,
            messageCount = summary.messageCount,
            model = summary.model?.let(::shortenModel),
            gitBranch = summary.gitBranch,
        )
    }

    /** Modified time and size are read before the file is, so a write during the read shows up as a change next time. */
    private fun summaryOf(transcript: File): SessionSummary {
        val modifiedMillis = transcript.lastModified()
        val sizeBytes = transcript.length()
        val known = summaries[transcript.path]
        if (known != null && known.modifiedMillis == modifiedMillis && known.sizeBytes == sizeBytes) return known
        return readSummary(transcript, modifiedMillis, sizeBytes, known).also {
            summaries[transcript.path] = it
            changed = true
        }
    }

    /**
     * Reads on from [earlier] when the file grew and still has a line break where that read stopped,
     * which is what appending leaves. A file that shrank, or changed without growing, was rewritten,
     * so it is read from the start.
     */
    private fun readSummary(transcript: File, modifiedMillis: Long, sizeBytes: Long, earlier: SessionSummary?): SessionSummary {
        val resumable = earlier?.takeIf { it.readBytes in 1 until sizeBytes && byteBefore(transcript, it.readBytes) == NEWLINE }
        val builder = SummaryBuilder(resumable)
        val readBytes = forEachLine(transcript, resumable?.readBytes ?: 0L, builder::add)
        return builder.build(modifiedMillis, sizeBytes, readBytes)
    }

    private fun byteBefore(transcript: File, offset: Long): Byte = RandomAccessFile(transcript, "r").use { file ->
        file.seek(offset - 1)
        file.read().toByte()
    }

    /**
     * Calls [onLine] with each line from byte [start] on and returns where the last whole one ended.
     * A last line with no line break yet is the one Claude Code is still writing, so it is left for the
     * next read, unless [onLine] says it is already a whole entry.
     */
    private fun forEachLine(transcript: File, start: Long, onLine: (String) -> Boolean): Long {
        var lineEnd = start
        var position = start
        val pending = ByteArrayOutputStream()
        Files.newInputStream(transcript.toPath()).use { input ->
            input.skipNBytes(start)
            val chunk = ByteArray(CHUNK_BYTES)
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                var segmentStart = 0
                for (index in 0 until count) {
                    if (chunk[index] != NEWLINE) continue
                    pending.write(chunk, segmentStart, index - segmentStart)
                    onLine(pending.toString(Charsets.UTF_8))
                    pending.reset()
                    segmentStart = index + 1
                    lineEnd = position + index + 1
                }
                pending.write(chunk, segmentStart, count - segmentStart)
                position += count
            }
        }
        if (pending.size() > 0 && onLine(pending.toString(Charsets.UTF_8))) lineEnd = position
        return lineEnd
    }

    private fun loadCache() {
        if (loadedCache) return
        loadedCache = true
        val file = cacheFile?.takeIf { it.isFile } ?: return
        try {
            Gson().fromJson<Map<String, SessionSummary>>(file.readText(), SAVED_SUMMARIES)?.let(summaries::putAll)
        } catch (exception: Exception) {
            LOG.warn("Could not read the saved session list at ${file.path}, so every transcript is read again", exception)
        }
    }

    /**
     * At most once a minute, because a running session changes on every refresh. A saved summary that
     * is behind costs little: its file is read on from where that summary stopped.
     */
    private fun saveCache() {
        val file = cacheFile ?: return
        val now = System.currentTimeMillis()
        if (!changed || now - savedAtMillis < SAVE_INTERVAL_MILLIS) return
        try {
            file.parentFile?.mkdirs()
            val temporary = File(file.parentFile, "${file.name}.tmp")
            temporary.writeText(Gson().toJson(summaries))
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            changed = false
            savedAtMillis = now
        } catch (exception: Exception) {
            LOG.warn("Could not save the session list to ${file.path}", exception)
        }
    }

    private fun shortenModel(rawModel: String): String = when {
        rawModel.contains("opus") -> "opus"
        rawModel.contains("sonnet") -> "sonnet"
        rawModel.contains("haiku") -> "haiku"
        rawModel.contains("fable") -> "fable"
        else -> rawModel
    }

    private fun decodeDirName(encodedDirName: String): String =
        "/" + encodedDirName.removePrefix("-").replace('-', '/')

    companion object {
        private val SAVED_SUMMARIES = object : TypeToken<Map<String, SessionSummary>>() {}.type

        /** The scanner every window shares. The file name carries a version, so a summary that gains a field starts a new file. */
        val shared: ClaudeSessionScanner by lazy {
            ClaudeSessionScanner(File(System.getProperty("user.home"), ".claude-session-browser/session-summaries-v1.json"))
        }
    }
}

/** Folds transcript lines into a [SessionSummary], starting from an earlier one when a grown file is read on. */
private class SummaryBuilder(earlier: SessionSummary?) {
    private var aiTitle = earlier?.aiTitle
    private var firstPrompt = earlier?.firstPrompt
    private var cwd = earlier?.cwd
    private var gitBranch = earlier?.gitBranch
    private var model = earlier?.model
    private var messageCount = earlier?.messageCount ?: 0

    /** False when [rawLine] is not a whole JSON object, such as the half-written last line of a running session. */
    fun add(rawLine: String): Boolean {
        val line = rawLine.trim()
        if (line.isEmpty()) return true
        val entry = try {
            JsonParser.parseString(line).asJsonObject
        } catch (ignored: Exception) {
            return false
        }

        val type = entry.stringOrNull("type")
        if (type == "ai-title") entry.stringOrNull("aiTitle")?.let { aiTitle = it }
        if (type != "user" && type != "assistant") return true
        if (entry.booleanOrNull("isSidechain") == true) return true
        if (entry.booleanOrNull("isMeta") != true) messageCount++

        if (cwd == null) cwd = entry.stringOrNull("cwd")
        if (gitBranch == null) gitBranch = entry.stringOrNull("gitBranch")

        val message = entry.objectOrNull("message")
        if (model == null && type == "assistant") model = message?.stringOrNull("model")
        if (firstPrompt == null && type == "user") {
            val text = extractUserText(message)?.trim()
            if (!text.isNullOrEmpty() && !text.startsWith("<") && !text.contains("command-name")) firstPrompt = text
        }
        return true
    }

    fun build(modifiedMillis: Long, sizeBytes: Long, readBytes: Long) =
        SessionSummary(modifiedMillis, sizeBytes, readBytes, aiTitle, firstPrompt, cwd, gitBranch, model, messageCount)

    private fun extractUserText(message: JsonObject?): String? {
        val content = message?.get("content") ?: return null
        if (content.isJsonPrimitive) return content.asString
        if (content.isJsonArray) {
            val builder = StringBuilder()
            for (element in content.asJsonArray) {
                val block = element as? JsonObject ?: continue
                if (block.stringOrNull("type") == "text") {
                    block.stringOrNull("text")?.let { builder.append(it).append(' ') }
                }
            }
            return builder.toString().ifBlank { null }
        }
        return null
    }
}
