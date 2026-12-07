package com.mahadi.claudesessions.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextArea
import com.mahadi.claudesessions.ChatAttachment
import java.awt.event.KeyEvent

/** Claude Code's guess at what to say next: shown in the empty box, taken with Tab, gone once it is stale. */
class ChatInputBarSuggestionTest : BasePlatformTestCase() {

    private val sent = ArrayList<String>()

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

    private fun newBar(): ChatInputBar = ChatInputBar(object : ChatInputBar.Listener {
        override fun onSend(text: String, attachments: List<ChatAttachment>) {
            sent.add(text)
        }

        override fun onStop() {}

        override fun onOverrideBlock() {}
    })

    private fun areaOf(bar: ChatInputBar): JBTextArea = bar.inputComponent as JBTextArea

    private fun shownInTheEmptyBox(bar: ChatInputBar): String = areaOf(bar).emptyText.text

    private fun press(bar: ChatInputBar, keyCode: Int, modifiers: Int = 0): Boolean {
        val area = areaOf(bar)
        val event = KeyEvent(area, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), modifiers, keyCode, KeyEvent.CHAR_UNDEFINED)
        area.keyListeners.forEach { it.keyPressed(event) }
        return event.isConsumed
    }

    fun testASuggestionIsShownInTheEmptyBoxWithAHintForTheKey() {
        val bar = newBar()

        bar.setSuggestion("run it with a few more test cases")

        assertTrue(shownInTheEmptyBox(bar).contains("run it with a few more test cases"))
        assertTrue(shownInTheEmptyBox(bar).contains("Tab"))
    }

    fun testTabTakesTheSuggestionIntoTheBoxAndLeavesTheCaretAtTheEnd() {
        val bar = newBar()
        bar.setSuggestion("run it with a few more test cases")

        assertTrue("the key is used up, so the box does not also insert a tab", press(bar, KeyEvent.VK_TAB))

        assertEquals("run it with a few more test cases", areaOf(bar).text)
        assertEquals(areaOf(bar).text.length, areaOf(bar).caretPosition)
        assertEquals("Ask Claude to continue…", shownInTheEmptyBox(bar))
    }

    fun testTheRightArrowTakesItToo() {
        val bar = newBar()
        bar.setSuggestion("explain the tradeoff")

        assertTrue(press(bar, KeyEvent.VK_RIGHT))

        assertEquals("explain the tradeoff", areaOf(bar).text)
    }

    fun testTabDoesNothingSpecialWhenThereIsNoSuggestion() {
        val bar = newBar()

        assertFalse(press(bar, KeyEvent.VK_TAB))
        assertEquals("", areaOf(bar).text)
    }

    fun testTabLeavesWhatYouAreTypingAlone() {
        val bar = newBar()
        bar.setSuggestion("explain the tradeoff")
        areaOf(bar).text = "my own words"

        assertFalse(press(bar, KeyEvent.VK_TAB))
        assertEquals("my own words", areaOf(bar).text)
    }

    fun testShiftTabStillMovesFocus() {
        val bar = newBar()
        bar.setSuggestion("explain the tradeoff")

        assertFalse(press(bar, KeyEvent.VK_TAB, KeyEvent.SHIFT_DOWN_MASK))
        assertEquals("", areaOf(bar).text)
    }

    fun testANewTurnWipesTheSuggestionForGood() {
        val bar = newBar()
        bar.setSuggestion("explain the tradeoff")

        bar.setRunning(true, "Working")
        assertFalse("not offered while Claude is working", shownInTheEmptyBox(bar).contains("explain the tradeoff"))
        bar.setRunning(false, null)

        assertFalse("and not back from the last turn once it ends", shownInTheEmptyBox(bar).contains("explain the tradeoff"))
        assertFalse(press(bar, KeyEvent.VK_TAB))
    }

    fun testSendingWipesTheSuggestion() {
        val bar = newBar()
        bar.setSuggestion("explain the tradeoff")
        areaOf(bar).text = "something else"
        val enter = KeyEvent(areaOf(bar), KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0, KeyEvent.VK_ENTER, '\n')
        areaOf(bar).keyListeners.forEach { it.keyPressed(enter) }

        assertEquals(listOf("something else"), sent)
        assertFalse(shownInTheEmptyBox(bar).contains("explain the tradeoff"))
        assertFalse(press(bar, KeyEvent.VK_TAB))
    }

    fun testNothingIsOfferedWhileAnotherWindowHasTheSession() {
        val bar = newBar()
        bar.setBlocked("Active in another window.")

        bar.setSuggestion("explain the tradeoff")

        assertEquals("Active in another window.", shownInTheEmptyBox(bar))
        assertFalse(press(bar, KeyEvent.VK_TAB))
    }

    fun testSuggestionSnapshot() {
        val bar = newBar()
        bar.setSuggestion("run it with a few more test cases")

        SnapshotSupport.render(javax.swing.JPanel(java.awt.BorderLayout()).apply { add(bar, java.awt.BorderLayout.SOUTH) }, 700, 150, "input-suggestion")
    }

    fun testABlankSuggestionClearsTheOldOne() {
        val bar = newBar()
        bar.setSuggestion("explain the tradeoff")

        bar.setSuggestion("   ")

        assertEquals("Ask Claude to continue…", shownInTheEmptyBox(bar))
    }
}
