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

    private fun systemLine(subtype: String, content: String, parent: String? = null): String =
        JsonObject().apply {
            addProperty("type", "system")
            addProperty("subtype", subtype)
            addProperty("uuid", "s1")
            parent?.let { addProperty("parentUuid", it) }
            addProperty("timestamp", "2026-03-04T09:00:05Z")
            addProperty("content", content)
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

    @Test
    fun `a typed slash command is shown as what the person said`() {
        val typed = "<command-name>/model</command-name>\n<command-message>model</command-message>\n<command-args>sonnet</command-args>"
        val entry = reader.parseLine(userLine("c1", text(typed)))!!.entries.single()

        assertEquals(EntryKind.USER, entry.kind)
        assertEquals("/model sonnet", entry.text)
    }

    @Test
    fun `a slash command without arguments has no trailing space, also inside a text block`() {
        val typed = "<command-name>/mcp</command-name>\n<command-message>mcp</command-message>\n<command-args></command-args>"
        val entry = reader.parseLine(userLine("c1", JsonArray().apply { add(textBlock(typed)) }))!!.entries.single()

        assertEquals("/mcp", entry.text)
    }

    @Test
    fun `what a slash command printed is its own entry, without the tags or terminal colours`() {
        val printed = "<local-command-stdout>Kept model as \u001B[1mSonnet 5\u001B[22m</local-command-stdout>"
        val entry = reader.parseLine(systemLine("local_command", printed, parent = "c1"))!!.entries.single()

        assertEquals(EntryKind.COMMAND_OUTPUT, entry.kind)
        assertEquals("Kept model as Sonnet 5", entry.text)
    }

    @Test
    fun `a command that printed an error shows it, and one that printed nothing says so`() {
        val failed = reader.parseLine(systemLine("local_command", "<local-command-stderr>Unknown command: /nope</local-command-stderr>"))!!.entries.single()
        val silent = reader.parseLine(systemLine("local_command", "<local-command-stdout></local-command-stdout>"))!!.entries.single()

        assertEquals("Unknown command: /nope", failed.text)
        assertEquals("(no output)", silent.text)
    }

    private fun queuedLine(prompt: com.google.gson.JsonElement, originKind: String? = null): String =
        JsonObject().apply {
            addProperty("type", "attachment")
            addProperty("timestamp", "2026-03-04T09:00:07Z")
            add("attachment", JsonObject().apply {
                addProperty("type", "queued_command")
                add("prompt", prompt)
                addProperty("commandMode", "prompt")
                originKind?.let { kind -> add("origin", JsonObject().apply { addProperty("kind", kind) }) }
            })
        }.toString()

    @Test
    fun `a message sent while Claude was working is shown as what the person said`() {
        val withPicture = JsonArray().apply {
            add(imageBlock())
            add(textBlock("those upper sections take so much space"))
        }
        val entry = reader.parseLine(queuedLine(withPicture))!!.entries.single()

        assertEquals(EntryKind.USER, entry.kind)
        assertEquals("those upper sections take so much space", entry.text)
        assertEquals(1, entry.images.size)
        assertEquals("push and release", reader.parseLine(queuedLine(text("push and release"), originKind = "human"))!!.entries.single().text)
    }

    @Test
    fun `a background task's message is not something the person said`() {
        assertNull(reader.parseLine(queuedLine(text("<task-notification>done</task-notification>"), originKind = "task-notification")))
    }

    @Test
    fun `a question Claude asked reads as the question, with its choices when the row is opened`() {
        val input = com.google.gson.JsonParser.parseString(
            """{"questions":[{"question":"Which colour?","header":"Colour","multiSelect":false,
                "options":[{"label":"Red","description":"Choose red."},{"label":"Blue"}]}]}""",
        ).asJsonObject
        val block = JsonObject().apply {
            addProperty("type", "tool_use")
            addProperty("id", "toolu_q")
            addProperty("name", "AskUserQuestion")
            add("input", input)
        }
        val line = JsonObject().apply {
            addProperty("type", "assistant")
            addProperty("timestamp", "2026-03-04T09:00:09Z")
            add("message", JsonObject().apply { add("content", JsonArray().apply { add(block) }) })
        }.toString()

        val entry = reader.parseLine(line)!!.entries.single()

        assertEquals("AskUserQuestion: Which colour?", entry.text)
        assertEquals("Which colour?\n- Red: Choose red.\n- Blue", entry.detail)
    }

    @Test
    fun `other system lines are not part of the conversation`() {
        assertNull(reader.parseLine(systemLine("stop_hook_summary", "hooks ran")))
        assertNull(reader.parseLine(systemLine("local_command", "something that is not command output")))
    }
}
