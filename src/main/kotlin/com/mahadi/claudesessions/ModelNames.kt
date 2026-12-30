package com.mahadi.claudesessions

/** A model the input bar offers: the id Claude Code is started with, and the name a person reads. */
internal data class ModelChoice(val id: String, val label: String)

private const val FAMILIES = "opus|sonnet|haiku|fable"
private val NEW_STYLE = Regex("^($FAMILIES)-(\\d+)(?:-(\\d{1,2}))?(?:-\\d{8})?$")
private val OLD_STYLE = Regex("^(\\d+)(?:-(\\d{1,2}))?-($FAMILIES)(?:-\\d{8})?$")

private val SUPERSEDED = mapOf("claude-opus-5-5" to "claude-opus-5-6", "claude-sonnet-5-5" to "claude-sonnet-5-6")

/**
 * Model ids as a person reads them: `claude-sonnet-5-5` is "Sonnet 5.5".
 *
 * The picks are explicit ids rather than the short names `opus` and `sonnet`, because a short name
 * means whatever Claude Code resolves it to today, and the label next to it could then be wrong.
 * The cost is that this list needs a new row when a new model ships; a session's own model is
 * always shown in the box whether or not it is listed here.
 */
internal object ModelNames {

    val CHOICES: List<ModelChoice> = listOf(
        ModelChoice("claude-fable-5-2", "Fable 5.2"),
        ModelChoice("claude-opus-5-6", "Opus 5.6"),
        ModelChoice("claude-sonnet-5-6", "Sonnet 5.6"),
        ModelChoice("claude-haiku-5-5", "Haiku 5.5"),
    )

    /** "Sonnet 5.5" for a model id or short name, or null when nothing was given. An id it cannot read is returned as it is. */
    fun label(raw: String?): String? {
        val cleaned = raw?.trim()?.lowercase()?.substringBefore('[')?.removePrefix("claude-")?.takeIf { it.isNotEmpty() } ?: return null
        NEW_STYLE.matchEntire(cleaned)?.let { return named(it.groupValues[1], it.groupValues[2], it.groupValues[3]) }
        OLD_STYLE.matchEntire(cleaned)?.let { return named(it.groupValues[3], it.groupValues[1], it.groupValues[2]) }
        if (Regex(FAMILIES).matches(cleaned)) return cleaned.replaceFirstChar { it.uppercase() }
        return raw.trim()
    }

    /**
     * What an earlier version of the box saved, brought up to date. It stored the short names
     * (`sonnet`), which now map to the listed model of that family. A pick that a newer model has
     * replaced in the list moves up to that one; any other id is kept as it is.
     */
    fun migrated(saved: String?): String? {
        if (saved.isNullOrBlank()) return null
        SUPERSEDED[saved]?.let { return it }
        return CHOICES.firstOrNull { it.id.contains("-${saved.lowercase()}-") }?.id ?: saved
    }

    private fun named(family: String, major: String, minor: String): String =
        family.replaceFirstChar { it.uppercase() } + " " + major + if (minor.isEmpty()) "" else ".$minor"
}
