package com.mahadi.claudesessions.ui

/**
 * One rendered piece of a message.
 *
 * A message is a list of these rather than one string because a fenced code block is a different
 * thing from the prose around it: it keeps its whitespace, it is shown in monospace, and it is the
 * unit people actually want to copy. Splitting at the fence is what lets each block carry its own
 * copy action instead of the whole message being one undivided wall.
 */
internal sealed interface MarkdownBlock {

    /** Prose, headings, lists, quotes and tables, already converted to Swing-safe HTML. */
    data class Prose(val html: String) : MarkdownBlock

    /** A fenced block, verbatim — the text is copied as it was written, never re-wrapped. */
    data class Code(val language: String?, val code: String) : MarkdownBlock
}

/**
 * The subset of Markdown that Claude Code actually emits.
 *
 * The terminal shows `**text**` in bold and a fence as a framed block, so a transcript that prints
 * the asterisks and backticks is not showing the same conversation. This converts the constructs
 * that really turn up — headings, both kinds of list, quotes, rules, tables, fences, and inline
 * bold/italic/code/links — and deliberately stops there. Reference links, footnotes, setext
 * headings and raw HTML never appear in this transcript, and every extra rule is one more way to
 * mangle text that was already fine.
 */
internal object Markdown {

    /** Marks where an inline code span was lifted out. Cannot occur in text: it is a control char. */
    private const val CODE_MARK = '\u0001'

    /** Marks where a bare web address was lifted out, the same way. */
    private const val URL_MARK = '\u0002'

    private val FENCE = Regex("^\\s{0,3}```+\\s*([A-Za-z0-9_+#.-]*)\\s*$")
    private val HEADING = Regex("^\\s*(#{1,6})\\s+(.*)$")
    private val BULLET = Regex("^(\\s*)[-*+]\\s+(.*)$")
    private val ORDERED = Regex("^(\\s*)\\d+[.)]\\s+(.*)$")
    private val QUOTE = Regex("^\\s*>\\s?(.*)$")
    private val RULE = Regex("^\\s*(-{3,}|\\*{3,}|_{3,})\\s*$")
    private val TABLE_DIVIDER = Regex("^\\s*\\|?[\\s:-]*-{2,}[\\s:|-]*\\|?\\s*$")

    private val CODE_SPAN = Regex("`([^`\\n]+)`")
    private val BOLD = Regex("\\*\\*(.+?)\\*\\*")
    private val ITALIC_STAR = Regex("(?<![\\w*])\\*(?!\\s)([^*\\n]+?)(?<!\\s)\\*(?![\\w*])")
    private val ITALIC_UNDERSCORE = Regex("(?<![\\w_])_(?!\\s)([^_\\n]+?)(?<!\\s)_(?![\\w_])")
    private val LINK = Regex("\\[([^\\]\\n]+)\\]\\(([^)\\s]+)\\)")

    /**
     * A web address written out as it is, such as an artifact link Claude prints after publishing.
     * Not one that is already the target or text of a `[text](address)` link. It stops at a space,
     * bracket, quote or escaped angle bracket, and a full stop or comma after it ends the sentence,
     * not the address. Runs on escaped text, so `&` in a query is already `&amp;`.
     */
    private val BARE_URL = Regex("(?<![\\w\\[\"'=/])(?<!\\]\\()https?://(?:(?!&gt;|&lt;)[^\\s()\\[\\]\"'])*(?<![.,:;!?*_])")

    fun parse(text: String): List<MarkdownBlock> {
        val blocks = ArrayList<MarkdownBlock>()
        val prose = ArrayList<String>()
        val code = ArrayList<String>()
        var inFence = false
        var fenceLanguage: String? = null

        for (line in text.lines()) {
            val fence = FENCE.matchEntire(line)
            when {
                !inFence && fence != null -> {
                    flushProse(prose, blocks)
                    inFence = true
                    fenceLanguage = fence.groupValues[1].takeIf { it.isNotBlank() }
                }

                inFence && fence != null && fence.groupValues[1].isBlank() -> {
                    blocks.add(MarkdownBlock.Code(fenceLanguage, code.joinToString("\n")))
                    code.clear()
                    inFence = false
                    fenceLanguage = null
                }

                inFence -> code.add(line)

                else -> prose.add(line)
            }
        }
        // An unclosed fence is normal here: a truncated tool result can end mid-block.
        if (inFence && code.isNotEmpty()) {
            blocks.add(MarkdownBlock.Code(fenceLanguage, code.joinToString("\n")))
        }
        flushProse(prose, blocks)
        return blocks
    }

    private fun flushProse(lines: MutableList<String>, blocks: MutableList<MarkdownBlock>) {
        if (lines.isNotEmpty()) {
            val html = proseToHtml(lines)
            if (html.isNotBlank()) blocks.add(MarkdownBlock.Prose(html))
        }
        lines.clear()
    }

