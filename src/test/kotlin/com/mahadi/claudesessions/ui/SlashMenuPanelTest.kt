package com.mahadi.claudesessions.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.mahadi.claudesessions.SlashCommand
import com.mahadi.claudesessions.SlashCommandList
import java.awt.event.KeyEvent

/** What the `/` menu lists for what was typed, which keys it takes, and what it says when it has nothing to list. */
class SlashMenuPanelTest : BasePlatformTestCase() {

    private val chosen = ArrayList<String>()

    private val commands = listOf(
        SlashCommand("clear", "Start a new session with empty context", "[name]", builtin = true),
        SlashCommand("compact", "Free up context by summarizing the conversation so far", "<optional custom summarization instructions>", builtin = true),
        SlashCommand("context", "Show current context usage", builtin = true),
        SlashCommand("code-writing", "Apply the code-writing standard when writing or modifying code"),
        SlashCommand("superpowers:brainstorming", "You MUST use this before any creative work"),
    )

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

    private fun panelFor(query: String?, list: SlashCommandList = SlashCommandList.Ready(commands)): SlashMenuPanel =
        SlashMenuPanel { chosen.add(it.name) }.also { it.update(query, list) }

    // -- what is typed -----------------------------------------------------------------------------------------

    fun testOnlyAWordThatStartsTheTextWithASlashIsACommandBeingTyped() {
        assertEquals("", slashQueryOf("/"))
        assertEquals("con", slashQueryOf("/con"))
        assertNull("after the space come the arguments", slashQueryOf("/context now"))
        assertNull(slashQueryOf("context"))
        assertNull(slashQueryOf(""))
        assertNull("a second line is not a command", slashQueryOf("/context\nmore"))
        assertNull("a slash in the middle is not one either", slashQueryOf("look at /tmp"))
    }

    // -- what it lists -----------------------------------------------------------------------------------------

    fun testABareSlashListsEveryCommandAndHighlightsTheFirst() {
        val panel = panelFor("")

        assertEquals(commands.map { it.name }, panel.shownLines)
        assertEquals("clear", panel.selectedCommand?.name)
    }

    fun testTypingNarrowsTheListAndHighlightsTheBestMatch() {
        val panel = panelFor("co")

        assertEquals(listOf("compact", "context", "code-writing"), panel.shownLines)
        assertEquals("compact", panel.selectedCommand?.name)
    }

    fun testAPartOfALongNameIsEnoughToFindIt() {
        assertEquals(listOf("superpowers:brainstorming"), panelFor("brain").shownLines)
    }

    fun testNothingMatchingNamesWhatWasTyped() {
        assertEquals(listOf("No command matches /zzz"), panelFor("zzz").shownLines)
    }

    fun testWhileTheCommandsAreLoadingItSaysSo() {
        assertEquals(listOf("Loading commands…"), panelFor("c", SlashCommandList.Loading).shownLines)
    }

    fun testWhenTheCommandsCouldNotBeReadItSaysSoAndThatTypingStillWorks() {
        val lines = panelFor("c", SlashCommandList.Unavailable(0)).shownLines

        assertEquals(1, lines.size)
        assertTrue(lines.single().contains("Could not read the command list"))
        assertTrue("it tells what to do instead", lines.single().contains("Type the command"))
    }

    fun testNullClosesTheMenu() {
        val panel = panelFor("co")

        panel.update(null, null)

        assertFalse(panel.isActive)
        assertTrue(panel.shownLines.isEmpty())
    }

    // -- the keys ----------------------------------------------------------------------------------------------

    fun testDownAndUpMoveTheHighlightAndStopAtTheEnds() {
        val panel = panelFor("")

        assertTrue(panel.handleKey(KeyEvent.VK_DOWN))
        assertEquals("compact", panel.selectedCommand?.name)
        panel.handleKey(KeyEvent.VK_UP)
        panel.handleKey(KeyEvent.VK_UP)
        assertEquals("the first row is the top", "clear", panel.selectedCommand?.name)
        repeat(commands.size + 3) { panel.handleKey(KeyEvent.VK_DOWN) }
        assertEquals("the last row is the bottom", "superpowers:brainstorming", panel.selectedCommand?.name)
    }

