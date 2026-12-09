package com.mahadi.claudesessions.ui

import com.intellij.openapi.util.SystemInfo
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextArea
import com.mahadi.claudesessions.ChatAttachment
import java.awt.Component
import java.awt.Container
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JLabel

/**
 * While Claude is working, a turn is stopped with Ctrl+C (or Esc). Neither Enter, even on an empty
 * box, nor a click on the round button stops it, so a stray key or click cannot cut a turn short.
 */
class ChatInputBarStopTest : BasePlatformTestCase() {

    private val sent = ArrayList<String>()
    private var stops = 0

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

        override fun onStop() {
            stops++
        }

        override fun onOverrideBlock() {}
    })

    private fun areaOf(bar: ChatInputBar): JBTextArea = bar.inputComponent as JBTextArea

    private fun accentPixelsOnTopEdge(bar: ChatInputBar): Int {
        val picture = java.awt.image.BufferedImage(bar.width, bar.height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val graphics = picture.createGraphics()
        bar.paint(graphics)
        graphics.dispose()
        val accent = Ui.ACCENT
        return (0 until bar.width).count { column ->
            val pixel = java.awt.Color(picture.getRGB(column, 0), true)
            pixel.alpha > 0 && pixel.blue > pixel.red + 40 && pixel.blue > pixel.green + 20 && kotlin.math.abs(pixel.blue - accent.blue) < 60
        }
    }

    fun testALineSlidesAlongTheTopWhileClaudeWorksAndIsGoneAfter() {
        Motion.enabled = true
        val bar = newBar()
        bar.setSize(600, 140)
        bar.doLayout()

        bar.setRunning(true, "Thinking  ·  0:01")
        Thread.sleep(700)
        assertTrue("the working line is on the top edge", accentPixelsOnTopEdge(bar) > 20)

        bar.setRunning(false, null)
        assertEquals("no working line once Claude is done", 0, accentPixelsOnTopEdge(bar))
    }

    private fun press(bar: ChatInputBar, keyCode: Int, modifiers: Int = 0): Boolean {
        val area = areaOf(bar)
        val event = KeyEvent(area, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), modifiers, keyCode, KeyEvent.CHAR_UNDEFINED)
        area.keyListeners.forEach { it.keyPressed(event) }
        return event.isConsumed
    }

    private fun descendants(container: Container): List<Component> =
        container.components.flatMap { child -> listOf(child) + ((child as? Container)?.let(::descendants) ?: emptyList()) }

    private fun roundButtonOf(bar: ChatInputBar): JComponent =
        descendants(bar).first { it.javaClass.simpleName == "SendButton" } as JComponent

    private fun hintOf(bar: ChatInputBar): String =
        descendants(bar).filterIsInstance<JLabel>().map { it.text.orEmpty() }.first { it.contains("Enter to send") }

    private fun click(button: JComponent) {
        button.setSize(40, 40)
        val pressed = MouseEvent(button, MouseEvent.MOUSE_PRESSED, System.currentTimeMillis(), 0, 10, 10, 1, false, MouseEvent.BUTTON1)
        val released = MouseEvent(button, MouseEvent.MOUSE_RELEASED, System.currentTimeMillis(), 0, 10, 10, 1, false, MouseEvent.BUTTON1)
        button.mouseListeners.forEach { it.mousePressed(pressed) }
        button.mouseListeners.forEach { it.mouseReleased(released) }
    }

    fun testEnterOnAnEmptyBoxWhileWorkingDoesNotStop() {
        val bar = newBar()
        bar.setRunning(true, "Working")

        val used = press(bar, KeyEvent.VK_ENTER)

        assertTrue("the key is used up, so the box does not also add a line", used)
        assertEquals(0, stops)
        assertTrue(sent.isEmpty())
        assertEquals("", areaOf(bar).text)
    }

    fun testCtrlCStopsATurnThatIsRunning() {
        val bar = newBar()
        bar.setRunning(true, "Working")

        val used = press(bar, KeyEvent.VK_C, KeyEvent.CTRL_DOWN_MASK)

        assertTrue(used)
        assertEquals(1, stops)
    }

    fun testCtrlCDoesNothingWhenNothingIsRunning() {
        val bar = newBar()

        val used = press(bar, KeyEvent.VK_C, KeyEvent.CTRL_DOWN_MASK)

        assertFalse("with nothing to stop, the key is left alone", used)
        assertEquals(0, stops)
    }

    fun testOtherCombinationsWithCAreNotStop() {
        val bar = newBar()
        bar.setRunning(true, "Working")

        assertFalse(press(bar, KeyEvent.VK_C))
        assertFalse(press(bar, KeyEvent.VK_C, KeyEvent.META_DOWN_MASK))
        assertFalse(press(bar, KeyEvent.VK_C, KeyEvent.CTRL_DOWN_MASK or KeyEvent.SHIFT_DOWN_MASK))
        assertEquals(0, stops)
    }

    fun testCtrlCWithTextSelectedIsCopyOffTheMacAndStopOnIt() {
        val bar = newBar()
        bar.setRunning(true, "Working")
        areaOf(bar).text = "copy me"
        areaOf(bar).selectAll()

        press(bar, KeyEvent.VK_C, KeyEvent.CTRL_DOWN_MASK)

        assertEquals(if (SystemInfo.isMac) 1 else 0, stops)
    }

    fun testEscapeStillStops() {
        val bar = newBar()
        bar.setRunning(true, "Working")

        assertTrue(press(bar, KeyEvent.VK_ESCAPE))

        assertEquals(1, stops)
    }

    fun testClickingTheRoundButtonWhileWorkingWithNothingTypedDoesNotStop() {
        val bar = newBar()
        bar.setRunning(true, "Working")

        click(roundButtonOf(bar))

        assertEquals("the button only sends, so a click cannot stop a turn", 0, stops)
        assertTrue(sent.isEmpty())
    }

    fun testClickingTheButtonWithTextTypedSendsAndDoesNotStop() {
        val bar = newBar()
        bar.setRunning(true, "Working")
        areaOf(bar).text = "one more thing"

        click(roundButtonOf(bar))

        assertEquals(listOf("one more thing"), sent)
        assertEquals(0, stops)
    }

    fun testTheButtonKeepsItsSendTooltipWhileWorking() {
        val bar = newBar()
        val button = roundButtonOf(bar)

        bar.setRunning(true, "Working")

        assertEquals("Send (Enter)", button.toolTipText)
    }

    fun testTheHintUnderTheBoxSaysHowToStopOnlyWhileWorking() {
        val bar = newBar()
        assertFalse(hintOf(bar).contains("Ctrl+C"))

        bar.setRunning(true, "Working")
        assertTrue(hintOf(bar).contains("Ctrl+C to stop"))

        bar.setRunning(false, null)
        assertFalse(hintOf(bar).contains("Ctrl+C"))
    }
}
