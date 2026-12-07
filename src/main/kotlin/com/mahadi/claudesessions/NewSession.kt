package com.mahadi.claudesessions

import com.mahadi.claudesessions.model.ClaudeSession
import java.io.File
import java.nio.file.Path
import java.util.UUID

/**
 * A session that does not exist yet.
 *
 * Claude Code names a project's folder after its working directory with every character that is
 * not a letter or digit turned into a dash, and names the transcript after the session id. Both
 * are known before the first message, so the viewer can open straight away and start following
 * the file the moment Claude Code creates it.
 */
object NewSession {

    private val NON_ALPHANUMERIC = Regex("[^A-Za-z0-9]")

    fun encodeProjectFolder(projectPath: String): String = NON_ALPHANUMERIC.replace(projectPath, "-")

    fun create(projectPath: String): ClaudeSession {
        val canonicalPath = runCatching { File(projectPath).canonicalPath }.getOrDefault(projectPath)
        val sessionId = UUID.randomUUID().toString()
        val encodedFolder = encodeProjectFolder(canonicalPath)
        return ClaudeSession(
            sessionId = sessionId,
            title = "New session",
            firstPrompt = "",
            projectPath = canonicalPath,
            projectName = canonicalPath.trimEnd('/').substringAfterLast('/').ifEmpty { canonicalPath },
            encodedDirName = encodedFolder,
            transcriptPath = Path.of(SessionMetadataStore.sessionRoot(), encodedFolder, "$sessionId.jsonl"),
            lastModifiedMillis = System.currentTimeMillis(),
            messageCount = 0,
            model = null,
            gitBranch = null,
        )
    }
}
