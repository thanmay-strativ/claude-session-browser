package com.mahadi.claudesessions

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.UUID

class ClaudeSessionScannerTest : BasePlatformTestCase() {

    private lateinit var root: Path
    private lateinit var transcript: Path
    private lateinit var scanner: ClaudeSessionScanner

    override fun setUp() {
        super.setUp()
        root = Files.createTempDirectory("scanner-root")
        val projectFolder = Files.createDirectory(root.resolve("-work-app"))
        transcript = projectFolder.resolve("${UUID.randomUUID()}.jsonl")
        scanner = ClaudeSessionScanner { root }
    }

    private fun write(title: String) {
        Files.writeString(
            transcript,
            listOf(
                """{"type":"ai-title","aiTitle":"$title"}""",
                """{"type":"user","cwd":"/work/app","gitBranch":"main","message":{"role":"user","content":"hello there"}}""",
                """{"type":"assistant","message":{"role":"assistant","model":"claude-sonnet-5-5","content":[{"type":"text","text":"hi"}]}}""",
            ).joinToString("\n") + "\n",
        )
    }

    fun testASessionIsSummarisedFromItsTranscript() {
        write("Alpha title")

        val session = scanner.scan().single()

        assertEquals("Alpha title", session.title)
        assertEquals("hello there", session.firstPrompt)
        assertEquals("app", session.projectName)
        assertEquals(2, session.messageCount)
        assertEquals("sonnet", session.model)
        assertEquals("main", session.gitBranch)
    }

    fun testAnUnchangedFileIsNotReadAgainButAChangedOneIs() {
        write("Alpha title")
        val original = Files.getLastModifiedTime(transcript)
        assertEquals("Alpha title", scanner.scan().single().title)

        write("Omega title")
        Files.setLastModifiedTime(transcript, original)
        assertEquals("same size and time means the remembered summary is used", "Alpha title", scanner.scan().single().title)

        Files.setLastModifiedTime(transcript, FileTime.fromMillis(original.toMillis() + 5_000))
        assertEquals("a newer file is read again", "Omega title", scanner.scan().single().title)
    }

    fun testAFileThatIsGoneStopsBeingListed() {
        write("Alpha title")
        assertEquals(1, scanner.scan().size)

        Files.delete(transcript)

        assertTrue(scanner.scan().isEmpty())
    }

    private fun append(text: String) {
        Files.writeString(transcript, text, java.nio.file.StandardOpenOption.APPEND)
        Files.setLastModifiedTime(transcript, FileTime.fromMillis(Files.getLastModifiedTime(transcript).toMillis() + 5_000))
    }

    fun testAGrownFileAddsItsNewLinesToWhatWasAlreadyRead() {
        write("Alpha title")
        assertEquals(2, scanner.scan().single().messageCount)

        append(
            """{"type":"user","cwd":"/elsewhere","message":{"role":"user","content":"second question"}}""" + "\n" +
                """{"type":"ai-title","aiTitle":"Beta title"}""" + "\n",
        )
        val session = scanner.scan().single()

        assertEquals(3, session.messageCount)
        assertEquals("the newest title wins", "Beta title", session.title)
        assertEquals("the first prompt stays the first one", "hello there", session.firstPrompt)
        assertEquals("the first folder stays the first one", "app", session.projectName)
    }

    fun testAHalfWrittenLastLineIsCountedOnceItIsFinished() {
        write("Alpha title")
        append("""{"type":"user","message":{"role":"user",""")
        assertEquals("a line still being written is not counted", 2, scanner.scan().single().messageCount)

        append(""""content":"done"}}""" + "\n")

        assertEquals(3, scanner.scan().single().messageCount)
    }

    fun testAFileThatShrankIsReadFromTheStart() {
        write("Alpha title")
        append("""{"type":"user","message":{"role":"user","content":"more"}}""" + "\n")
        assertEquals(3, scanner.scan().single().messageCount)

        write("Gamma title")
        Files.setLastModifiedTime(transcript, FileTime.fromMillis(System.currentTimeMillis() + 60_000))
        val session = scanner.scan().single()

        assertEquals(2, session.messageCount)
        assertEquals("Gamma title", session.title)
    }

    fun testSavedSummariesLetTheNextStartSkipReading() {
        val cacheFile = Files.createTempDirectory("scanner-cache").resolve("summaries.json").toFile()
        write("Alpha title")
        val original = Files.getLastModifiedTime(transcript)
        assertEquals("Alpha title", ClaudeSessionScanner(cacheFile) { root }.scan().single().title)

        write("Omega title")
        Files.setLastModifiedTime(transcript, original)
        val nextStart = ClaudeSessionScanner(cacheFile) { root }

        assertEquals("a new scanner uses the saved summary of an unchanged file", "Alpha title", nextStart.scan().single().title)
    }
}
