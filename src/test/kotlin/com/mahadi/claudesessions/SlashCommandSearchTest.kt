package com.mahadi.claudesessions

import org.junit.Assert.assertEquals
import org.junit.Test

class SlashCommandSearchTest {

    private val commands = listOf(
        SlashCommand("clear", "Start a new session with empty context", builtin = true),
        SlashCommand("compact", "Free up context by summarizing the conversation so far", builtin = true),
        SlashCommand("context", "Show current context usage", builtin = true),
        SlashCommand("review", "Review a pull request", aliases = listOf("pr")),
        SlashCommand("code-writing", "Apply the code-writing standard"),
        SlashCommand("superpowers:brainstorming", "You MUST use this before any creative work"),
        SlashCommand("strativ-plugins:verify", "Check the work before it is called done"),
    )

    private fun names(query: String) = SlashCommandSearch.filter(commands, query).map { it.name }

    @Test
    fun `a bare slash lists everything in the order it was given`() {
        assertEquals(commands.map { it.name }, names(""))
    }

    @Test
    fun `the start of a name beats a match inside it, and the given order breaks ties`() {
        assertEquals(listOf("compact", "context", "code-writing"), names("co").take(3))
    }

    @Test
    fun `the whole name comes before names that only start with it`() {
        val withLonger = listOf(SlashCommand("context-extra", "x"), SlashCommand("context", "y"))

        assertEquals(listOf("context", "context-extra"), SlashCommandSearch.filter(withLonger, "context").map { it.name })
    }

    @Test
    fun `a part of a name after a colon or a dash is found by its start`() {
        assertEquals(listOf("superpowers:brainstorming"), names("brain"))
        assertEquals(listOf("code-writing"), names("writing"))
    }

    @Test
    fun `a piece from the middle of a name is found, after the ones that start with it`() {
        assertEquals(listOf("clear"), names("lea"))
    }

    @Test
    fun `an alias finds its command`() {
        assertEquals(listOf("review"), names("pr").take(1))
    }

    @Test
    fun `a word of the description counts from three letters on`() {
        assertEquals(listOf("review"), names("pull"))
        assertEquals("two letters would match nearly everything, so they only look at names", listOf("clear", "compact", "context", "code-writing"), names("c").take(4))
        assertEquals(emptyList<String>(), names("pu"))
    }

    @Test
    fun `case does not matter and nothing matching gives nothing`() {
        assertEquals(names("compact"), names("COMPACT"))
        assertEquals(emptyList<String>(), names("zzz"))
    }
}
