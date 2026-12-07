package com.mahadi.claudesessions

import kotlin.math.roundToInt

/** How much of one usage limit is spent, as a fraction from 0 to 1, and when it starts over (epoch seconds). */
data class RateWindow(val usedFraction: Double, val resetsAtSeconds: Long)

/** The two limits a subscription has: the rolling five hours and the week. Either may be unknown. */
data class RateLimits(val fiveHour: RateWindow? = null, val sevenDay: RateWindow? = null) {

    /** Windows this one reports replace the old ones; a window it leaves out keeps what was known. */
    fun mergedWith(newer: RateLimits): RateLimits =
        RateLimits(newer.fiveHour ?: fiveHour, newer.sevenDay ?: sevenDay)

    fun encode(): String = listOf(fiveHour, sevenDay).joinToString(";") { it?.let { window -> "${window.usedFraction}@${window.resetsAtSeconds}" }.orEmpty() }

    companion object {
        fun decode(saved: String?): RateLimits? {
            val parts = saved?.split(";") ?: return null
            if (parts.size != 2) return null
            return RateLimits(windowOf(parts[0]), windowOf(parts[1]))
        }

        private fun windowOf(text: String): RateWindow? {
            val pair = text.split("@")
            val used = pair.getOrNull(0)?.toDoubleOrNull() ?: return null
            val resets = pair.getOrNull(1)?.toLongOrNull() ?: return null
            return RateWindow(used, resets)
        }
    }
}

/**
 * The latest usage limits Claude Code reported, for every open conversation to show.
 *
 * Claude Code only reports them while it is answering, so a tab that has not sent anything yet
 * would show nothing. Keeping the last report, here and in the saved settings, lets a fresh tab show
 * the figures from the previous message, which stay correct until a window's reset time passes.
 */
internal object RateLimitCache {

    private const val SETTING = "rateLimits"

    @Volatile
    private var latest: RateLimits? = null

    fun current(): RateLimits? = latest ?: RateLimits.decode(SessionSettings.chatOption(SETTING)).also { latest = it }

    fun update(reported: RateLimits) {
        val merged = current()?.mergedWith(reported) ?: reported
        latest = merged
        SessionSettings.setChatOption(SETTING, merged.encode())
    }
}

/** Each model's context window, learned from Claude Code's replies and kept so the size is known before the next one. */
internal object ContextWindows {

    fun of(model: String?): Long? = model?.let { SessionSettings.chatOption("window.$it")?.toLongOrNull() }

    fun remember(model: String, tokens: Long) = SessionSettings.setChatOption("window.$model", tokens.toString())
}

/** The wording of the line under the input box. Kept free of Swing so it can be checked on its own. */
internal object ChatStatus {

    private const val DAY_SECONDS = 86_400L
    private const val HOUR_SECONDS = 3_600L

    /** "00h 53m" under a day, "1d 04h" from a day on: always the same shape, so the line does not jitter. */
    fun span(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0)
        return if (safe >= DAY_SECONDS) {
            "%dd %02dh".format(safe / DAY_SECONDS, (safe % DAY_SECONDS) / HOUR_SECONDS)
        } else {
            "%02dh %02dm".format(safe / HOUR_SECONDS, (safe % HOUR_SECONDS) / 60)
        }
    }

    fun percent(fraction: Double): Int = (fraction * 100).roundToInt()

    /** "353k/1000k", or "353k" while the window is not known. */
    fun context(usedTokens: Long, windowTokens: Long?): String {
        val used = "${(usedTokens / 1000.0).roundToInt()}k"
        return if (windowTokens == null || windowTokens <= 0) used else "$used/${(windowTokens / 1000.0).roundToInt()}k"
    }

    /** The home folder as `~`, and a long path cut to its last two folders. */
    fun shortPath(path: String, home: String): String {
        val tilded = if (home.isNotEmpty() && (path == home || path.startsWith("$home/"))) "~" + path.removePrefix(home) else path
        val parts = tilded.split("/").filter { it.isNotEmpty() }
        return if (tilded.length > MAX_PATH_CHARS && parts.size > 2) "…/" + parts.takeLast(2).joinToString("/") else tilded
    }

    private const val MAX_PATH_CHARS = 36
}