    fun testTabTakesTheHighlightedCommand() {
        val panel = panelFor("co")
        panel.handleKey(KeyEvent.VK_DOWN)

        assertTrue(panel.handleKey(KeyEvent.VK_TAB))

        assertEquals(listOf("context"), chosen)
    }

    fun testEnterTakesTheHighlightedCommandWhenItIsNotWhatWasTypedYet() {
        val panel = panelFor("co")

        assertTrue(panel.handleKey(KeyEvent.VK_ENTER))

        assertEquals(listOf("compact"), chosen)
    }

    fun testEnterLeavesAFullyTypedCommandToBeSent() {
        val panel = panelFor("context")

        assertFalse("the key goes on to the box, which sends it", panel.handleKey(KeyEvent.VK_ENTER))

        assertTrue(chosen.isEmpty())
    }

    fun testEnterWorksOnTheCommandAnArrowMovedTo() {
        val panel = panelFor("context")
        panel.update("co", SlashCommandList.Ready(commands))
        panel.handleKey(KeyEvent.VK_DOWN)

        panel.handleKey(KeyEvent.VK_ENTER)

        assertEquals(listOf("context"), chosen)
    }

    fun testEscClosesTheMenuAndIsUsedUp() {
        val panel = panelFor("co")

        assertTrue(panel.handleKey(KeyEvent.VK_ESCAPE))

        assertFalse(panel.isActive)
        assertFalse("with the menu closed Esc is the box's again", panel.handleKey(KeyEvent.VK_ESCAPE))
    }

    fun testWithNothingToPickTheKeysGoOnToTheBoxExceptEsc() {
        val panel = panelFor("zzz")

        assertFalse(panel.handleKey(KeyEvent.VK_ENTER))
        assertFalse(panel.handleKey(KeyEvent.VK_UP))
        assertFalse(panel.handleKey(KeyEvent.VK_DOWN))
        assertFalse(panel.handleKey(KeyEvent.VK_TAB))
        assertTrue(panel.handleKey(KeyEvent.VK_ESCAPE))
    }

    fun testWhileItIsLoadingEnterStillSendsWhatWasTyped() {
        val panel = panelFor("compact", SlashCommandList.Loading)

        assertFalse(panel.handleKey(KeyEvent.VK_ENTER))
    }

    fun testAKeyThatIsNotForTheMenuIsLeftAlone() {
        val panel = panelFor("co")

        assertFalse(panel.handleKey(KeyEvent.VK_A))
        assertFalse(panel.handleKey(KeyEvent.VK_LEFT))
        assertTrue(chosen.isEmpty())
    }

    fun testAClosedMenuTakesNoKeys() {
        val panel = panelFor(null)

        assertFalse(panel.handleKey(KeyEvent.VK_DOWN))
        assertFalse(panel.handleKey(KeyEvent.VK_ENTER))
        assertFalse(panel.handleKey(KeyEvent.VK_TAB))
    }

    // -- how it looks ------------------------------------------------------------------------------------------

    fun testMenuSnapshots() {
        val wide = panelFor("")
        wide.fitWidth(900)
        val wideTarget = SnapshotSupport.render(wide, 720, wide.preferredSize.height, "slash-menu-wide")
        assertTrue("Snapshot was not written to $wideTarget", wideTarget.toFile().length() > 500)

        val narrow = panelFor("co")
        narrow.handleKey(KeyEvent.VK_DOWN)
        narrow.fitWidth(300)
        val narrowTarget = SnapshotSupport.render(narrow, 380, narrow.preferredSize.height, "slash-menu-narrow")
        assertTrue("Snapshot was not written to $narrowTarget", narrowTarget.toFile().length() > 500)

        val loading = panelFor("c", SlashCommandList.Loading)
        val loadingTarget = SnapshotSupport.render(loading, 380, loading.preferredSize.height, "slash-menu-loading")
        assertTrue("Snapshot was not written to $loadingTarget", loadingTarget.toFile().length() > 300)
    }
}
