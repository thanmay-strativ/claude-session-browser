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
        val questions = ArrayList<Pair<String, com.google.gson.JsonObject>>()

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

        override fun onQuestionAsked(toolUseId: String, input: com.google.gson.JsonObject) {
            questions.add(toolUseId to input)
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
    fun `a question is reported when Claude writes it, with the id its permission request will carry`() {
        val heard = Heard()

        feed(
            heard,
            """{"type":"assistant","message":{"content":[{"type":"text","text":"One question."},
                {"type":"tool_use","id":"toolu_01","name":"AskUserQuestion","input":{"questions":[{"question":"Which colour?"}]}},
                {"type":"tool_use","id":"toolu_02","name":"Bash","input":{"command":"ls"}}]},"session_id":"y"}""",
        )

        assertEquals(listOf("toolu_01"), heard.questions.map { it.first })
        assertEquals("Which colour?", heard.questions.single().second.getAsJsonArray("questions")[0].asJsonObject.get("question").asString)
    }

    @Test
    fun `the permission request for a question carries the tool call id`() {
        val session = TranscriptFixtures.rawSession(Files.createTempDirectory("chat-events"), emptyList())
        val requests = ArrayList<PermissionRequest>()
        val listener = object : ChatListener by Heard() {
            override fun onPermissionRequest(request: PermissionRequest) {
                requests.add(request)
            }
        }
        val process = ClaudeChatProcess(session, ChatOptions(), listener)
        val handle = ClaudeChatProcess::class.java.getDeclaredMethod("handleEvent", com.google.gson.JsonObject::class.java).apply { isAccessible = true }

        handle.invoke(process, JsonParser.parseString("""{"type":"control_request","request_id":"r1","request":{"subtype":"can_use_tool","tool_name":"AskUserQuestion","tool_use_id":"toolu_01","input":{"questions":[]}}}""").asJsonObject)

        assertEquals("toolu_01", requests.single().toolUseId)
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
