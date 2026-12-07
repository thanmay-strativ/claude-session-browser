package com.mahadi.claudesessions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class TranscriptTailTest {

    private fun newDirectory(): Path = Files.createTempDirectory("tail-test")

    @Test
    fun `reads tool calls with their ids, diffs, timing and session meta`() {
        val session = TranscriptFixtures.writeSession(newDirectory(), turns = 1)

        val update = TranscriptTail(session.transcriptPath).poll()

        assertNotNull(update)
        val entries = update!!.entries
        val toolUse = entries.first { it.kind == EntryKind.TOOL_USE && it.toolName == "Edit" }
        val toolResult = entries.first { it.kind == EntryKind.TOOL_RESULT && it.toolUseId == toolUse.toolUseId }
        assertEquals("toolu_2", toolUse.toolUseId)
        assertEquals("The file /work/app/src/Retry.kt has been updated.", toolResult.text)
        assertEquals("/work/app/src/Retry.kt", toolUse.edits.single().path)
        assertTrue(toolUse.edits.single().newText.startsWith("val delay = minOf"))
        assertEquals(4200L, entries.first { it.kind == EntryKind.THINKING }.thinkingMillis)
        assertNotNull(entries.first { it.kind == EntryKind.USER }.timestampMillis)
        assertEquals("claude-sonnet-5-5", update.meta.model)
        assertEquals(100_090L + 1_203L, update.meta.contextTokens)
    }

    @Test
    fun `a half-written last line waits for its newline instead of being lost or doubled`() {
        val directory = newDirectory()
        val transcript = directory.resolve("session.jsonl")
        val firstLine = """{"type":"user","message":{"role":"user","content":"first"}}"""
        val secondLine = """{"type":"user","message":{"role":"user","content":"second"}}"""

        Files.writeString(transcript, "$firstLine\n${secondLine.take(30)}")
        val tail = TranscriptTail(transcript)

        assertEquals(listOf("first"), tail.poll()!!.entries.map { it.text })
        assertNull("nothing new is complete yet", tail.poll())

        Files.writeString(transcript, "$firstLine\n$secondLine\n")
        assertEquals(listOf("second"), tail.poll()!!.entries.map { it.text })
        assertNull(tail.poll())
    }

    @Test
    fun `later polls return only what was appended`() {
        val transcript = newDirectory().resolve("session.jsonl")
        val line = { text: String -> """{"type":"user","message":{"role":"user","content":"$text"}}""" + "\n" }
        Files.writeString(transcript, line("one"))
        val tail = TranscriptTail(transcript)
        assertEquals(listOf("one"), tail.poll()!!.entries.map { it.text })

        Files.writeString(transcript, line("one") + line("two") + line("three"))

        assertEquals(listOf("two", "three"), tail.poll()!!.entries.map { it.text })
    }

    @Test
    fun `a file that shrinks is reported as restarted and read again from the top`() {
        val transcript = newDirectory().resolve("session.jsonl")
        val line = { text: String -> """{"type":"user","message":{"role":"user","content":"$text"}}""" + "\n" }
        Files.writeString(transcript, line("old one") + line("old two"))
        val tail = TranscriptTail(transcript)
        tail.poll()

        Files.writeString(transcript, line("new"))
        val update = tail.poll()!!

        assertTrue(update.restarted)
        assertEquals(listOf("new"), update.entries.map { it.text })
    }

    @Test
    fun `a missing file is not an error`() {
        assertNull(TranscriptTail(newDirectory().resolve("not-yet.jsonl")).poll())
    }
}
