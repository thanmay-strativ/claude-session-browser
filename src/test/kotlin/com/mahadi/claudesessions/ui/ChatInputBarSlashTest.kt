package com.mahadi.claudesessions.ui

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextArea
import com.mahadi.claudesessions.ChatAttachment
import com.mahadi.claudesessions.SlashCommand
import com.mahadi.claudesessions.SlashCommandCatalog
import java.awt.event.InputEvent
import java.awt.event.KeyEvent

/**
 * The `/` menu as the reply box drives it: it opens for a command being typed and for nothing else,
 * its keys come before the box's own, and it never gets in the way of sending or stopping.
 */
class ChatInputBarSlashTest : BasePlatformTestCase() {

    private val sent = ArrayList<String>()
    private var stops = 0
    private val originalLoader = SlashCommandCatalog.loader

    private val commands = listOf(
        SlashCommand("clear", "Start a new session with empty context", builtin = true),
        SlashCommand("compact", "Free up context by summarizing the conversation so far", builtin = true),
        SlashCommand("context", "Show current context usage", builtin = true),
    )

    override fun setUp() {
        super.setUp()
        Motion.enabled = false
        SlashCommandCatalog.clear()
        SlashCommandCatalog.loader = { commands }
    }

    override fun tearDown() {
        try {
            Motion.enabled = true
            SlashCommandCatalog.loader = originalLoader
            SlashCommandCatalog.clear()
        } finally {
            super.tearDown()
        }
    }

    private fun newBar(): ChatInputBar = ChatInputBar(object : ChatInputBar.Listener {
        override fun onSend(text: String, attachments: List<ChatAttachment>) {
            sent.add(text)
        }

        override fun onStop() {
            stops++
        }

        override fun onOverrideBlock() {}
    })

    private fun areaOf(bar: ChatInputBar): JBTextArea = bar.inputComponent as JBTextArea

    private fun press(bar: ChatInputBar, keyCode: Int, modifiers: Int = 0): Boolean {
        val area = areaOf(bar)
        val event = KeyEvent(area, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), modifiers, keyCode, KeyEvent.CHAR_UNDEFINED)
        area.keyListeners.forEach { it.keyPressed(event) }
        return event.isConsumed
    }

    /** What typing does to the box: sets its text from outside, which is not the box's own doing, and waits for the commands. */
    private fun type(bar: ChatInputBar, text: String) {
        areaOf(bar).text = text
        if (slashQueryOf(text) != null) {
            PlatformTestUtil.waitWithEventsDispatching("The commands never arrived", { bar.slashPanel.shownLines.contains("compact") || bar.slashPanel.shownLines.any { it.startsWith("No command") } }, 10)
        }
    }

    // -- when it opens -----------------------------------------------------------------------------------------

    fun testTypingASlashOpensTheMenuWithEveryCommand() {
        val bar = newBar()

        type(bar, "/")

        assertTrue(bar.slashPanel.isActive)
        assertEquals(commands.map { it.name }, bar.slashPanel.shownLines)
    }

    fun testWhileTheCommandsLoadTheMenuSaysSo() {
        val bar = newBar()

        areaOf(bar).text = "/"

        assertEquals(listOf("Loading commands…"), bar.slashPanel.shownLines)
    }

    fun testMoreTypingNarrowsItAndASpaceOrOrdinaryTextClosesIt() {
        val bar = newBar()
        type(bar, "/co")
        assertEquals(listOf("compact", "context"), bar.slashPanel.shownLines)

        areaOf(bar).text = "/compact now"
        assertFalse("the arguments are the person's own", bar.slashPanel.isActive)

        areaOf(bar).text = "hello"
        assertFalse(bar.slashPanel.isActive)
    }

    fun testAnEarlierMessageThatIsACommandDoesNotOpenTheMenu() {
        val bar = newBar()
        bar.setHistory(listOf("/context"))

        press(bar, KeyEvent.VK_UP)

        assertEquals("/context", areaOf(bar).text)
        assertFalse("recalling is not typing", bar.slashPanel.isActive)
    }

    // -- taking a command --------------------------------------------------------------------------------------

    fun testEnterCompletesTheHighlightedCommandInsteadOfSendingHalfOfIt() {
        val bar = newBar()
        type(bar, "/co")

        assertTrue(press(bar, KeyEvent.VK_ENTER))

        assertEquals("/compact ", areaOf(bar).text)
        assertTrue("nothing was sent", sent.isEmpty())
        assertFalse(bar.slashPanel.isActive)
        assertEquals("the caret is after the space, ready for arguments", "/compact ".length, areaOf(bar).caretPosition)
    }

    fun testTheArrowsChooseAndTabCompletes() {
        val bar = newBar()
        type(bar, "/co")

        assertTrue(press(bar, KeyEvent.VK_DOWN))
        assertTrue(press(bar, KeyEvent.VK_TAB))

        assertEquals("/context ", areaOf(bar).text)
        assertTrue(sent.isEmpty())
    }

    fun testEnterSendsACommandThatIsAlreadyTypedInFull() {
        val bar = newBar()
        type(bar, "/compact")

        press(bar, KeyEvent.VK_ENTER)

        assertEquals(listOf("/compact"), sent)
        assertFalse(bar.slashPanel.isActive)
    }

    fun testACompletedCommandIsSentWithTheNextEnter() {
        val bar = newBar()
        type(bar, "/co")
        press(bar, KeyEvent.VK_ENTER)

        press(bar, KeyEvent.VK_ENTER)

        assertEquals(listOf("/compact"), sent)
    }

    fun testEnterSendsWhatWasTypedWhenNoCommandMatches() {
        val bar = newBar()
        type(bar, "/nope")

        press(bar, KeyEvent.VK_ENTER)

        assertEquals("Claude Code answers an unknown command itself", listOf("/nope"), sent)
    }

    fun testShiftEnterStillMakesANewLine() {
        val bar = newBar()
        type(bar, "/co")

        press(bar, KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK)

        assertEquals("/co\n", areaOf(bar).text)
        assertTrue(sent.isEmpty())
        assertFalse("a second line is no longer a command being typed", bar.slashPanel.isActive)
    }

    // -- Esc and the turn that is running ----------------------------------------------------------------------

    fun testEscClosesTheMenuFirstAndOnlyThenStopsARunningTurn() {
        val bar = newBar()
        bar.setRunning(true, "Working")
        type(bar, "/co")

        assertTrue(press(bar, KeyEvent.VK_ESCAPE))
        assertEquals("the first Esc only closed the menu", 0, stops)
        assertFalse(bar.slashPanel.isActive)

        press(bar, KeyEvent.VK_ESCAPE)
        assertEquals("the second one stops the turn", 1, stops)
    }

    fun testTypingAgainAfterEscOpensTheMenuAgain() {
        val bar = newBar()
        type(bar, "/co")
        press(bar, KeyEvent.VK_ESCAPE)

        type(bar, "/com")

        assertTrue(bar.slashPanel.isActive)
        assertEquals(listOf("compact"), bar.slashPanel.shownLines)
    }

    // -- when the commands cannot be had -----------------------------------------------------------------------

    fun testWhenTheCommandsCannotBeReadTypingAndSendingStillWork() {
        SlashCommandCatalog.loader = { null }
        val bar = newBar()
        areaOf(bar).text = "/compact"
        PlatformTestUtil.waitWithEventsDispatching("The failure was never reported", { bar.slashPanel.shownLines.any { it.contains("Could not read") } }, 10)

        press(bar, KeyEvent.VK_ENTER)

        assertEquals(listOf("/compact"), sent)
    }
}
