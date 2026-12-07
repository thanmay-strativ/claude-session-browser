package com.mahadi.claudesessions

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.Base64
import java.util.Random
import javax.imageio.ImageIO

class ChatAttachmentsTest {

    private fun image(width: Int, height: Int): BufferedImage = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).apply {
        val canvas = createGraphics()
        canvas.color = java.awt.Color(220, 20, 20)
        canvas.fillRect(0, 0, width, height)
        canvas.dispose()
    }

    private fun pngBase64(picture: BufferedImage): String {
        val output = ByteArrayOutputStream()
        ImageIO.write(picture, "png", output)
        return Base64.getEncoder().encodeToString(output.toByteArray())
    }

    @Test
    fun `a message with no attachments goes as plain text`() {
        val content = ChatAttachments.contentOf("  hello  ", emptyList())
        assertTrue(content.isJsonPrimitive)
        assertEquals("hello", content.asString)
    }

    @Test
    fun `an image goes first as a base64 block and the text follows`() {
        val picture = ChatAttachments.fromImage(image(40, 30), "Pasted image")
        val blocks = ChatAttachments.contentOf("what colour is this?", listOf(picture)) as JsonArray

        assertEquals(2, blocks.size())
        val imageBlock = blocks[0] as JsonObject
        assertEquals("image", imageBlock["type"].asString)
        val source = imageBlock.getAsJsonObject("source")
        assertEquals("base64", source["type"].asString)
        assertEquals("image/png", source["media_type"].asString)
        assertTrue(Base64.getDecoder().decode(source["data"].asString).contentEquals(picture.bytes))
        val textBlock = blocks[1] as JsonObject
        assertEquals("text", textBlock["type"].asString)
        assertEquals("what colour is this?", textBlock["text"].asString)
    }

    @Test
    fun `an image sent alone has no empty text block, which the API would refuse`() {
        val blocks = ChatAttachments.contentOf("", listOf(ChatAttachments.fromImage(image(8, 8), "Pasted image"))) as JsonArray
        assertEquals(1, blocks.size())
        assertEquals("image", (blocks[0] as JsonObject)["type"].asString)
    }

    @Test
    fun `a file is handed over as an at-path line, spaces and all`() {
        val file = ChatAttachment.FileReference("my notes.txt", "/work dir/my notes.txt")
        assertEquals("look at this\n@/work dir/my notes.txt", ChatAttachments.promptText("look at this", listOf(file)))
        assertEquals("@/work dir/my notes.txt", ChatAttachments.promptText("", listOf(file)))
        assertEquals("@/work dir/my notes.txt", ChatAttachments.contentOf("", listOf(file)).asString)
    }

    @Test
    fun `a large image is scaled to 1568 on its long side and a small copy is kept for the box`() {
        val picture = ChatAttachments.fromImage(image(4000, 2000), "Pasted image")
        val sent = ImageIO.read(ByteArrayInputStream(picture.bytes))
        assertEquals(1568, sent.width)
        assertEquals(784, sent.height)
        assertTrue(picture.preview.width <= 320 && picture.preview.height <= 320)
    }

    @Test
    fun `a small image is sent at its own size`() {
        val sent = ImageIO.read(ByteArrayInputStream(ChatAttachments.fromImage(image(300, 200), "Pasted image").bytes))
        assertEquals(300, sent.width)
        assertEquals(200, sent.height)
    }

    @Test
    fun `an image too detailed to stay small as a png is sent as a jpeg`() {
        val noise = BufferedImage(1600, 1600, BufferedImage.TYPE_INT_RGB)
        val random = Random(7)
        for (x in 0 until noise.width) for (y in 0 until noise.height) noise.setRGB(x, y, random.nextInt(0xFFFFFF))

        val picture = ChatAttachments.fromImage(noise, "Pasted image")

        assertEquals("image/jpeg", picture.mediaType)
        assertTrue("sent ${picture.bytes.size} bytes", picture.bytes.size < 5_000_000)
    }

    @Test
    fun `a preview is read from a transcript's base64 at a small size`() {
        val preview = ChatAttachments.previewOf(pngBase64(image(1000, 600)))
        assertNotNull(preview)
        assertTrue(preview!!.width <= 320 && preview.height <= 320)
    }

    @Test
    fun `a preview cannot be made from something that is not an image`() {
        assertNull(ChatAttachments.previewOf("not base64 at all !!"))
        assertNull(ChatAttachments.previewOf(Base64.getEncoder().encodeToString("plain text".toByteArray())))
    }

    @Test
    fun `a picture file becomes an image, anything else a path`() {
        val directory = Files.createTempDirectory("attach-test")
        val picture = directory.resolve("shot.png").toFile().also { ImageIO.write(image(20, 20), "png", it) }
        val notes = directory.resolve("my notes.txt").toFile().also { it.writeText("hello") }

        assertTrue(ChatAttachments.fromFile(picture) is ChatAttachment.Picture)
        val reference = ChatAttachments.fromFile(notes) as ChatAttachment.FileReference
        assertEquals(notes.absolutePath, reference.path)
        assertTrue("a folder is passed by path too", ChatAttachments.fromFile(directory.toFile()) is ChatAttachment.FileReference)
    }

    @Test
    fun `a file named like a picture that is not one is passed by path`() {
        val fake = Files.createTempDirectory("attach-test").resolve("broken.png").toFile().also { it.writeText("not a png") }
        assertTrue(ChatAttachments.fromFile(fake) is ChatAttachment.FileReference)
    }
}
