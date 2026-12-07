package com.mahadi.claudesessions

import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Path

private const val CHUNK_BYTES = 4 * 1024 * 1024
private const val NEWLINE: Byte = '\n'.code.toByte()

/**
 * What [TranscriptTail.poll] found.
 *
 * [restarted] means the file shrank, so what came before is no longer true and the caller should
 * throw away what it has shown and treat [entries] as the whole conversation again.
 */
data class TailUpdate(
    val entries: List<TranscriptEntry>,
    val meta: TranscriptMeta,
    val restarted: Boolean,
)

/**
 * Follows a transcript that is still being written.
 *
 * Claude Code appends one JSON object per line, so everything already read stays valid and only
 * the new bytes need parsing. The one trap is the last line: a read can land halfway through a
 * write, so only complete lines (those ending in a newline) are consumed, and a partial line
 * waits in [carry] for the rest of it.
 *
 * Not thread-safe: one caller polls at a time.
 */
class TranscriptTail(
    private val transcript: Path,
    private val reader: ClaudeTranscriptReader = ClaudeTranscriptReader(),
) {

    private var offset = 0L
    private var carry = ByteArray(0)

    /** Everything appended since the last call, or null when the file is missing or unchanged. */
    fun poll(): TailUpdate? {
        val file = transcript.toFile()
        if (!file.isFile) return null

        val length = file.length()
        val restarted = length < offset
        if (restarted) {
            offset = 0
            carry = ByteArray(0)
        }
        if (length == offset && !restarted) return null

        val entries = ArrayList<TranscriptEntry>()
        var meta = TranscriptMeta()
        RandomAccessFile(file, "r").use { handle ->
            handle.seek(offset)
            while (offset < length) {
                val chunk = ByteArray(minOf(CHUNK_BYTES.toLong(), length - offset).toInt())
                handle.readFully(chunk)
                offset += chunk.size
                val pending = carry + chunk
                val lastNewline = pending.lastIndexOf(NEWLINE)
                if (lastNewline < 0) {
                    carry = pending
                    continue
                }
                carry = pending.copyOfRange(lastNewline + 1, pending.size)
                val complete = String(pending, 0, lastNewline, StandardCharsets.UTF_8)
                for (line in complete.split('\n')) {
                    val parsed = reader.parseLine(line) ?: continue
                    entries.addAll(parsed.entries)
                    meta = meta.mergedWith(parsed.meta)
                }
            }
        }
        return TailUpdate(entries, meta, restarted)
    }
}
