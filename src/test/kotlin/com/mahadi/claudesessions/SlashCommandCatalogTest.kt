package com.mahadi.claudesessions

import com.google.gson.JsonParser
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SlashCommandCatalogTest : BasePlatformTestCase() {

    private val originalLoader = SlashCommandCatalog.loader

    override fun setUp() {
        super.setUp()
        SlashCommandCatalog.clear()
    }

    override fun tearDown() {
        try {
            SlashCommandCatalog.loader = originalLoader
            SlashCommandCatalog.clear()
        } finally {
            super.tearDown()
        }
    }

    private fun folder(): String = Files.createTempDirectory("slash-catalog").toString()

    private fun waitFor(finished: AtomicInteger) =
        PlatformTestUtil.waitWithEventsDispatching("The commands were not read", { finished.get() > 0 }, 10)

    // -- reading Claude Code's answer -------------------------------------------------------------------------

    fun testTheAnswerBecomesCommandsWithTheirDescriptionHintAndAliases() {
        val answer = JsonParser.parseString(
            """[
              {"name":"compact","description":"Free up context","argumentHint":"<what to keep>","builtin":true},
              {"name":"context","description":"Long text\nsecond line","menuDescription":"Show context usage","argumentHint":"","builtin":true},
              {"name":"animate","description":"Build an animation","argumentHint":"","aliases":["motion","move"]},
              {"description":"an entry without a name"}
            ]""",
        ).asJsonArray

        val commands = SlashCommandCatalog.parse(answer)

        assertEquals(listOf("compact", "context", "animate"), commands.map { it.name })
        assertEquals("<what to keep>", commands.first().argumentHint)
        assertEquals("the short menu text wins, and only a first line is kept", "Show context usage", commands[1].description)
        assertEquals(listOf("motion", "move"), commands[2].aliases)
        assertTrue(commands.first().builtin)
    }

    fun testClaudeCodesOwnCommandsComeFirstThenYoursThenThoseOfPlugins() {
        val answer = JsonParser.parseString(
            """[
              {"name":"superpowers:brainstorming","description":"x"},
              {"name":"zeta","description":"x"},
              {"name":"alpha","description":"x"},
              {"name":"model","description":"x","builtin":true},
              {"name":"clear","description":"x","builtin":true}
            ]""",
        ).asJsonArray

        assertEquals(listOf("clear", "model", "alpha", "zeta", "superpowers:brainstorming"), SlashCommandCatalog.parse(answer).map { it.name })
    }

    fun testCommandsThatOnlyWorkInATerminalAreLeftOut() {
        val answer = JsonParser.parseString(
            """[{"name":"doctor","description":"x","builtin":true},{"name":"color","description":"x","builtin":true},
               {"name":"focus","description":"x","builtin":true},{"name":"reload-plugins","description":"x","builtin":true},
               {"name":"context","description":"x","builtin":true}]""",
        ).asJsonArray

        assertEquals(listOf("context"), SlashCommandCatalog.parse(answer).map { it.name })
    }

    // -- looking them up ---------------------------------------------------------------------------------------

    fun testTheFirstLookupStartsTheReadAndTheNextOneHasTheAnswer() {
        val reads = AtomicInteger()
        val release = CountDownLatch(1)
        SlashCommandCatalog.loader = {
            reads.incrementAndGet()
            release.await(10, TimeUnit.SECONDS)
            listOf(SlashCommand("context", "Show current context usage"))
        }
        val finished = AtomicInteger()
        val project = folder()

        assertTrue(SlashCommandCatalog.lookup(project) { finished.incrementAndGet() } is SlashCommandList.Loading)
        assertTrue("asking again while it loads does not start a second read", SlashCommandCatalog.lookup(project) {} is SlashCommandList.Loading)
        release.countDown()
        waitFor(finished)

        val ready = SlashCommandCatalog.lookup(project) {} as SlashCommandList.Ready
        assertEquals(listOf("context"), ready.commands.map { it.name })
        assertEquals(1, reads.get())
    }

    fun testAFailedReadSaysSoAndIsNotRepeatedAtOnce() {
        val reads = AtomicInteger()
        SlashCommandCatalog.loader = {
            reads.incrementAndGet()
            null
        }
        val finished = AtomicInteger()
        val project = folder()

        SlashCommandCatalog.lookup(project) { finished.incrementAndGet() }
        waitFor(finished)

        assertTrue(SlashCommandCatalog.lookup(project) {} is SlashCommandList.Unavailable)
        assertEquals("a failure is not retried on every keystroke", 1, reads.get())
    }

    fun testAReadThatThrowsIsAFailureToo() {
        SlashCommandCatalog.loader = { error("claude is not installed") }
        val finished = AtomicInteger()
        val project = folder()

        SlashCommandCatalog.lookup(project) { finished.incrementAndGet() }
        waitFor(finished)

        assertTrue(SlashCommandCatalog.lookup(project) {} is SlashCommandList.Unavailable)
    }

    fun testEachProjectIsReadOnItsOwn() {
        val reads = AtomicInteger()
        SlashCommandCatalog.loader = { folder ->
            reads.incrementAndGet()
            listOf(SlashCommand("only-in-$folder", "x"))
        }
        val finished = AtomicInteger()

        SlashCommandCatalog.lookup(folder()) { finished.incrementAndGet() }
        SlashCommandCatalog.lookup(folder()) { finished.incrementAndGet() }
        PlatformTestUtil.waitWithEventsDispatching("Both reads should finish", { finished.get() == 2 }, 10)

        assertEquals(2, reads.get())
    }

    /**
     * The real `claude`, asked for its command list with no message sent (spends no tokens). Off unless
     * `CLAUDE_LIVE_TEST=1`: `CLAUDE_LIVE_TEST=1 ./gradlew test --tests '*SlashCommandCatalogTest'`.
     */
    fun testTheRealClaudeListsItsCommandsWithoutAMessageBeingSent() {
        if (System.getenv("CLAUDE_LIVE_TEST") != "1") return

        val finished = AtomicInteger()
        val project = folder()
        val started = System.currentTimeMillis()

        SlashCommandCatalog.lookup(project) { finished.incrementAndGet() }
        PlatformTestUtil.waitWithEventsDispatching("claude never listed its commands", { finished.get() > 0 }, 45)

        val ready = SlashCommandCatalog.lookup(project) {} as SlashCommandList.Ready
        val names = ready.commands.map { it.name }
        println("LIVE slash commands: ${names.size} read in ${System.currentTimeMillis() - started}ms, first: ${names.take(6)}")
        assertTrue("Claude Code's own commands are there", names.containsAll(listOf("context", "compact", "clear")))
        assertTrue("its own commands come first", ready.commands.first().builtin)
        assertFalse("the terminal-only ones are left out", names.any { it in listOf("doctor", "color", "focus", "reload-plugins") })
        assertTrue("each has a description for the menu", ready.commands.all { it.description.isNotBlank() })
    }
}
