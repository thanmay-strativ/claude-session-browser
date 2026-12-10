package com.mahadi.claudesessions

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs the real `claude` CLI through [ClaudeChatProcess] for two tiny turns, to check the pieces
 * the unit tests cannot: that a brand new session id and the folder name [NewSession] predicts are
 * what Claude Code really writes, that what it writes is what [TranscriptTail] reads back, that a
 * model picked by its full id is accepted, that an image sent the way the input box sends it is
 * seen by the model and stored where the reader looks for it, and that the figures for the line
 * under the box (context window, usage limits) really arrive.
 *
 * Off unless `CLAUDE_LIVE_TEST=1`, because it spends a few tokens on the signed-in account (the usage
 * check spends none):
 * `CLAUDE_LIVE_TEST=1 ./gradlew test --tests '*ClaudeChatProcessLiveTest'`.
 */
class ClaudeChatProcessLiveTest : BasePlatformTestCase() {

    fun testTwoTurnsAreWrittenWhereTheViewWillLookForThem() {
        if (System.getenv("CLAUDE_LIVE_TEST") != "1") return

        val workingDirectory = Files.createTempDirectory("chat-live")
        val session = NewSession.create(workingDirectory.toString())
        val turnFinished = AtomicReference(CountDownLatch(1))
        val turnFailure = AtomicReference<String?>("turn never finished")
        val committedBlocks = AtomicReference(0)
        val exitReport = AtomicReference<String?>(null)
        val contextWindows = AtomicReference<Map<String, Long>>(emptyMap())
        val limitsReports = AtomicReference(0)

        val process = ClaudeChatProcess(
            session,
            ChatOptions(model = "claude-haiku-5-5"),
            object : ChatListener {
                override fun onTextSoFar(text: String) {}

                override fun onStatus(status: String?) {}

                override fun onBlockCommitted() {
                    committedBlocks.updateAndGet { it + 1 }
                }

                override fun onPermissionRequest(request: PermissionRequest) {}

                override fun onTurnFinished(failure: String?) {
                    turnFailure.set(failure)
                    turnFinished.get().countDown()
                }

                override fun onExit(exitCode: Int, errorTail: String) {
                    exitReport.set("exit $exitCode: $errorTail")
                    turnFinished.get().countDown()
                }

                override fun onRateLimits(limits: RateLimits) {
                    limitsReports.updateAndGet { it + 1 }
                }

                override fun onContextWindow(model: String, tokens: Long) {
                    contextWindows.updateAndGet { it + (model to tokens) }
                }
            },
        )

        fun awaitTurn(label: String) {
            assertTrue("No turn finished in time for $label. ${exitReport.get().orEmpty()}", turnFinished.get().await(120, TimeUnit.SECONDS))
            assertNull("Claude reported a failure for $label. ${exitReport.get().orEmpty()}", turnFailure.get())
        }

        try {
            process.start()
            process.send("Reply with exactly the one word: pong")
            awaitTurn("the text turn")

            turnFinished.set(CountDownLatch(1))
            turnFailure.set("turn never finished")
            val red = BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB).apply {
                val canvas = createGraphics()
                canvas.color = Color(220, 20, 20)
                canvas.fillRect(0, 0, 64, 64)
                canvas.dispose()
            }
            process.send(ChatAttachments.contentOf("What single colour fills this image? Reply with one word.", listOf(ChatAttachments.fromImage(red, "Pasted image"))))
            awaitTurn("the image turn")

            val transcript = session.transcriptPath
            assertTrue("Expected Claude Code to write $transcript, the path NewSession predicted", Files.isRegularFile(transcript))

            val entries = TranscriptTail(transcript).poll()?.entries.orEmpty()
            val replies = entries.filter { it.kind == EntryKind.ASSISTANT }.map { it.text }
            assertTrue("Expected a 'pong' reply in $replies", replies.any { it.contains("pong", ignoreCase = true) })
            assertTrue("The model should have seen the red image, replies were $replies", replies.any { it.contains("red", ignoreCase = true) })
            assertTrue("The user's prompt should be in the file too", entries.any { it.kind == EntryKind.USER && it.text.contains("pong") })
            val imageMessage = entries.single { it.kind == EntryKind.USER && it.images.isNotEmpty() }
            assertEquals("What single colour fills this image? Reply with one word.", imageMessage.text)
            assertNotNull("The stored image should be readable as a preview", imageMessage.images.single().preview)
            assertTrue("The process never reported a committed block", committedBlocks.get() > 0)
            assertTrue("Expected a context window for the model, got ${contextWindows.get()}", contextWindows.get().values.any { it > 0 })
            println("LIVE context windows=${contextWindows.get()} rateLimitReports=${limitsReports.get()}")
        } finally {
            process.close()
            removeWhatTheRunLeftBehind(session.transcriptPath.parent)
            runCatching { Files.deleteIfExists(workingDirectory) }
        }
    }

    /**
     * Asks the real `claude` a multiple-choice question and answers it through [ClaudeChatProcess.answer].
     *
     * Off unless `CLAUDE_LIVE_QUESTION_TEST=1` as well, on its own: a question is also offered to any
     * `PreToolUse` hook on `AskUserQuestion` in the account's settings, and one that shows it on screen
     * (a notch or menu bar app) pops a "Which colour do you want?" card each run, then answers or skips
     * it before the panel's own code ever sees the question, so the test fails with "never asked".
     * Run it only on an account without such a hook.
     */
    fun testAQuestionAnsweredFromThePanelReachesClaude() {
        if (System.getenv("CLAUDE_LIVE_TEST") != "1" || System.getenv("CLAUDE_LIVE_QUESTION_TEST") != "1") return

        val workingDirectory = Files.createTempDirectory("chat-live-question")
        val session = NewSession.create(workingDirectory.toString())
        val turnFinished = CountDownLatch(1)
        val turnFailure = AtomicReference<String?>("turn never finished")
        val asked = AtomicReference<AskedQuestion?>(null)
        val exitReport = AtomicReference<String?>(null)
        lateinit var process: ClaudeChatProcess

        process = ClaudeChatProcess(
            session,
            ChatOptions(model = "claude-haiku-5-5"),
            object : ChatListener {
                override fun onTextSoFar(text: String) {}

                override fun onStatus(status: String?) {}

                override fun onBlockCommitted() {}

                override fun onPermissionRequest(request: PermissionRequest) {
                    val question = askedQuestionsOf(request.input).firstOrNull()
                    if (request.toolName != "AskUserQuestion" || question == null) {
                        process.deny(request, "not expected in this test")
                        return
                    }
                    asked.set(question)
                    process.answer(request, mapOf(question.question to question.options.last().label))
                }

                override fun onTurnFinished(failure: String?) {
                    turnFailure.set(failure)
                    turnFinished.countDown()
                }

                override fun onExit(exitCode: Int, errorTail: String) {
                    exitReport.set("exit $exitCode: $errorTail")
                    turnFinished.countDown()
                }
            },
        )

        try {
            process.start()
            process.send("Use the AskUserQuestion tool once to ask me which colour I want, with options Red and Blue. After I answer, say in one short sentence exactly what I chose.")
            assertTrue("No turn finished in time. ${exitReport.get().orEmpty()}", turnFinished.await(150, TimeUnit.SECONDS))
            assertNull("Claude reported a failure. ${exitReport.get().orEmpty()}", turnFailure.get())

            val question = asked.get()
            assertNotNull("Claude never asked a question", question)
            val chosen = question!!.options.last().label
            val entries = TranscriptTail(session.transcriptPath).poll()?.entries.orEmpty()
            val toolResults = entries.filter { it.kind == EntryKind.TOOL_RESULT }.map { it.text }
            assertTrue("Claude should have been told the question was answered with $chosen, results were $toolResults", toolResults.any { it.contains("answered") && it.contains(chosen) })
            val replies = entries.filter { it.kind == EntryKind.ASSISTANT }.map { it.text }
            assertTrue("The reply should name $chosen, replies were $replies", replies.any { it.contains(chosen, ignoreCase = true) })
            println("LIVE question answered: ${question.question} -> $chosen")
        } finally {
            process.close()
            removeWhatTheRunLeftBehind(session.transcriptPath.parent)
            runCatching { Files.deleteIfExists(workingDirectory) }
        }
    }

    fun testTheLimitsCanBeReadWithoutSendingAMessage() {
        if (System.getenv("CLAUDE_LIVE_TEST") != "1") return

        val limits = UsageProbe.readLimits()

        assertNotNull("claude /usage should give the 5h and 7d limits for a subscription login", limits)
        val windows = listOfNotNull(limits?.fiveHour, limits?.sevenDay)
        assertEquals("both windows are expected, got $limits", 2, windows.size)
        windows.forEach { window ->
            assertTrue("a used fraction is between 0 and 1, got ${window.usedFraction}", window.usedFraction in 0.0..1.0)
            assertTrue("a reset time should be ahead of now, got ${window.resetsAtSeconds}", window.resetsAtSeconds > System.currentTimeMillis() / 1000)
        }
        println("LIVE usage probe: $limits")
    }

    /** Claude Code also makes an empty `memory` folder; only a folder this run named is ever removed. */
    private fun removeWhatTheRunLeftBehind(projectFolder: java.nio.file.Path) {
        if (!projectFolder.fileName.toString().contains("chat-live")) return
        projectFolder.toFile().deleteRecursively()
    }
}
