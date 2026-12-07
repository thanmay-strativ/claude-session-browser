package com.mahadi.claudesessions

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** What Claude Code's output lines turn into for whoever is listening, without starting a process. */
class ChatEventsTest {

    private class Heard : ChatListener {
        val suggestions = ArrayList<String>()
        val finished = ArrayList<String?>()

        override fun onTextSoFar(text: String) {}

        override fun onStatus(status: String?) {}

        override fun onBlockCommitted() {}

        override fun onPermissionRequest(request: PermissionRequest) {}

        override fun onTurnFinished(failure: String?) {
            finished.add(failure)
        }

        override fun onExit(exitCode: Int, errorTail: String) {}

        override fun onPromptSuggestion(text: String) {
            suggestions.add(text)
        }
    }

    private fun feed(heard: Heard, line: String) {
        val session = TranscriptFixtures.rawSession(Files.createTempDirectory("chat-events"), emptyList())
        val process = ClaudeChatProcess(session, ChatOptions(), heard)
        val handle = ClaudeChatProcess::class.java.getDeclaredMethod("handleEvent", com.google.gson.JsonObject::class.java).apply { isAccessible = true }
        handle.invoke(process, JsonParser.parseString(line).asJsonObject)
    }

    @Test
    fun `a suggested next prompt reaches the listener`() {
        val heard = Heard()

        feed(heard, """{"type":"prompt_suggestion","suggestion":"run it with a few more test cases","uuid":"x","session_id":"y"}""")

        assertEquals(listOf("run it with a few more test cases"), heard.suggestions)
    }

    @Test
    fun `an empty suggestion is not passed on`() {
        val heard = Heard()

        feed(heard, """{"type":"prompt_suggestion","suggestion":"  ","uuid":"x","session_id":"y"}""")
        feed(heard, """{"type":"prompt_suggestion","uuid":"x","session_id":"y"}""")

        assertTrue(heard.suggestions.isEmpty())
    }

    @Test
    fun `an interrupted turn ends with the failure Claude Code names, for the view to decide what to show`() {
        val heard = Heard()

        feed(heard, """{"type":"result","subtype":"error_during_execution","is_error":true,"session_id":"y"}""")

        assertEquals(listOf<String?>("error_during_execution"), heard.finished)
    }
}
