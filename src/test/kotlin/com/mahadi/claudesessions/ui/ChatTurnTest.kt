package com.mahadi.claudesessions.ui

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextArea
import com.mahadi.claudesessions.ChatAttachment
import com.mahadi.claudesessions.ChatAttachments
import com.mahadi.claudesessions.ChatListener
import com.mahadi.claudesessions.TranscriptEntry
import com.mahadi.claudesessions.TranscriptFixtures
import com.mahadi.claudesessions.TranscriptTail
import com.mahadi.claudesessions.model.ClaudeSession
import java.awt.Component
import java.awt.Container
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.Base64
import javax.imageio.ImageIO
import javax.swing.text.JTextComponent

/**
 * How the conversation view keeps track of a turn: what you just sent is shown once, a stop is not
 * reported as an error, "working" ends when Claude Code says the turn is over (however many messages
 * went into it), and its guess at your next message reaches the box.
 */
class ChatTurnTest : BasePlatformTestCase() {

    override fun setUp() {
        super.setUp()
        Motion.enabled = false
    }

    override fun tearDown() {
        try {
            Motion.enabled = true
        } finally {
            super.tearDown()
        }
    }

    private fun <T : Component> all(root: Component, type: Class<T>): List<T> {
        val found = ArrayList<T>()
        fun walk(component: Component) {
            if (type.isInstance(component)) found.add(type.cast(component))
            if (component is Container) component.components.forEach(::walk)
        }
        walk(root)
        return found
    }

