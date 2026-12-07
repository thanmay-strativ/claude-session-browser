package com.mahadi.claudesessions

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

private val LOG = logger<UsageProbe>()

/**
 * Learns the usage limits without sending a message, by running `claude -p /usage`, which prints
 * them and costs no tokens. Claude Code only reports them in a reply, so without this a tab opened
 * to read would show no 5h or 7d until its first answer.
 *
 * It runs the same binary and account folder as the chat does, so the figures are for the account
 * the tab is using. Tried at most once every ten minutes, and never twice at the same time.
 */
internal object UsageProbe {

    private const val RETRY_AFTER_MILLIS = 10 * 60 * 1000L
    private const val TIMEOUT_MILLIS = 30_000

    private val running = AtomicBoolean(false)

    @Volatile
    private var lastAttemptMillis = 0L

    /** [onDone] runs on a background thread, only when fresh figures were stored. */
    fun refreshIfStale(onDone: () -> Unit) {
        val newestMillis = maxOf(RateLimitCache.updatedAtMillis, lastAttemptMillis)
        if (System.currentTimeMillis() - newestMillis < RETRY_AFTER_MILLIS) return
        if (!running.compareAndSet(false, true)) return
        lastAttemptMillis = System.currentTimeMillis()
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                readLimits()?.let { limits ->
                    RateLimitCache.update(limits)
                    onDone()
                }
            } catch (exception: Exception) {
                LOG.warn("Could not read the usage limits from claude /usage", exception)
            } finally {
                running.set(false)
            }
        }
    }

    internal fun readLimits(): RateLimits? {
        val commandLine = GeneralCommandLine(ClaudeBinaryLocator.resolve(), "-p", "/usage", "--no-session-persistence")
            .withWorkDirectory(System.getProperty("user.home"))
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
            .withCharset(StandardCharsets.UTF_8)
        SessionMetadataStore.claudeConfigDir()?.let { commandLine.withEnvironment("CLAUDE_CONFIG_DIR", it) }

        val output = CapturingProcessHandler(commandLine).runProcess(TIMEOUT_MILLIS)
        if (output.isTimeout || output.exitCode != 0) {
            LOG.info("claude /usage ended with exit code ${output.exitCode} (timed out: ${output.isTimeout}): ${output.stderr.take(200)}")
            return null
        }
        val limits = UsageText.parse(output.stdout, System.currentTimeMillis() / 1000)
        if (limits == null) LOG.info("No usage limits found in the claude /usage output: ${output.stdout.take(200)}")
        return limits
    }
}
