package com.mahadi.claudesessions.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Color
import javax.imageio.ImageIO
import javax.swing.text.StyleConstants
import javax.swing.text.StyledDocument

/**
 * Text in a styled document paints black unless the run has a colour of its own, whatever the pane's
 * foreground is. That is invisible on a light background and nearly so on a dark one, which is where
 * tool output and commands in the transcript went unreadable.
 */
class CodeTextColourTest : BasePlatformTestCase() {

    fun testTextWithNoColourOfItsOwnTakesThePanesColour() {
        val pane = CodeText(null, "ls -la build", muted = true)
        val document = pane.document as StyledDocument

        val painted = StyleConstants.getForeground(document.getCharacterElement(0).attributes)

        assertEquals(pane.foreground, painted)
        assertFalse("the muted colour is not black", painted == Color.BLACK)
    }

    fun testMutedTextIsPaintedInTheMutedColourAndNotBlack() {
        val pane = CodeText(null, "-rw-r--r--@ 1 mahadi staff 972920 Dec 7 15:14:59 2026 build/distributions/app.zip", muted = true)

        val picture = ImageIO.read(SnapshotSupport.render(pane, 600, 24, "code-text-muted").toFile())

        var darkestChannel = 255
        for (y in 0 until picture.height) {
            for (x in 0 until picture.width) {
                val color = Color(picture.getRGB(x, y))
                darkestChannel = minOf(darkestChannel, color.red, color.green, color.blue)
            }
        }
        assertTrue("the darkest pixel was $darkestChannel, so something was painted black", darkestChannel >= MUTED_FLOOR)
    }

    private companion object {
        const val MUTED_FLOOR = 60
    }
}