    private fun pngBase64(): String {
        val output = ByteArrayOutputStream()
        ImageIO.write(BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB), "png", output)
        return Base64.getEncoder().encodeToString(output.toByteArray())
    }

    private fun call(view: TranscriptView, name: String, vararg arguments: Any?) {
        val method = TranscriptView::class.java.declaredMethods.first { it.name == name && it.parameterCount == arguments.size }
        method.isAccessible = true
        method.invoke(view, *arguments)
    }

    private fun turnsInFlight(view: TranscriptView): Int =
        TranscriptView::class.java.getDeclaredField("turnsInFlight").apply { isAccessible = true }.getInt(view)

    private fun inputBar(view: TranscriptView): ChatInputBar = field(view, "inputBar") as ChatInputBar

    private fun chatEvents(view: TranscriptView): ChatListener {
        val type = Class.forName("com.mahadi.claudesessions.ui.TranscriptView\$ChatEvents")
        return type.getDeclaredConstructor(TranscriptView::class.java).apply { isAccessible = true }.newInstance(view) as ChatListener
    }

    private fun idle() = PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

    private fun openView(): TranscriptView {
        val first = """{"type":"user","uuid":"a1","timestamp":"2026-03-04T09:00:00Z","message":{"role":"user","content":"hello"}}"""
        val session = TranscriptFixtures.rawSession(Files.createTempDirectory("chat-turn"), listOf(first))
        val view = TranscriptView(project, session)
        view.setSize(900, 700)
        PlatformTestUtil.waitWithEventsDispatching("Transcript did not finish loading", { view.isLoaded }, 120)
        return view
    }

    private fun messagesSaying(view: TranscriptView, text: String) = all(view, MessageCard::class.java).filter { it.entry.text == text }

    private fun errorNotes(view: TranscriptView) =
        all(view, NoteRow::class.java).filter { note -> all(note, JTextComponent::class.java).any { it.text.contains("Claude reported an error") } }

    /** What the poller does with a new line in the session file, without its check that the tab is on screen. */
    private fun saveToTheSessionFile(view: TranscriptView, line: String) {
        val session = field(view, "session") as ClaudeSession
        Files.writeString(session.transcriptPath, line + "\n", StandardOpenOption.APPEND)
        val update = (field(view, "tail") as TranscriptTail).poll() ?: error("the saved line was not found in ${session.transcriptPath}")
        val renderedType = Class.forName("com.mahadi.claudesessions.ui.RenderedEntry")
        val newRendered = renderedType.declaredConstructors.first().apply { isAccessible = true }
        val blocksFor = TranscriptView::class.java.getDeclaredMethod("blocksFor", TranscriptEntry::class.java).apply { isAccessible = true }
        val rendered = update.entries.map { entry -> newRendered.newInstance(entry, blocksFor.invoke(view, entry)) }
        val applyUpdate = TranscriptView::class.java.declaredMethods.first { it.name == "applyUpdate" }.apply { isAccessible = true }
        applyUpdate.invoke(view, update, rendered)
        idle()
    }

    private fun field(view: TranscriptView, name: String): Any? =
        TranscriptView::class.java.getDeclaredField(name).apply { isAccessible = true }.get(view)

    private fun earlyCopies(view: TranscriptView): Int = (field(view, "pendingPrompts") as Collection<*>).size

    private fun savedUser(text: String) =
        """{"type":"user","uuid":"a2","timestamp":"2026-03-04T09:01:00Z","message":{"role":"user","content":"$text"}}"""

    // -- what you sent is shown once ---------------------------------------------------------------

    fun testASentMessageIsShownOnceWhenItsSavedCopyArrives() {
        val view = openView()
        call(view, "markRunning")
        call(view, "addPendingPrompt", "look at this", emptyList<ChatAttachment>())
        assertEquals("the message shows at once, before it is saved", 1, messagesSaying(view, "look at this").size)

        saveToTheSessionFile(view, savedUser("look at this"))

        assertEquals("the early copy gave way", 0, earlyCopies(view))
        assertEquals(1, messagesSaying(view, "look at this").size)
    }

    fun testASentMessageWithAnImageIsShownOnceWhenItsSavedCopyArrives() {
        val view = openView()
        val picture = ChatAttachments.fromImage(BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB), "Pasted image")
        call(view, "markRunning")
        call(view, "addPendingPrompt", "look at this", listOf(picture))

        saveToTheSessionFile(
            view,
            """{"type":"user","uuid":"a2","timestamp":"2026-03-04T09:01:00Z","message":{"role":"user","content":[{"type":"image","source":{"type":"base64","media_type":"image/png","data":"${pngBase64()}"}},{"type":"text","text":"look at this"}]}}""",
        )

        assertEquals("the early copy gave way", 0, earlyCopies(view))
        assertEquals(1, messagesSaying(view, "look at this").size)
    }

    fun testAnEarlyCopyLeftByAnInterruptedSendDoesNotLeaveATwin() {
        val view = openView()
        call(view, "markRunning")
        call(view, "addPendingPrompt", "look at this", emptyList<ChatAttachment>())
        call(view, "addPendingPrompt", "look at this", emptyList<ChatAttachment>())

        saveToTheSessionFile(view, savedUser("look at this"))

        assertEquals(0, earlyCopies(view))
        assertEquals("one saved message, one card", 1, messagesSaying(view, "look at this").size)
    }

    // -- a stop is not an error -----------------------------------------------------------------------

    fun testStoppingATurnDoesNotReportTheInterruptionAsAnError() {
        val view = openView()
        call(view, "markRunning")

        call(view, "stopTurn")
        call(view, "finishTurn", "error_during_execution")
        idle()

        assertTrue("a stop you asked for is not an error", errorNotes(view).isEmpty())
        assertEquals(0, turnsInFlight(view))
    }

    fun testARealFailureIsStillReported() {
        val view = openView()
        call(view, "markRunning")

        call(view, "finishTurn", "Credit balance is too low")
        idle()

        assertEquals(1, errorNotes(view).size)
    }

    fun testAFailureAfterANewMessageIsReportedEvenIfAnEarlierTurnWasStopped() {
        val view = openView()
        call(view, "markRunning")
        call(view, "stopTurn")
        call(view, "finishTurn", "error_during_execution")
        call(view, "markRunning")

        call(view, "finishTurn", "Credit balance is too low")
        idle()

        assertEquals(1, errorNotes(view).size)
    }

    // -- working ends with the turn, not with a count of messages -----------------------------------------

    fun testTwoMessagesAnsweredByOneResultLeaveNothingRunning() {
        val view = openView()
        call(view, "markRunning")
        call(view, "markRunning")

        call(view, "finishTurn", null)

        assertEquals("Claude Code answers messages sent mid-turn with a single result", 0, turnsInFlight(view))
    }

    fun testAQueuedTurnThatStartsAfterTheResultIsRunningAgain() {
        val view = openView()
        call(view, "markRunning")
        call(view, "finishTurn", null)

        chatEvents(view).onStatus("Thinking")
        idle()

        assertEquals(1, turnsInFlight(view))
    }

    fun testAStatusWithNothingInItDoesNotStartATurn() {
        val view = openView()

        chatEvents(view).onStatus(null)
        idle()

        assertEquals(0, turnsInFlight(view))
    }

    // -- the suggestion reaches the box ---------------------------------------------------------------------

    fun testASuggestionAfterTheTurnIsOfferedInTheBox() {
        val view = openView()

        chatEvents(view).onPromptSuggestion("run it with a few more test cases")
        idle()

        assertTrue((inputBar(view).inputComponent as JBTextArea).emptyText.text.contains("run it with a few more test cases"))
    }

    fun testASuggestionThatArrivesWhileAnotherTurnIsRunningIsNotOffered() {
        val view = openView()
        call(view, "markRunning")

        chatEvents(view).onPromptSuggestion("too late")
        idle()

        assertFalse((inputBar(view).inputComponent as JBTextArea).emptyText.text.contains("too late"))
    }
}
