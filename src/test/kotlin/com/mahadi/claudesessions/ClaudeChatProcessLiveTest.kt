package com.mahadi.claudesessions

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs the real `claude` CLI through [ClaudeChatProcess] for one tiny turn, to check the pieces
 * the unit tests cannot: that a brand new session id and the folder name [NewSession] predicts are
 * what Claude Code really writes, and that what it writes is what [TranscriptTail] reads back.
 *
 * Off unless `CLAUDE_LIVE_TEST=1`, because it spends a few tokens on the signed-in account:
 * `CLAUDE_LIVE_TEST=1 ./gradlew test --tests '*ClaudeChatProcessLiveTest'`.
 */
class ClaudeChatProcessLiveTest : BasePlatformTestCase() {

    fun testOneTurnIsWrittenWhereTheViewWillLookForIt() {
        if (System.getenv("CLAUDE_LIVE_TEST") != "1") return

        val workingDirectory = Files.createTempDirectory("chat-live")
        val session = NewSession.create(workingDirectory.toString())
        val finished = CountDownLatch(1)
        val turnFailure = AtomicReference<String?>("turn never finished")
        val committedBlocks = AtomicReference(0)
        val exitReport = AtomicReference<String?>(null)

        val process = ClaudeChatProcess(
            session,
            ChatOptions(model = "haiku"),
            object : ChatListener {
                override fun onTextSoFar(text: String) {}

                override fun onStatus(status: String?) {}

                override fun onBlockCommitted() {
                    committedBlocks.updateAndGet { it + 1 }
                }

                override fun onPermissionRequest(request: PermissionRequest) {}

                override fun onTurnFinished(failure: String?) {
                    turnFailure.set(failure)
                    finished.countDown()
                }

                override fun onExit(exitCode: Int, errorTail: String) {
                    exitReport.set("exit $exitCode: $errorTail")
                    finished.countDown()
                }
            },
        )

        try {
            process.start()
            process.send("Reply with exactly the one word: pong")
            assertTrue("No turn finished in time. ${exitReport.get().orEmpty()}", finished.await(120, TimeUnit.SECONDS))
            assertNull("Claude reported a failure. ${exitReport.get().orEmpty()}", turnFailure.get())

            val transcript = session.transcriptPath
            assertTrue("Expected Claude Code to write $transcript, the path NewSession predicted", Files.isRegularFile(transcript))

            val entries = TranscriptTail(transcript).poll()?.entries.orEmpty()
            val replies = entries.filter { it.kind == EntryKind.ASSISTANT }.map { it.text }
            assertTrue("Expected a 'pong' reply in $replies", replies.any { it.contains("pong", ignoreCase = true) })
            assertTrue("The user's prompt should be in the file too", entries.any { it.kind == EntryKind.USER && it.text.contains("pong") })
            assertTrue("The process never reported a committed block", committedBlocks.get() > 0)
        } finally {
            process.close()
            removeWhatTheRunLeftBehind(session.transcriptPath.parent)
            runCatching { Files.deleteIfExists(workingDirectory) }
        }
    }

    /** Claude Code also makes an empty `memory` folder; only a folder this run named is ever removed. */
    private fun removeWhatTheRunLeftBehind(projectFolder: java.nio.file.Path) {
        if (!projectFolder.fileName.toString().contains("chat-live")) return
        projectFolder.toFile().deleteRecursively()
    }
}
