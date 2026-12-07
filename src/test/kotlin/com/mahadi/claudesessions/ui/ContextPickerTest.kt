package com.mahadi.claudesessions.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.mahadi.claudesessions.ProjectEntry
import java.awt.event.KeyEvent
import java.io.File

/**
 * Drives the Context picker the way a person does (type, arrow keys, Enter, click) and checks what
 * it lists and what it hands back. Nothing here touches the disk: the picker only joins a path.
 */
class ContextPickerTest : BasePlatformTestCase() {

    private val projectFolder = File("/work/demo")
    private val picked = ArrayList<List<File>>()
    private var closed = 0
    private var browsed = 0
    private var openFiles: List<File> = emptyList()

    private val entries = listOf(
        ProjectEntry("docs", true),
        ProjectEntry("src", true),
        ProjectEntry("src/ui", true),
        ProjectEntry("README.md", false),
        ProjectEntry("src/App.kt", false),
        ProjectEntry("src/ui/Panel.kt", false),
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

    private fun newPicker(folder: File? = projectFolder, loaded: List<ProjectEntry>? = entries): ContextPickerPanel {
        val panel = ContextPickerPanel(folder, { openFiles }, { picked.add(it) }, { browsed++ }, { closed++ })
        if (loaded != null) panel.showEntries(loaded)
        return panel
    }

    private fun choose(panel: ContextPickerPanel, label: String) {
        panel.activate(panel.shownRows.first { it is ContextRow.Choice && it.label == label })
    }

    private fun selectedLine(panel: ContextPickerPanel): String? =
        when (val row = panel.selectedRow) {
            is ContextRow.Choice -> row.label
            is ContextRow.Item -> row.entry.relativePath
            else -> null
        }

    fun testTheTopOfThePickerOffersTheFourWaysIn() {
        val panel = newPicker()

        assertEquals(
            listOf("Files", "Folders", "Global Files and Folders", "Add All Open Files", "Or type to search demo"),
            panel.shownLines,
        )
        assertEquals("Files", selectedLine(panel))
    }

    fun testASessionWithoutAProjectFolderOffersNoBrowsingOfIt() {
        val panel = newPicker(folder = null)

        assertEquals(listOf("Global Files and Folders", "Add All Open Files"), panel.shownLines)

        panel.searchField.text = "anything"

        assertEquals(listOf("This session has no project folder to search."), panel.shownLines)
    }

    fun testFilesListsOnlyFilesAndFoldersOnlyFolders() {
        val panel = newPicker()

        choose(panel, "Files")
        assertEquals(listOf("README.md", "src/App.kt", "src/ui/Panel.kt"), panel.shownLines)

        panel.handleKey(KeyEvent.VK_BACK_SPACE)
        choose(panel, "Folders")
        assertEquals(listOf("docs", "src", "src/ui"), panel.shownLines)
    }

    fun testTheListSaysSoWhileTheProjectIsStillBeingRead() {
        val panel = newPicker(loaded = null)

        choose(panel, "Files")

        assertEquals(listOf("Looking through demo…"), panel.shownLines)

        panel.showEntries(entries)

        assertEquals(3, panel.shownLines.size)
    }

    fun testTypingAtTheTopSearchesFilesAndFoldersTogether() {
        val panel = newPicker()

        panel.searchField.text = "ui"

        assertEquals(listOf("src/ui", "src/ui/Panel.kt"), panel.shownLines)
        assertEquals("src/ui", selectedLine(panel))
    }

    fun testTypingInsideFilesKeepsToFiles() {
        val panel = newPicker()
        choose(panel, "Files")

        panel.searchField.text = "ui"

        assertEquals(listOf("src/ui/Panel.kt"), panel.shownLines)
    }

    fun testASearchWithNoMatchNamesWhatWasTyped() {
        val panel = newPicker()

        panel.searchField.text = "zzz"

        assertEquals(listOf("Nothing in demo matches \"zzz\"."), panel.shownLines)
        assertNull(panel.selectedRow)
    }

    fun testPickingAFileHandsBackItsFullPathAndClosesThePicker() {
        val panel = newPicker()
        panel.searchField.text = "app"

        panel.activate(panel.shownRows.first())

        assertEquals(listOf(listOf(File(projectFolder, "src/App.kt"))), picked)
        assertEquals(1, closed)
    }

    fun testEnterPicksTheSelectedRowAndTheArrowsMoveIt() {
        val panel = newPicker()
        choose(panel, "Files")

        panel.handleKey(KeyEvent.VK_DOWN)
        assertEquals("src/App.kt", selectedLine(panel))
        panel.handleKey(KeyEvent.VK_UP)
        panel.handleKey(KeyEvent.VK_UP)
        assertEquals("the first row is the end of the list", "README.md", selectedLine(panel))
        panel.handleKey(KeyEvent.VK_DOWN)
        panel.handleKey(KeyEvent.VK_ENTER)

        assertEquals(listOf(listOf(File(projectFolder, "src/App.kt"))), picked)
    }

    fun testTheArrowsNeverLandOnTheHintBelowTheChoices() {
        openFiles = listOf(File("/work/demo/a.kt"))
        val panel = newPicker()

        repeat(6) { panel.handleKey(KeyEvent.VK_DOWN) }

        assertEquals("Add All Open Files", selectedLine(panel))
    }

    fun testTheArrowsSkipAChoiceThatCannotBeUsed() {
        val panel = newPicker()

        repeat(6) { panel.handleKey(KeyEvent.VK_DOWN) }

        assertEquals("nothing is open, so that choice is passed over", "Global Files and Folders", selectedLine(panel))
    }

    fun testAddAllOpenFilesHandsBackWhatIsOpen() {
        openFiles = listOf(File("/work/demo/a.kt"), File("/work/demo/b.kt"))
        val panel = newPicker()

        choose(panel, "Add All Open Files")

        assertEquals(listOf(openFiles), picked)
        assertEquals(1, closed)
    }

    fun testAddAllOpenFilesDoesNothingWhenNothingIsOpen() {
        val panel = newPicker()

        val row = panel.shownRows.first { it is ContextRow.Choice && it.label == "Add All Open Files" } as ContextRow.Choice
        panel.activate(row)

        assertFalse(row.enabled)
        assertTrue(picked.isEmpty())
        assertEquals(0, closed)
    }

    fun testGlobalFilesAndFoldersClosesThePickerAndOpensTheFileChooser() {
        val panel = newPicker()

        choose(panel, "Global Files and Folders")

        assertEquals(1, browsed)
        assertEquals(1, closed)
        assertTrue(picked.isEmpty())
    }

    fun testBackspaceOnAnEmptySearchGoesBackAndOtherwiseEditsTheText() {
        val panel = newPicker()
        assertFalse("nothing to go back from at the top", panel.handleKey(KeyEvent.VK_BACK_SPACE))
        choose(panel, "Folders")

        panel.searchField.text = "s"
        assertFalse("with text in the box it deletes a letter", panel.handleKey(KeyEvent.VK_BACK_SPACE))
        panel.searchField.text = ""
        assertTrue(panel.handleKey(KeyEvent.VK_BACK_SPACE))

        assertEquals("Files", panel.shownLines.first())
    }

    fun testALongResultListIsCutAndSaysSo() {
        val many = (1..150).map { ProjectEntry("src/File$it.kt", false) }
        val panel = newPicker(loaded = many)
        choose(panel, "Files")

        assertEquals(101, panel.shownRows.size)
        assertEquals("Showing the first 100, type to narrow down", panel.shownLines.last())
        assertTrue("the note is not pickable", panel.shownRows.last() is ContextRow.Note)
    }

    fun testPickerSnapshots() {
        val panel = newPicker()
        render(panel, "picker-top")

        choose(panel, "Files")
        render(panel, "picker-files")

        panel.searchField.text = "ui"
        render(panel, "picker-search")

        panel.searchField.text = "zzz"
        render(panel, "picker-empty")
    }

    private fun render(panel: ContextPickerPanel, name: String) {
        SnapshotSupport.render(panel, panel.preferredSize.width, panel.preferredSize.height, name)
    }
}
