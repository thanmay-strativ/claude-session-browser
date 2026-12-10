package com.mahadi.claudesessions

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AskedQuestionsTest {

    private fun input(json: String) = JsonParser.parseString(json).asJsonObject

    private val realShape = """
        {"questions":[
          {"question":"Which date picker?","header":"Date picker","multiSelect":false,
           "options":[{"label":"Projects calendar (Recommended)","description":"Pick any day."},
                      {"label":"Month only","description":"Keep the month grid."}]},
          {"question":"Which parts?","header":"Parts","multiSelect":true,
           "options":[{"label":"Royalty tab"},{"label":"Terms dialog","description":""}]}
        ]}
    """

    @Test
    fun `a question is read with its heading, choices and whether several may be picked`() {
        val questions = askedQuestionsOf(input(realShape))

        assertEquals(2, questions.size)
        assertEquals("Which date picker?", questions[0].question)
        assertEquals("Date picker", questions[0].header)
        assertFalse(questions[0].multiSelect)
        assertEquals(listOf("Projects calendar (Recommended)", "Month only"), questions[0].options.map { it.label })
        assertEquals("Pick any day.", questions[0].options[0].description)
        assertTrue(questions[1].multiSelect)
        assertNull("an empty description is no description", questions[1].options[1].description)
    }

    @Test
    fun `anything that is not a readable question is left out so the caller can fall back`() {
        assertTrue(askedQuestionsOf(input("{}")).isEmpty())
        assertTrue(askedQuestionsOf(input("""{"questions":"nope"}""")).isEmpty())
        assertTrue(askedQuestionsOf(input("""{"questions":[{"header":"No question text"},42,{"question":"  "}]}""")).isEmpty())

        val partly = askedQuestionsOf(input("""{"questions":[{"question":"Ok?","options":[{"label":"Yes"},{"description":"no label"},7]}]}"""))
        assertEquals(listOf("Yes"), partly.single().options.map { it.label })
    }

    @Test
    fun `the answer goes back as the same input plus answers keyed by the question text`() {
        val original = input(realShape)
        val updated = inputWithAnswers(original, mapOf("Which date picker?" to "Month only", "Which parts?" to "Royalty tab, Terms dialog"))

        assertEquals("Month only", updated.getAsJsonObject("answers").get("Which date picker?").asString)
        assertEquals("Royalty tab, Terms dialog", updated.getAsJsonObject("answers").get("Which parts?").asString)
        assertEquals("the questions travel back unchanged", original.get("questions"), updated.get("questions"))
        assertFalse("the request's own input is not changed", original.has("answers"))
    }
}
