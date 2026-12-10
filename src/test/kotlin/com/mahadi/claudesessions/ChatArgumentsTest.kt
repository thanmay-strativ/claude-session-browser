package com.mahadi.claudesessions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatArgumentsTest {

    @Test
    fun `an existing session is resumed and a new one is created with its id`() {
        val resumed = chatArguments("abc", resume = true, options = ChatOptions())
        val created = chatArguments("abc", resume = false, options = ChatOptions())

        assertEquals(listOf("--resume", "abc"), resumed.windowed(2).first { it.first() == "--resume" })
        assertFalse(resumed.contains("--session-id"))
        assertEquals(listOf("--session-id", "abc"), created.windowed(2).first { it.first() == "--session-id" })
        assertFalse(created.contains("--resume"))
    }

    @Test
    fun `permission questions are always routed to us and options are only passed when chosen`() {
        val defaults = chatArguments("abc", resume = true, options = ChatOptions())
        assertTrue(defaults.containsAll(listOf("--permission-prompt-tool", "stdio", "--verbose", "--include-partial-messages")))
        assertEquals("true", defaults[defaults.indexOf("--prompt-suggestions") + 1])
        assertFalse(defaults.contains("--model"))
        assertFalse(defaults.contains("--permission-mode"))

        val chosen = chatArguments("abc", true, ChatOptions(model = "opus", effort = "high", permissionMode = "plan"))
        assertEquals("opus", chosen[chosen.indexOf("--model") + 1])
        assertEquals("high", chosen[chosen.indexOf("--effort") + 1])
        assertEquals("plan", chosen[chosen.indexOf("--permission-mode") + 1])
    }

    @Test
    fun `the panel tells Claude that some tools only a terminal session has`() {
        val arguments = chatArguments("abc", resume = true, options = ChatOptions())

        val note = arguments[arguments.indexOf("--append-system-prompt") + 1]

        assertEquals(PANEL_NOTE, note)
        assertTrue(note.contains("Open in Terminal"))
        assertFalse("the panel has the Artifact tools now, so the note must not send people away for them", note.contains("Artifact"))
        assertFalse("the note must not contain an em dash", note.contains(Char(0x2014)))
    }

    @Test
    fun `claude is started as an IDE panel so it loads the Artifact tools`() {
        val commandLine = ClaudeBinaryLocator.commandLine(listOf("-p"), System.getProperty("user.home"))

        assertEquals("claude-vscode", commandLine.environment["CLAUDE_CODE_ENTRYPOINT"])
    }

    @Test
    fun `claude in chrome is asked for only when the person has it on`() {
        assertFalse(chatArguments("abc", resume = true, options = ChatOptions()).contains("--chrome"))
        assertTrue(chatArguments("abc", resume = true, options = ChatOptions(), chrome = true).contains("--chrome"))
    }

    @Test
    fun `the chrome setting is read from the account file and anything unclear means off`() {
        val folder = java.nio.file.Files.createTempDirectory("chrome-setting").toFile()
        fun config(content: String?): java.io.File = java.io.File(folder, "${System.nanoTime()}.json").also { file -> content?.let(file::writeText) }

        assertTrue(chromeDefaultEnabled(config("""{"claudeInChromeDefaultEnabled": true, "mcpServers": {}}""")))
        assertFalse(chromeDefaultEnabled(config("""{"claudeInChromeDefaultEnabled": false}""")))
        assertFalse("no setting", chromeDefaultEnabled(config("""{"mcpServers": {}}""")))
        assertFalse("no file", chromeDefaultEnabled(config(null)))
        assertFalse("not json", chromeDefaultEnabled(config("not json at all")))
    }

    @Test
    fun `a project folder is named after its path with every non alphanumeric character as a dash`() {
        assertEquals(
            "-Users-example-Documents-my-app",
            NewSession.encodeProjectFolder("/Users/example/Documents/my-app"),
        )
        assertEquals("-work-my-app-v2-0", NewSession.encodeProjectFolder("/work/my_app.v2.0"))
    }
}
