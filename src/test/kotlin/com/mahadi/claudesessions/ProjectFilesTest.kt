package com.mahadi.claudesessions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ProjectFilesTest {

    private fun project(vararg files: String): File {
        val root = Files.createTempDirectory("project-files").toFile()
        files.forEach { path -> File(root, path).apply { parentFile.mkdirs() }.writeText("x") }
        return root
    }

    private fun git(root: File, vararg arguments: String): Boolean =
        ProcessBuilder(listOf("git") + arguments).directory(root).redirectErrorStream(true).start().let { it.waitFor() == 0 }

    private fun paths(entries: List<ProjectEntry>, folders: Boolean) = entries.filter { it.isFolder == folders }.map { it.relativePath }

    @Test
    fun `a git project lists what git shows, so ignored folders stay out`() {
        val root = project("src/App.kt", "src/ui/Panel.kt", "README.md", "build/out.txt", "notes.txt", ".gitignore")
        File(root, ".gitignore").writeText("build/\n")
        assumeTrue("git is needed for this test", git(root, "init", "-q"))
        git(root, "add", "src", "README.md", ".gitignore")

        val entries = ProjectFiles.list(root)

        assertEquals(listOf(".gitignore", "README.md", "notes.txt", "src/App.kt", "src/ui/Panel.kt"), paths(entries, folders = false).sorted())
        assertEquals(listOf("src", "src/ui"), paths(entries, folders = true))
    }

    @Test
    fun `a file git still lists but that is gone from the disk is left out`() {
        val root = project("keep.txt", "gone.txt")
        assumeTrue("git is needed for this test", git(root, "init", "-q"))
        git(root, "add", ".")
        File(root, "gone.txt").delete()

        assertEquals(listOf("keep.txt"), paths(ProjectFiles.list(root), folders = false))
    }

    @Test
    fun `a folder without git is walked, skipping the usual generated folders`() {
        val root = project("src/a.kt", "node_modules/lib/index.js", "build/classes/A.class", "docs/guide.md")

        val entries = ProjectFiles.list(root)

        assertEquals(listOf("docs/guide.md", "src/a.kt"), paths(entries, folders = false))
        assertEquals(listOf("docs", "src"), paths(entries, folders = true))
    }

    @Test
    fun `entries know their name and the folder they sit in`() {
        val entry = ProjectEntry("src/ui/ChatInputBar.kt", isFolder = false)

        assertEquals("ChatInputBar.kt", entry.name)
        assertEquals("src/ui", entry.parent)
        assertEquals("", ProjectEntry("README.md", isFolder = false).parent)
    }

    private val sample = listOf(
        ProjectEntry("docs/chat-input.md", false),
        ProjectEntry("src/ui/ChatInputBar.kt", false),
        ProjectEntry("src/ChatInput.kt", false),
        ProjectEntry("src/ui", true),
    )

    @Test
    fun `search puts names that start with the first word before the rest, shorter paths first`() {
        val found = ProjectFiles.search(sample, "chatinput", 10).map { it.relativePath }

        assertEquals(listOf("src/ChatInput.kt", "src/ui/ChatInputBar.kt"), found)
    }

    @Test
    fun `every word has to be somewhere in the path`() {
        assertEquals(listOf("src/ui/ChatInputBar.kt"), ProjectFiles.search(sample, "ui bar", 10).map { it.relativePath })
        assertTrue(ProjectFiles.search(sample, "ui nothing", 10).isEmpty())
    }

    @Test
    fun `search ignores case and surrounding spaces`() {
        assertEquals(listOf("src/ui/ChatInputBar.kt"), ProjectFiles.search(sample, "  CHATINPUTBAR ", 10).map { it.relativePath })
    }

    @Test
    fun `an empty query keeps the order and the limit`() {
        val found = ProjectFiles.search(sample, "", 2)

        assertEquals(sample.take(2), found)
        assertFalse(found.isEmpty())
    }
}
