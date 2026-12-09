package com.mahadi.claudesessions

import com.intellij.execution.configurations.GeneralCommandLine
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Resolves the `claude` CLI to drive, by absolute path so callers running it from an
 * embedded shell or a plain `ProcessBuilder` aren't tripped up by PATH differences.
 *
 * An explicitly configured binary always wins: a second Claude account is usually a
 * separate executable (`claude-work` next to `claude`), and auto-detection cannot tell
 * which one the user means.
 */
object ClaudeBinaryLocator {

    /**
     * `claude` with [arguments] in [workingDirectory], run as the account folder the plugin is set to use.
     *
     * The entrypoint says which app started Claude Code, and Claude Code loads some tools only for
     * some apps. As the default `sdk-cli` it leaves out the Artifact tools and the `claude-artifacts`
     * server; as `claude-vscode`, the IDE chat panel this plugin works like, it loads them (checked
     * with Claude Code 2.1.339). Nothing else in the tool list changed.
     */
    fun commandLine(arguments: List<String>, workingDirectory: String): GeneralCommandLine {
        val commandLine = GeneralCommandLine(listOf(resolve()) + arguments)
            .withWorkDirectory(workingDirectory)
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
            .withCharset(StandardCharsets.UTF_8)
            .withEnvironment("CLAUDE_CODE_ENTRYPOINT", PANEL_ENTRYPOINT)
        SessionMetadataStore.claudeConfigDir()?.let { commandLine.withEnvironment("CLAUDE_CONFIG_DIR", it) }
        return commandLine
    }

    internal const val PANEL_ENTRYPOINT = "claude-vscode"

    fun resolve(): String = SessionMetadataStore.claudeBinary()?.takeIf { File(it).canExecute() }
        ?: autoDetect()
        ?: "claude"

    fun autoDetect(): String? = candidates().firstOrNull { File(it).canExecute() }

    fun candidates(): List<String> {
        val home = System.getProperty("user.home")
        return listOf(
            "$home/.local/bin/claude",
            "/opt/homebrew/bin/claude",
            "/usr/local/bin/claude",
            "$home/.claude/local/claude",
        )
    }
}
