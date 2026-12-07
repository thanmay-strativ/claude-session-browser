package com.mahadi.claudesessions.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.mahadi.claudesessions.ChatAttachment
import com.mahadi.claudesessions.ChatAttachments
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import java.nio.file.Files
import javax.imageio.ImageIO
import javax.swing.JTextArea
import javax.swing.TransferHandler

/**
 * Pastes and drops into the real input box the way Swing hands them over, to check that a copied
 * image reaches the listener as an attachment while ordinary text still pastes as text.
 */
class ChatInputBarAttachmentTest : BasePlatformTestCase() {

    private class Sent(val text: String, val attachments: List<ChatAttachment>)

    private val sent = ArrayList<Sent>()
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
            sent.add(Sent(text, attachments))
        }

        override fun onStop() {
            stops++
        }

        override fun onOverrideBlock() {}
    })

    private class Clipboard(private val contents: Map<DataFlavor, Any>) : Transferable {
        override fun getTransferDataFlavors(): Array<DataFlavor> = contents.keys.toTypedArray()

        override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor in contents

        override fun getTransferData(flavor: DataFlavor): Any = contents[flavor] ?: throw UnsupportedFlavorException(flavor)
    }

    private fun image(): BufferedImage = BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB)

    private fun areaOf(bar: ChatInputBar): JTextArea = bar.inputComponent as JTextArea

    private fun paste(bar: ChatInputBar, contents: Transferable): Boolean {
        val area = areaOf(bar)
        return area.transferHandler.importData(TransferHandler.TransferSupport(area, contents))
    }

    private fun pressEnter(bar: ChatInputBar) {
        val area = areaOf(bar)
        val event = KeyEvent(area, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0, KeyEvent.VK_ENTER, '\n')
        area.keyListeners.forEach { it.keyPressed(event) }
    }

    fun testACopiedImageIsAttachedAndSentWithTheMessage() {
        val bar = newBar()

        assertTrue(paste(bar, Clipboard(mapOf(DataFlavor.imageFlavor to image()))))
        areaOf(bar).text = "what colour is this?"
        pressEnter(bar)

        val message = sent.single()
        assertEquals("what colour is this?", message.text)
        val picture = message.attachments.single() as ChatAttachment.Picture
        assertEquals("image/png", picture.mediaType)
        assertEquals("Pasted image", picture.name)
    }

    fun testAnImageAloneCanBeSentAndDoesNotStopARunningTurn() {
        val bar = newBar()
        bar.setRunning(true, "Working")

        paste(bar, Clipboard(mapOf(DataFlavor.imageFlavor to image())))
        pressEnter(bar)

        assertEquals(1, sent.size)
        assertEquals("", sent.single().text)
        assertEquals("sending is not a stop", 0, stops)
    }

    fun testAttachmentsAreClearedOnceSent() {
        val bar = newBar()
        paste(bar, Clipboard(mapOf(DataFlavor.imageFlavor to image())))
        pressEnter(bar)

        areaOf(bar).text = "and now only text"
        pressEnter(bar)

        assertEquals(2, sent.size)
        assertTrue(sent.last().attachments.isEmpty())
    }

    fun testTextBesideAnImageIsPastedAsText() {
        val bar = newBar()
        val clipboard = Clipboard(mapOf(DataFlavor.imageFlavor to image(), DataFlavor.stringFlavor to "from a spreadsheet"))

        assertTrue(paste(bar, clipboard))
        assertEquals("from a spreadsheet", areaOf(bar).text)
        pressEnter(bar)

        assertTrue("the picture of a cell is not what was meant", sent.single().attachments.isEmpty())
    }

    fun testPlainTextStillPastesAsText() {
        val bar = newBar()

        assertTrue(paste(bar, Clipboard(mapOf(DataFlavor.stringFlavor to "just words"))))

        assertEquals("just words", areaOf(bar).text)
    }

    fun testDroppedFilesBecomeAnImageAndAPathReference() {
        val directory = Files.createTempDirectory("drop-test")
        val picture = directory.resolve("shot.png").toFile().also { ImageIO.write(image(), "png", it) }
        val notes = directory.resolve("my notes.txt").toFile().also { it.writeText("hello") }
        val bar = newBar()

        assertTrue(paste(bar, Clipboard(mapOf(DataFlavor.javaFileListFlavor to listOf(picture, notes)))))
        pressEnter(bar)

        val attachments = sent.single().attachments
        assertTrue(attachments[0] is ChatAttachment.Picture)
        assertEquals(notes.absolutePath, (attachments[1] as ChatAttachment.FileReference).path)
    }

    fun testNothingIsAcceptedWhileAnotherWindowHasTheSession() {
        val bar = newBar()
        bar.setBlocked("Active in another window.")
        val area = areaOf(bar)
        val clipboard = Clipboard(mapOf(DataFlavor.imageFlavor to image()))

        assertFalse(area.transferHandler.canImport(TransferHandler.TransferSupport(area, clipboard)))
        assertFalse(paste(bar, clipboard))
    }

    fun testNoMoreThanTheLimitIsKept() {
        val bar = newBar()
        repeat(ChatAttachments.MAX_ATTACHMENTS + 3) { paste(bar, Clipboard(mapOf(DataFlavor.imageFlavor to image()))) }

        pressEnter(bar)

        assertEquals(ChatAttachments.MAX_ATTACHMENTS, sent.single().attachments.size)
    }

    fun testAttachmentSnapshots() {
        val directory = Files.createTempDirectory("snapshot-attach")
        val picture = BufferedImage(160, 100, BufferedImage.TYPE_INT_RGB).apply {
            val canvas = createGraphics()
            canvas.paint = java.awt.GradientPaint(0f, 0f, java.awt.Color(60, 120, 220), 160f, 100f, java.awt.Color(230, 90, 120))
            canvas.fillRect(0, 0, 160, 100)
            canvas.dispose()
        }
        val notes = directory.resolve("quarterly report notes.txt").toFile().also { it.writeText("hello") }
        val bar = newBar()
        bar.setMeta(com.mahadi.claudesessions.TranscriptMeta(model = "claude-sonnet-5-5", effort = "xhigh", permissionMode = "acceptEdits"), "main")

        paste(bar, Clipboard(mapOf(DataFlavor.imageFlavor to picture)))
        paste(bar, Clipboard(mapOf(DataFlavor.javaFileListFlavor to listOf(notes))))
        areaOf(bar).text = "Match this design, and use the notes for the copy."

        SnapshotSupport.render(javax.swing.JPanel(java.awt.BorderLayout()).apply { add(bar, java.awt.BorderLayout.SOUTH) }, 900, 220, "input-attachments")
        SnapshotSupport.render(javax.swing.JPanel(java.awt.BorderLayout()).apply { add(bar, java.awt.BorderLayout.SOUTH) }, 300, 260, "input-attachments-narrow")
    }
}