    private fun proseToHtml(lines: List<String>): String {
        val html = StringBuilder()
        val paragraph = ArrayList<String>()
        var listTag: String? = null
        var inQuote = false

        fun closeParagraph() {
            if (paragraph.isEmpty()) return
            html.append("<p>").append(inlineHtml(paragraph.joinToString(" "))).append("</p>")
            paragraph.clear()
        }

        fun closeList() {
            listTag?.let { html.append("</").append(it).append(">") }
            listTag = null
        }

        fun closeQuote() {
            if (inQuote) html.append("</blockquote>")
            inQuote = false
        }

        fun closeAll() {
            closeParagraph()
            closeList()
            closeQuote()
        }

        fun openList(tag: String) {
            closeParagraph()
            closeQuote()
            if (listTag != tag) {
                closeList()
                html.append("<").append(tag).append(">")
                listTag = tag
            }
        }

        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            val heading = HEADING.matchEntire(line)
            val bullet = BULLET.matchEntire(line)
            val ordered = ORDERED.matchEntire(line)
            val quote = QUOTE.matchEntire(line)
            when {
                line.isBlank() -> {
                    closeAll()
                    index++
                }

                isTableStart(lines, index) -> {
                    closeAll()
                    index += appendTable(html, lines, index)
                }

                RULE.matches(line) -> {
                    closeAll()
                    html.append("<hr>")
                    index++
                }

                heading != null -> {
                    closeAll()
                    html.append("<p><b>").append(inlineHtml(heading.groupValues[2])).append("</b></p>")
                    index++
                }

                bullet != null -> {
                    openList("ul")
                    html.append("<li>").append(inlineHtml(bullet.groupValues[2])).append("</li>")
                    index++
                }

                ordered != null -> {
                    openList("ol")
                    html.append("<li>").append(inlineHtml(ordered.groupValues[2])).append("</li>")
                    index++
                }

                quote != null -> {
                    closeParagraph()
                    closeList()
                    if (!inQuote) {
                        html.append("<blockquote>")
                        inQuote = true
                    }
                    html.append(inlineHtml(quote.groupValues[1])).append("<br>")
                    index++
                }

                else -> {
                    closeList()
                    paragraph.add(line.trim())
                    index++
                }
            }
        }
        closeAll()
        return html.toString()
    }

    /** A table needs its divider row to be certain: a lone `|` line is far more often prose. */
    private fun isTableStart(lines: List<String>, index: Int): Boolean =
        lines[index].trimStart().startsWith("|") &&
            index + 1 < lines.size &&
            lines[index + 1].contains('-') &&
            TABLE_DIVIDER.matches(lines[index + 1])

    private fun appendTable(html: StringBuilder, lines: List<String>, start: Int): Int {
        html.append("<table border='1' cellspacing='0' cellpadding='4'><tr>")
        splitRow(lines[start]).forEach { html.append("<th>").append(inlineHtml(it)).append("</th>") }
        html.append("</tr>")

        var index = start + 2
        while (index < lines.size && lines[index].trimStart().startsWith("|")) {
            html.append("<tr>")
            splitRow(lines[index]).forEach { html.append("<td>").append(inlineHtml(it)).append("</td>") }
            html.append("</tr>")
            index++
        }
        html.append("</table>")
        return index - start
    }

    private fun splitRow(line: String): List<String> =
        line.trim().removePrefix("|").removeSuffix("|").split('|').map { it.trim() }

    /**
     * Inline spans, code first.
     *
     * Code is lifted out before anything else runs and put back last, so `**` inside a code span
     * stays literal — otherwise a shell snippet gets silently bolded and no longer says what the
     * author typed. Bold runs before italic for the same reason in reverse: `**` must be claimed
     * before a single-asterisk rule can bite into it. A bare web address is lifted out next, so
     * the `_` and `*` inside one stay part of the address instead of turning into italics.
     */
    private fun inlineHtml(raw: String): String {
        val codeSpans = ArrayList<String>()
        val addresses = ArrayList<String>()
        var working = escapeHtml(raw)
        working = CODE_SPAN.replace(working) { match ->
            codeSpans.add(match.groupValues[1])
            "$CODE_MARK${codeSpans.size - 1}$CODE_MARK"
        }
        working = BARE_URL.replace(working) { match ->
            addresses.add(match.value)
            "$URL_MARK${addresses.size - 1}$URL_MARK"
        }
        working = BOLD.replace(working) { "<b>${it.groupValues[1]}</b>" }
        working = ITALIC_STAR.replace(working) { "<i>${it.groupValues[1]}</i>" }
        working = ITALIC_UNDERSCORE.replace(working) { "<i>${it.groupValues[1]}</i>" }
        working = LINK.replace(working) { "<a href=\"${it.groupValues[2]}\">${it.groupValues[1]}</a>" }
        codeSpans.forEachIndexed { index, code ->
            working = working.replace("$CODE_MARK$index$CODE_MARK", "<code>$code</code>")
        }
        addresses.forEachIndexed { index, address ->
            working = working.replace("$URL_MARK$index$URL_MARK", "<a href=\"$address\">$address</a>")
        }
        return working
    }

    fun escapeHtml(raw: String): String =
        raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
