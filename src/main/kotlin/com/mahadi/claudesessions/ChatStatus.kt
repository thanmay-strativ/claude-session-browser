package com.mahadi.claudesessions

import java.time.DateTimeException
import java.time.Instant
import java.time.Month
import java.time.ZoneId
import java.time.ZonedDateTime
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

    /** When a report last arrived in this IDE run; zero until one does, so a saved figure from before counts as old. */
    @Volatile
    var updatedAtMillis: Long = 0
        private set

    fun current(): RateLimits? = latest ?: RateLimits.decode(SessionSettings.chatOption(SETTING)).also { latest = it }

    fun update(reported: RateLimits) {
        val merged = current()?.mergedWith(reported) ?: reported
        latest = merged
        updatedAtMillis = System.currentTimeMillis()
        SessionSettings.setChatOption(SETTING, merged.encode())
    }
}

/**
 * Reads what `claude -p /usage` prints, which is the one way to learn the limits without sending a message:
 *
 *     Current session: 49% used · resets Dec 7 at 2:10pm (Asia/Dhaka)
 *     Current week (all models): 51% used · resets Dec 8 at 6pm (Asia/Dhaka)
 *
 * It is prose meant for people, so anything that does not look like this gives nothing rather than a wrong figure.
 */
internal object UsageText {

    private val LIMIT_LINE = Regex("""(Current session|Current week \(all models\)):\s*(\d+)% used(?:.*?resets\s+(.+))?""")
    private val RESET_TIME = Regex("""(?:([A-Za-z]{3,9})\s+(\d{1,2})\s+at\s+)?(\d{1,2})(?::(\d{2}))?\s*([ap]m)\s*\(([^)]+)\)""", RegexOption.IGNORE_CASE)
    private const val SECONDS_PER_DAY = 86_400L

    fun parse(text: String, nowSeconds: Long): RateLimits? {
        val windows = LIMIT_LINE.findAll(text).associate { match ->
            val used = match.groupValues[2].toDouble() / 100
            val resets = match.groupValues[3].takeIf { it.isNotBlank() }?.let { resetSeconds(it.trim(), nowSeconds) }
            match.groupValues[1] to resets?.let { RateWindow(used, it) }
        }
        val limits = RateLimits(windows["Current session"], windows["Current week (all models)"])
        return limits.takeIf { it.fiveHour != null || it.sevenDay != null }
    }

    /** "Dec 7 at 2:10pm (Asia/Dhaka)", or "2:10pm (Asia/Dhaka)" for the next such time today or tomorrow. */
    private fun resetSeconds(text: String, nowSeconds: Long): Long? {
        val parts = RESET_TIME.matchEntire(text)?.groupValues ?: return null
        return try {
            val zone = ZoneId.of(parts[6])
            val now = Instant.ofEpochSecond(nowSeconds).atZone(zone)
            val hour = parts[3].toInt() % 12 + if (parts[5].equals("pm", ignoreCase = true)) 12 else 0
            val minute = parts[4].ifEmpty { "0" }.toInt()
            val month = parts[1].takeIf { it.isNotEmpty() }?.let(::monthOf)
            val reset = if (month == null) {
                val today = now.toLocalDate().atTime(hour, minute).atZone(zone)
                if (today.isAfter(now)) today else today.plusDays(1)
            } else {
                val thisYear = ZonedDateTime.of(now.year, month.value, parts[2].toInt(), hour, minute, 0, 0, zone)
                if (thisYear.toEpochSecond() < nowSeconds - SECONDS_PER_DAY) thisYear.plusYears(1) else thisYear
            }
            reset.toEpochSecond()
        } catch (ignored: DateTimeException) {
            null
        }
    }

    private fun monthOf(name: String): Month? = Month.values().firstOrNull { it.name.startsWith(name.take(3).uppercase()) }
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
