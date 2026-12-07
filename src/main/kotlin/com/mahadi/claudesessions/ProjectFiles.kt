package com.mahadi.claudesessions

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.diagnostic.logger
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

private val LOG = logger<ProjectFiles>()

/** A file or folder inside the project, written as a path from the project folder, like `src/main/App.kt`. */
internal data class ProjectEntry(val relativePath: String, val isFolder: Boolean) {

    val name: String get() = relativePath.substringAfterLast('/')

    /** The folder it sits in, or empty for something at the top. */
    val parent: String get() = relativePath.substringBeforeLast('/', "")
}

/**
 * The files and folders of a project, for the Context picker to offer and search.
 *
 * In a git project the list is what git itself would show (tracked and new files, never the ignored
 * ones), so build folders and `node_modules` stay out without anyone listing them. Anywhere else the
 * folder is walked and the usual generated folders are skipped.
 */
internal object ProjectFiles {

    private const val MAX_FILES = 50_000
    private const val GIT_TIMEOUT_MILLIS = 15_000
    private val SKIPPED_FOLDERS = setOf(".git", ".idea", ".gradle", "node_modules", "build", "out", "dist", "target", "__pycache__", ".venv", "venv", ".next")

    /** Files and the folders that hold them, folders first. Reads the disk, so call it off the UI thread. */
    fun list(root: File): List<ProjectEntry> {
        val files = filesByGit(root) ?: filesByWalking(root)
        val folders = LinkedHashSet<String>()
        files.forEach { path ->
            var parent = path.substringBeforeLast('/', "")
            while (parent.isNotEmpty() && folders.add(parent)) parent = parent.substringBeforeLast('/', "")
        }
        return folders.sorted().map { ProjectEntry(it, true) } + files.map { ProjectEntry(it, false) }
    }

    /**
     * The entries that contain every word of [query] in their path, best first: a name that starts with
     * the first word, then a name that holds all of them, then the rest, shorter paths before longer.
     * An empty query keeps the original order.
     */
    fun search(entries: List<ProjectEntry>, query: String, limit: Int): List<ProjectEntry> {
        val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return entries.take(limit)
        return entries
            .filter { entry -> entry.relativePath.lowercase().let { path -> words.all { it in path } } }
            .sortedWith(compareBy({ rank(it, words) }, { it.relativePath.length }))
            .take(limit)
    }

    private fun rank(entry: ProjectEntry, words: List<String>): Int {
        val name = entry.name.lowercase()
        return when {
            name.startsWith(words.first()) -> 0
            words.all { it in name } -> 1
            else -> 2
        }
    }

    private fun filesByGit(root: File): List<String>? {
        val commandLine = GeneralCommandLine("git", "ls-files", "--cached", "--others", "--exclude-standard", "-z")
            .withWorkDirectory(root)
            .withCharset(StandardCharsets.UTF_8)
        val output = try {
            CapturingProcessHandler(commandLine).runProcess(GIT_TIMEOUT_MILLIS)
        } catch (exception: Exception) {
            LOG.info("Could not run git in $root, walking the folder instead: ${exception.message}")
            return null
        }
        if (output.isTimeout || output.exitCode != 0) {
            LOG.info("git ls-files in $root ended with exit code ${output.exitCode}, walking the folder instead")
            return null
        }
        return output.stdout.split('\u0000')
            .filter { it.isNotEmpty() && File(root, it).isFile }
            .distinct()
            .take(MAX_FILES)
    }

    private fun filesByWalking(root: File): List<String> {
        val found = ArrayList<String>()
        val base = root.toPath()
        try {
            Files.walkFileTree(base, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(directory: Path, attributes: BasicFileAttributes): FileVisitResult =
                    if (directory != base && directory.fileName.toString() in SKIPPED_FOLDERS) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    if (attributes.isRegularFile) found.add(base.relativize(file).joinToString("/"))
                    return if (found.size >= MAX_FILES) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exception: IOException): FileVisitResult = FileVisitResult.CONTINUE
            })
        } catch (exception: IOException) {
            LOG.warn("Could not list the files in $root", exception)
        }
        return found.sorted()
    }
}
