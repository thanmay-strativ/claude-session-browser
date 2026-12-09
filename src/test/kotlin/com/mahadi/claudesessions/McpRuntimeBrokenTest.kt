package com.mahadi.claudesessions

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The session cache server runs from a virtualenv whose Python is a link to a system Python. When
 * Homebrew removes that version the link dangles: the launcher is still an executable file, so the
 * server looked installed, yet Claude Code could never start it and listed it as failed.
 */
class McpRuntimeBrokenTest {

    private lateinit var originalHome: String
    private lateinit var home: File

    @Before
    fun pointHomeAtAnEmptyFolder() {
        originalHome = System.getProperty("user.home")
        home = Files.createTempDirectory("mcp-home").toFile()
        System.setProperty("user.home", home.absolutePath)
    }

    @After
    fun putHomeBack() {
        System.setProperty("user.home", originalHome)
        home.deleteRecursively()
    }

    private fun installLauncher(): File {
        val binFolder = File(home, ".claude-session-browser/mcp-server/.venv/bin").also { it.mkdirs() }
        File(binFolder, "claude-session-cache").apply {
            writeText("#!/bin/sh\n")
            setExecutable(true)
        }
        return binFolder
    }

    @Test
    fun `a launcher whose Python link points nowhere is broken and due for a rebuild, not missing`() {
        val binFolder = installLauncher()
        Files.createSymbolicLink(File(binFolder, "python").toPath(), File(home, "gone/python3.13").toPath())

        assertTrue("the launcher file is there, so it counts as installed", McpRuntime.isInstalled())
        assertTrue(McpRuntime.isBroken())
        assertTrue("broken means the quiet rebuild on opening the panel must run", McpRuntime.isStale())
    }

    @Test
    fun `a launcher whose Python link works is not broken`() {
        val binFolder = installLauncher()
        Files.createSymbolicLink(File(binFolder, "python").toPath(), File("/bin/sh").toPath())

        assertTrue(McpRuntime.isInstalled())
        assertFalse(McpRuntime.isBroken())
    }

    @Test
    fun `nothing installed is neither installed nor broken`() {
        assertFalse(McpRuntime.isInstalled())
        assertFalse(McpRuntime.isBroken())
        assertFalse(McpRuntime.isStale())
    }
}
