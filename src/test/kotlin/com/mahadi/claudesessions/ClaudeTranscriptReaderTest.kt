package com.mahadi.claudesessions

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO

class ClaudeTranscriptReaderTest {

    private val reader = ClaudeTranscriptReader()

    private fun userLine(uuid: String, content: com.google.gson.JsonElement, parent: String? = null, meta: Boolean = false): String =
        JsonObject().apply {
            addProperty("type", "user")
            addProperty("uuid", uuid)
            parent?.let { addProperty("parentUuid", it) }
            if (meta) addProperty("isMeta", true)
            addProperty("timestamp", "2026-03-04T09:00:00Z")
            add("message", JsonObject().apply {
                addProperty("role", "user")
                add("content", content)
            })
        }.toString()

    private fun text(value: String) = com.google.gson.JsonPrimitive(value)

    private fun pngBase64(): String {
        val output = ByteArrayOutputStream()
        ImageIO.write(BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB), "png", output)
        return Base64.getEncoder().encodeToString(output.toByteArray())
    }

    private fun imageBlock(): JsonObject = JsonObject().apply {
        addProperty("type", "image")
        add("source", JsonObject().apply {
            addProperty("type", "base64")
            addProperty("media_type", "image/png")
            addProperty("data", pngBase64())
        })
    }

    private fun textBlock(value: String): JsonObject = JsonObject().apply {
        addProperty("type", "text")
        addProperty("text", value)
    }

    @Test
    fun `a command run with bang is a Bash call, not something the person said`() {
        val parsed = reader.parseLine(userLine("u1", text("<bash-input> cd /x &amp;&amp; git push origin main</bash-input>")))!!

        val entry = parsed.entries.single()
        assertEquals(EntryKind.TOOL_USE, entry.kind)
        assertEquals("Bash", entry.toolName)
        assertEquals("Bash: cd /x && git push origin main", entry.text)
        assertEquals("cd /x && git push origin main", entry.detail)
        assertEquals("shell:u1", entry.toolUseId)
    }

    @Test
    fun `its output is the result of that call, with the escaping undone`() {
        val parsed = reader.parseLine(
            userLine("u2", text("<bash-stdout>To github.com:x/y.git\n   a..b  main -&gt; main</bash-stdout><bash-stderr></bash-stderr>"), parent = "u1"),
        )!!

        val entry = parsed.entries.single()
        assertEquals(EntryKind.TOOL_RESULT, entry.kind)
        assertEquals("shell:u1", entry.toolUseId)
        assertEquals("To github.com:x/y.git\n   a..b  main -> main", entry.text)
    }

    @Test
    fun `error output is kept after the normal output`() {
        val entry = reader.parseLine(userLine("u2", text("<bash-stdout>ok</bash-stdout><bash-stderr>warning: x</bash-stderr>"), parent = "u1"))!!.entries.single()
        assertEquals("ok\nwarning: x", entry.text)
    }

    @Test
    fun `a command that printed nothing still gets a result`() {
        val entry = reader.parseLine(userLine("u2", text("<bash-stdout></bash-stdout><bash-stderr></bash-stderr>"), parent = "u1"))!!.entries.single()
        assertEquals("(no output)", entry.text)
    }

    @Test
    fun `a pasted image rides on the message's text`() {
        val content = JsonArray().apply {
            add(imageBlock())
            add(textBlock("what colour is this?"))
        }
        val entry = reader.parseLine(userLine("u1", content))!!.entries.single()

        assertEquals(EntryKind.USER, entry.kind)
        assertEquals("what colour is this?", entry.text)
        assertEquals(1, entry.images.size)
        assertEquals("image/png", entry.images.single().mediaType)
        assertNotNull(entry.images.single().preview)
    }

    @Test
    fun `a message of only an image still shows up, with no text`() {
        val entry = reader.parseLine(userLine("u1", JsonArray().apply { add(imageBlock()) }))!!.entries.single()
        assertEquals("", entry.text)
        assertEquals(1, entry.images.size)
    }

    @Test
    fun `the note Claude Code adds about where an image was saved is not shown`() {
        val line = userLine("u2", JsonArray().apply { add(textBlock("[Image: source: /tmp/1.png]")) }, meta = true)
        assertNull(reader.parseLine(line))
    }

    @Test
    fun `a plain message has no images`() {
        assertTrue(reader.parseLine(userLine("u1", text("hello")))!!.entries.single().images.isEmpty())
    }
}
