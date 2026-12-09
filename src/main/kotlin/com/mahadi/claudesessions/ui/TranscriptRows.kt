package com.mahadi.claudesessions.ui

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.ui.ColorUtil
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.mahadi.claudesessions.EntryImage
import com.mahadi.claudesessions.EntryKind
import com.mahadi.claudesessions.FileEdit
import com.mahadi.claudesessions.PermissionRequest
import com.mahadi.claudesessions.TranscriptEntry
import com.mahadi.claudesessions.fileEditsOf
import com.mahadi.claudesessions.stringOrNull
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.KeyStroke
import javax.swing.text.BadLocationException
import javax.swing.text.DefaultHighlighter
import javax.swing.text.JTextComponent

private const val RESULT_LINE_LIMIT = 12
private const val DIFF_CONTEXT_LINES = 2
private const val DIFF_LINE_LIMIT = 60
private const val HIGHLIGHT_LIMIT = 200
private const val PREVIEW_CHARS = 140

private val MATCH_PAINTER = DefaultHighlighter.DefaultHighlightPainter(ColorUtil.withAlpha(Ui.ATTENTION, 0.38))

/** Implemented by every row a conversation search can land on. */
internal interface SearchableRow {

    /** Everything about the row a person might search for, including parts not shown until opened. */
    val searchText: String

    fun markMatch(isMatch: Boolean)

    fun showQuery(query: String)
}

/**
 * Marks every occurrence of [query] inside a text component. The highlighter works on the
 * component's own document, so the same call covers prose, code and plain text alike.
 */
internal fun JTextComponent.highlightQuery(query: String) {
    highlighter.removeAllHighlights()
    if (query.isBlank()) return
    val haystack = try {
        document.getText(0, document.length)
    } catch (exception: BadLocationException) {
        return
    }
    var from = 0
    var count = 0
    while (count < HIGHLIGHT_LIMIT) {
        val hit = haystack.indexOf(query, from, ignoreCase = true)
        if (hit < 0) break
        highlighter.addHighlight(hit, hit + query.length, MATCH_PAINTER)
        from = hit + query.length
        count++
    }
}

internal fun showQueryIn(root: Component, query: String) {
    if (root is JTextComponent) root.highlightQuery(query)
    if (root is Container) root.components.forEach { showQueryIn(it, query) }
}

internal fun formatClock(millis: Long): String {
    val sameDay = SimpleDateFormat("yyyyMMdd").let { it.format(Date(millis)) == it.format(Date()) }
    return SimpleDateFormat(if (sameDay) "h:mm a" else "MMM d, h:mm a").format(Date(millis))
}

internal fun formatDuration(millis: Long): String {
    val totalSeconds = millis / 1000
    return when {
        totalSeconds < 60 -> "${totalSeconds}s"
        totalSeconds < 3600 -> "${totalSeconds / 60}m ${totalSeconds % 60}s"
        else -> "${totalSeconds / 3600}h ${totalSeconds % 3600 / 60}m"
    }
}

/**
 * A message from you or from Claude. Yours sits in a tinted bubble; Claude's sits straight on the
 * page, so a long session reads as a conversation instead of a stack of boxes.
 */
internal class MessageCard(val entry: TranscriptEntry, blocks: List<MarkdownBlock>) :
    Card(
        surface = if (entry.kind == EntryKind.USER) Ui.ACCENT_WASH else Ui.CARD_SURFACE,
        rail = if (entry.kind == EntryKind.USER) Ui.ACCENT else null,
        outlined = entry.kind == EntryKind.USER,
    ),
    SearchableRow {

    private val baseRail: Color? = if (entry.kind == EntryKind.USER) Ui.ACCENT else null

    override val searchText: String get() = entry.text

    init {
        val isUser = entry.kind == EntryKind.USER
        border = if (isUser) JBUI.Borders.empty(10, 16, 12, 14) else JBUI.Borders.empty(6, 12, 6, 12)

        val badges = JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
            isOpaque = false
            add(if (isUser) RoleBadge("You", Ui.ROLE_YOU) else RoleBadge("Claude", Ui.ROLE_CLAUDE))
            entry.timestampMillis?.let { millis ->
                add(JBLabel(formatClock(millis)).apply {
                    font = JBFont.small()
                    foreground = Ui.inkMuted
                })
            }
        }
        // FlowLayout keeps the chip at its own height; dropped straight into EAST, BorderLayout
        // would stretch it to the full height of the row.
        val copy = if (entry.text.isNotBlank()) CopyChip("Copy") { entry.text } else null
        val actions = JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.RIGHT, JBUI.scale(5), 0)).apply {
            isOpaque = false
            copy?.let(::add)
        }

        add(
            JBPanel<JBPanel<*>>(BorderLayout()).apply {
                isOpaque = false
                add(badges, BorderLayout.WEST)
                add(actions, BorderLayout.EAST)
            },
            BorderLayout.NORTH,
        )
        add(
            JBPanel<JBPanel<*>>(VerticalLayout(JBUI.scale(8))).apply {
                isOpaque = false
                border = JBUI.Borders.emptyTop(5)
                if (entry.text.isNotBlank()) add(messageBody(blocks, entry.text))
                if (entry.images.isNotEmpty()) add(imageRow(entry.images))
            },
            BorderLayout.CENTER,
        )
        copy?.let(::revealOnHover)
    }

    /**
     * Copy waits until the pointer is over the message: shown on every message at once it was
     * noise. Its room is kept while hidden, so the header does not move when it appears.
     */
    private fun revealOnHover(chip: JComponent) {
        chip.parent.preferredSize = chip.parent.preferredSize
        chip.isVisible = false
        val listener = object : MouseAdapter() {
            override fun mouseEntered(event: MouseEvent) {
                chip.isVisible = true
            }

            override fun mouseExited(event: MouseEvent) {
                chip.isVisible = getMousePosition(true) != null
            }
        }
        fun listenTo(component: Component) {
            component.addMouseListener(listener)
            if (component is Container) component.components.forEach(::listenTo)
        }
        listenTo(this)
    }

    private fun imageRow(images: List<EntryImage>): JComponent =
        JBPanel<JBPanel<*>>(OverflowRowLayout(JBUI.scale(8))).apply {
            isOpaque = false
            images.forEach { add(ImageThumb(it)) }
        }

    override fun markMatch(isMatch: Boolean) {
        rail = if (isMatch) Ui.ATTENTION else baseRail
    }

    override fun showQuery(query: String) = showQueryIn(this, query)
}

/**
 * A picture that came with a message, drawn at most 180 by 120 with a hairline edge so a white
 * screenshot does not dissolve into the card. When the copy could not be read it says what it was.
 */
internal class ImageThumb(private val image: EntryImage) : JComponent() {

    private val size: Dimension = run {
        val maxWidth = JBUI.scale(THUMB_MAX_WIDTH)
        val maxHeight = JBUI.scale(THUMB_MAX_HEIGHT)
        val preview = image.preview
        if (preview == null) {
            Dimension(JBUI.scale(96), JBUI.scale(56))
        } else {
            val ratio = minOf(maxWidth.toDouble() / preview.width, maxHeight.toDouble() / preview.height, 1.0)
            Dimension((preview.width * ratio).toInt().coerceAtLeast(1), (preview.height * ratio).toInt().coerceAtLeast(1))
        }
    }

    init {
        isOpaque = false
        toolTipText = image.mediaType.takeIf { it.isNotBlank() }
    }

    override fun getPreferredSize(): Dimension = size

    override fun getMinimumSize(): Dimension = size

    override fun getMaximumSize(): Dimension = size

    override fun paintComponent(graphics: Graphics) {
        val canvas = Ui.antialiased(graphics.create())
        try {
            val radius = JBUI.scale(8)
            val preview = image.preview
            if (preview == null) {
                canvas.color = Ui.CHIP_SURFACE
                canvas.fillRoundRect(0, 0, width - 1, height - 1, radius, radius)
                canvas.color = Ui.inkMuted
                canvas.font = JBFont.small()
                val metrics = canvas.fontMetrics
                canvas.drawString("Image", (width - metrics.stringWidth("Image")) / 2, (height - metrics.height) / 2 + metrics.ascent)
            } else {
                val clip = canvas.clip
                // clip(), not clip =: setting the clip throws away the scroll pane's, and the picture
                // was then drawn outside the conversation, over the reply box, while scrolling.
                canvas.clip(java.awt.geom.RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), radius.toFloat(), radius.toFloat()))
                canvas.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                canvas.drawImage(preview, 0, 0, width, height, null)
                canvas.clip = clip
            }
            canvas.color = Ui.CARD_BORDER
            canvas.drawRoundRect(0, 0, width - 1, height - 1, radius, radius)
        } finally {
            canvas.dispose()
        }
    }
}

private const val THUMB_MAX_WIDTH = 180
private const val THUMB_MAX_HEIGHT = 120

internal fun messageBody(blocks: List<MarkdownBlock>, fallbackText: String): JComponent =
    JBPanel<JBPanel<*>>(VerticalLayout(JBUI.scale(6))).apply {
        isOpaque = false
        if (blocks.isEmpty()) {
            add(CodeText(null, fallbackText, monospace = false))
        } else {
            blocks.forEach { block ->
                when (block) {
                    is MarkdownBlock.Prose -> add(ProseText(block.html))
                    is MarkdownBlock.Code -> add(CodeBlockView(block.language, block.code))
                }
            }
        }
    }

/**
 * A fenced code block: the language it was tagged with, a copy action for exactly this block, and
 * the code itself, coloured by the IDE's own lexer for that language.
 */
internal class CodeBlockView(language: String?, code: String) : Card(8, Ui.CODE_SURFACE) {

    init {
        border = JBUI.Borders.empty(6, 10, 8, 8)

        val header = JBPanel<JBPanel<*>>(BorderLayout()).apply {
            isOpaque = false
            add(
                JBLabel(language ?: "text").apply {
                    font = JBFont.small()
                    foreground = Ui.inkMuted
                },
                BorderLayout.WEST,
            )
            add(
                JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
                    isOpaque = false
                    add(CopyChip("Copy") { code })
                },
                BorderLayout.EAST,
            )
        }

        add(header, BorderLayout.NORTH)
        add(
            JBPanel<JBPanel<*>>(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.emptyTop(3)
                add(CodeText(language, code), BorderLayout.CENTER)
            },
            BorderLayout.CENTER,
        )
    }
}

/**
 * The one line a tool call or a thought takes while closed: a status dot, a name, what it was
 * about, and a chevron.
 *
 * Everything is painted rather than assembled from labels. A long session has thousands of these,
 * and one painted component is a fraction of the cost of a panel holding three labels and an icon.
 */
internal class RowHeader(private val onToggle: () -> Unit) : JComponent() {

    var dotColor: Color = Ui.inkMuted
        set(value) {
            field = value
            repaint()
        }

    var title: String = ""
        set(value) {
            field = value
            repaint()
        }

    var subtitle: String = ""
        set(value) {
            field = value
            repaint()
        }

    /** Short figures on the right, each in its own colour: "+12" and "-3" for an edit, "4s" for a thought. */
    var trailing: List<Pair<String, Color>> = emptyList()
        set(value) {
            field = value
            repaint()
        }

    var expanded: Boolean = false
        set(value) {
            field = value
            repaint()
        }

    /** For a row whose opened body starts with the same words its preview shows. */
    var hideSubtitleWhenExpanded: Boolean = false

    var matched: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }

    private var hovered = false

    private val titleFont = JBFont.label().asBold()
    private val subtitleFont = JBFont.create(Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(12f)))

    init {
        isOpaque = false
        isFocusable = true
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(event: MouseEvent) {
                hovered = true
                repaint()
            }

            override fun mouseExited(event: MouseEvent) {
                hovered = false
                repaint()
            }

            override fun mouseReleased(event: MouseEvent) {
                if (contains(event.point)) onToggle()
            }
        })
        val toggle = object : AbstractAction() {
            override fun actionPerformed(event: java.awt.event.ActionEvent?) = onToggle()
        }
        getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "toggle")
        getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), "toggle")
        actionMap.put("toggle", toggle)
        addFocusListener(object : java.awt.event.FocusAdapter() {
            override fun focusGained(event: java.awt.event.FocusEvent?) = repaint()

            override fun focusLost(event: java.awt.event.FocusEvent?) = repaint()
        })
    }

    private fun rowHeight(): Int = getFontMetrics(titleFont).height + JBUI.scale(10)

    override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(200), rowHeight())

    override fun getMinimumSize(): Dimension = Dimension(0, rowHeight())

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, rowHeight())

    override fun paintComponent(graphics: Graphics) {
        val canvas = Ui.antialiased(graphics.create())
        try {
            val radius = JBUI.scale(6)
            when {
                matched -> {
                    canvas.color = ColorUtil.withAlpha(Ui.ATTENTION, 0.2)
                    canvas.fillRoundRect(0, 0, width, height, radius, radius)
                }

                hovered -> {
                    canvas.color = Ui.TRACK
                    canvas.fillRoundRect(0, 0, width, height, radius, radius)
                }
            }
            if (hasFocus()) {
                canvas.color = Ui.ACCENT
                canvas.drawRoundRect(0, 0, width - 1, height - 1, radius, radius)
            }

            val left = JBUI.scale(10)
            val dot = JBUI.scale(7)
            canvas.color = dotColor
            canvas.fillOval(left, (height - dot) / 2, dot, dot)

            var cursorX = left + dot + JBUI.scale(8)
            val rightEdge = width - JBUI.scale(10)

            val chevronRoom = JBUI.scale(18)
            var trailingLeft = rightEdge - chevronRoom
            canvas.font = subtitleFont
            val trailingMetrics = canvas.fontMetrics
            for ((text, color) in trailing.asReversed()) {
                trailingLeft -= trailingMetrics.stringWidth(text) + JBUI.scale(6)
                canvas.color = color
                canvas.drawString(text, trailingLeft, (height - trailingMetrics.height) / 2 + trailingMetrics.ascent)
            }

            canvas.font = titleFont
            val titleMetrics = canvas.fontMetrics
            canvas.color = Ui.ink
            canvas.drawString(title, cursorX, (height - titleMetrics.height) / 2 + titleMetrics.ascent)
            cursorX += titleMetrics.stringWidth(title) + JBUI.scale(10)

            if (!(expanded && hideSubtitleWhenExpanded)) {
                canvas.font = subtitleFont
                val subtitleMetrics = canvas.fontMetrics
                canvas.color = Ui.inkMuted
                canvas.drawString(
                    fitted(subtitle, trailingLeft - cursorX - JBUI.scale(8)),
                    cursorX,
                    (height - subtitleMetrics.height) / 2 + subtitleMetrics.ascent,
                )
            }

            paintChevron(canvas, rightEdge - JBUI.scale(8), height / 2)
        } finally {
            canvas.dispose()
        }
    }

    private fun fitted(text: String, room: Int): String {
        if (room <= 0) return ""
        val metrics = getFontMetrics(subtitleFont)
        if (metrics.stringWidth(text) <= room) return text
        var cut = text.length
        while (cut > 0 && metrics.stringWidth(text.substring(0, cut) + "…") > room) cut--
        return if (cut == 0) "" else text.substring(0, cut) + "…"
    }

    private fun paintChevron(canvas: java.awt.Graphics2D, centerX: Int, centerY: Int) {
        canvas.color = Ui.inkMuted
        canvas.stroke = BasicStroke(JBUI.scale(1).toFloat() * 1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        val reach = JBUI.scale(3)
        if (expanded) {
            canvas.drawLine(centerX - reach, centerY - reach / 2, centerX, centerY + reach / 2 + 1)
            canvas.drawLine(centerX, centerY + reach / 2 + 1, centerX + reach, centerY - reach / 2)
        } else {
            canvas.drawLine(centerX - reach / 2, centerY - reach, centerX + reach / 2 + 1, centerY)
            canvas.drawLine(centerX + reach / 2 + 1, centerY, centerX - reach / 2, centerY + reach)
        }
    }
}

/**
 * A row that is one line until opened, and whose body is not built until the first time it is.
 *
 * Most of a session is tool calls and thinking, and almost none of it is ever opened, so
 * deferring the body is what keeps a long transcript cheap to show.
 */
internal abstract class ExpandableRow : JBPanel<ExpandableRow>(BorderLayout()), SearchableRow {

    protected val header = RowHeader { toggle() }
    private var body: JComponent? = null
    private var currentQuery = ""

    var expanded: Boolean = false
        private set

    init {
        isOpaque = false
        add(header, BorderLayout.NORTH)
    }

    protected abstract fun buildBody(): JComponent

    fun toggle() {
        expanded = !expanded
        header.expanded = expanded
        val shown = if (expanded) body ?: buildBody().also { body = it; showQueryIn(it, currentQuery) } else null
        body?.let(::remove)
        shown?.let { add(it, BorderLayout.CENTER) }
        revalidate()
        repaint()
    }

    /** For content that arrived after the row was built, like the result of a tool call. */
    protected fun rebuildBody() {
        val old = body ?: return
        remove(old)
        body = null
        if (expanded) {
            body = buildBody().also { showQueryIn(it, currentQuery) }
            add(body, BorderLayout.CENTER)
        }
        revalidate()
        repaint()
    }

    override fun markMatch(isMatch: Boolean) {
        header.matched = isMatch
    }

    override fun showQuery(query: String) {
        currentQuery = query
        body?.let { showQueryIn(it, query) }
    }

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
}

/** One tool call, paired with its result once that arrives. */
internal class ToolRow(val entry: TranscriptEntry) : ExpandableRow() {

    private var result: TranscriptEntry? = null

    override val searchText: String
        get() = listOfNotNull(entry.text, entry.detail, result?.text).joinToString("\n")

    init {
        header.title = entry.toolName ?: "tool"
        header.subtitle = entry.text.removePrefix("${entry.toolName}:").trim().takeIf { entry.text != entry.toolName }.orEmpty()
        header.trailing = diffSummary(entry.edits)
    }

    fun attachResult(resultEntry: TranscriptEntry) {
        result = resultEntry
        header.dotColor = if (resultEntry.isError) Ui.BAD else Ui.GOOD
        rebuildBody()
    }

    override fun buildBody(): JComponent = JBPanel<JBPanel<*>>(VerticalLayout(JBUI.scale(6))).apply {
        isOpaque = false
        border = JBUI.Borders.empty(2, 25, 8, 8)
        if (entry.edits.isNotEmpty()) {
            entry.edits.forEach { add(DiffView(it)) }
        } else {
            entry.detail?.let { add(CodeText(null, it, muted = false)) }
        }
        result?.let { add(ResultView(it.text, it.truncated, it.isError)) }
    }

    private fun diffSummary(edits: List<FileEdit>): List<Pair<String, Color>> {
        if (edits.isEmpty()) return emptyList()
        val rows = edits.flatMap(::diffRows)
        val added = rows.count { it.kind == DiffKind.ADDED }
        val removed = rows.count { it.kind == DiffKind.REMOVED }
        return listOfNotNull(
            ("+$added" to Ui.GOOD).takeIf { added > 0 },
            ("-$removed" to Ui.BAD).takeIf { removed > 0 },
        )
    }
}

/** Claude's reasoning, folded away: it is the route to the answer, not the answer. */
internal class ThinkingRow(private val entry: TranscriptEntry) : ExpandableRow() {

    override val searchText: String get() = entry.text

    init {
        header.title = "Thinking"
        header.hideSubtitleWhenExpanded = true
        header.subtitle = entry.text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty().take(PREVIEW_CHARS)
        entry.thinkingMillis?.let { header.trailing = listOf(formatDuration(it) to Ui.inkMuted) }
    }

    override fun buildBody(): JComponent = JBPanel<JBPanel<*>>(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.empty(2, 25, 8, 8)
        add(CodeText(null, entry.text, monospace = false, muted = true), BorderLayout.CENTER)
    }
}

/** The run of tool calls and thoughts between two messages, kept together on one quiet surface. */
internal class ActivityGroup : Card(8, Ui.CODE_SURFACE) {

    private val rows = JBPanel<JBPanel<*>>(VerticalLayout(0)).apply { isOpaque = false }

    init {
        border = JBUI.Borders.empty(2, 3)
        add(rows, BorderLayout.CENTER)
    }

    fun addRow(row: JComponent) {
        rows.add(row)
    }
}

internal enum class DiffKind { CONTEXT, ADDED, REMOVED, GAP }

internal data class DiffRow(val kind: DiffKind, val text: String)

/**
 * The lines an edit changed, with a little of what surrounds them.
 *
 * An edit arrives as "this text" and "that text", usually with most lines in common, so lines that
 * match at the start and end are trimmed off and shown only as two lines of context. Without that a
 * one-word change in a twenty-line block would show forty red and green lines.
 */
internal fun diffRows(edit: FileEdit): List<DiffRow> {
    val oldLines = if (edit.oldText.isEmpty()) emptyList() else edit.oldText.split('\n')
    val newLines = if (edit.newText.isEmpty()) emptyList() else edit.newText.split('\n')

    var prefix = 0
    while (prefix < oldLines.size && prefix < newLines.size && oldLines[prefix] == newLines[prefix]) prefix++
    var suffix = 0
    while (suffix < oldLines.size - prefix && suffix < newLines.size - prefix &&
        oldLines[oldLines.size - 1 - suffix] == newLines[newLines.size - 1 - suffix]
    ) {
        suffix++
    }

    val rows = ArrayList<DiffRow>()
    oldLines.subList(maxOf(0, prefix - DIFF_CONTEXT_LINES), prefix).forEach { rows.add(DiffRow(DiffKind.CONTEXT, it)) }
    addCapped(rows, DiffKind.REMOVED, oldLines.subList(prefix, oldLines.size - suffix))
    addCapped(rows, DiffKind.ADDED, newLines.subList(prefix, newLines.size - suffix))
    oldLines.subList(oldLines.size - suffix, minOf(oldLines.size, oldLines.size - suffix + DIFF_CONTEXT_LINES))
        .forEach { rows.add(DiffRow(DiffKind.CONTEXT, it)) }
    return rows
}

private fun addCapped(rows: MutableList<DiffRow>, kind: DiffKind, lines: List<String>) {
    lines.take(DIFF_LINE_LIMIT).forEach { rows.add(DiffRow(kind, it)) }
    if (lines.size > DIFF_LINE_LIMIT) rows.add(DiffRow(DiffKind.GAP, "… ${lines.size - DIFF_LINE_LIMIT} more lines"))
}

/**
 * An edit as red and green lines. HTML rather than painted rows because long lines must wrap, and
 * the text pane already does that.
 */
internal class DiffView(edit: FileEdit) : WrappedTextPane() {

    init {
        editorKit = HTMLEditorKitBuilder.simple()
        putClientProperty(HONOR_DISPLAY_PROPERTIES, true)
        configure()
        font = JBFont.create(Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(12f)))
        foreground = Ui.ink
        text = html(edit)
        caretPosition = 0
    }

    private fun html(edit: FileEdit): String {
        val added = ColorUtil.toHex(ColorUtil.mix(Ui.CODE_SURFACE, Ui.GOOD, 0.22))
        val removed = ColorUtil.toHex(ColorUtil.mix(Ui.CODE_SURFACE, Ui.BAD, 0.22))
        val rows = diffRows(edit).joinToString("") { row ->
            val (background, sign) = when (row.kind) {
                DiffKind.ADDED -> added to "+"
                DiffKind.REMOVED -> removed to "-"
                else -> null to "&nbsp;"
            }
            val cell = if (background == null) "" else " bgcolor='#$background'"
            val color = if (row.kind == DiffKind.CONTEXT || row.kind == DiffKind.GAP) " color='#${ColorUtil.toHex(Ui.inkMuted)}'" else ""
            "<tr><td$cell width='14'>$sign</td><td$cell><font$color>${preserveIndent(row.text)}</font></td></tr>"
        }
        val path = Markdown.escapeHtml(edit.path)
        return "<html><body style='margin:0'><p style='margin:0 0 3 0'><font color='#${ColorUtil.toHex(Ui.inkMuted)}'>$path</font></p>" +
            "<table width='100%' cellspacing='0' cellpadding='1'>$rows</table></body></html>"
    }

    /** HTML collapses runs of spaces, which would flatten the indentation that makes code readable. */
    private fun preserveIndent(line: String): String {
        val indent = line.takeWhile { it == ' ' || it == '\t' }
        val spaces = indent.replace("\t", "    ").length
        return "&nbsp;".repeat(spaces) + Markdown.escapeHtml(line.substring(indent.length))
    }
}

/** A tool's output: the first lines, and the rest behind one click if there are many. */
internal class ResultView(text: String, truncated: Boolean, isError: Boolean) :
    JBPanel<ResultView>(VerticalLayout(JBUI.scale(4))) {

    init {
        isOpaque = false
        val lines = text.lines()
        val folded = lines.take(RESULT_LINE_LIMIT).joinToString("\n")
        val body = CodeText(null, folded, muted = !isError)
        add(body)

        if (lines.size > RESULT_LINE_LIMIT) {
            var showingAll = false
            lateinit var toggle: ActionChip
            toggle = ActionChip("Show all ${lines.size} lines") {
                showingAll = !showingAll
                body.text = if (showingAll) text else folded
                toggle.setLabel(if (showingAll) "Show less" else "Show all ${lines.size} lines")
                revalidate()
                repaint()
            }
            add(JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                isOpaque = false
                add(toggle)
            })
        }
        if (truncated) add(Ui.mutedRow("… output truncated; resume the session to see the rest"))
    }
}

/** A line of small print between rows: an interruption, or something that went wrong. */
internal class NoteRow(text: String, tone: Color? = null, action: JComponent? = null) : Card(8, Ui.CODE_SURFACE, tone) {

    init {
        border = JBUI.Borders.empty(6, if (tone != null) 14 else 10, 6, 10)
        add(CodeText(null, text, monospace = false, muted = tone == null), BorderLayout.CENTER)
        // Under the text, not beside it: the text is measured at the card's full width, so a button
        // taking some of that width afterwards would leave the last lines cut off.
        action?.let { button ->
            val underneath = JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                isOpaque = false
                border = JBUI.Borders.emptyTop(8)
                add(button)
            }
            add(underneath, BorderLayout.SOUTH)
        }
    }
}

/** What a slash command printed. A card of its own and not a folded row, because the answer is the whole point of typing it. */
internal class CommandOutputRow(text: String) : Card(8, Ui.CODE_SURFACE) {

    init {
        border = JBUI.Borders.empty(8, 12)
        add(CodeText(null, text, monospace = true, muted = false), BorderLayout.CENTER)
    }
}

/** "Worked for 1m 14s": how long Claude took over the answer above it. */
internal class WorkedRow : JBLabel() {

    init {
        font = JBFont.small()
        foreground = Ui.inkMuted
        border = JBUI.Borders.empty(2, 4, 0, 0)
        isVisible = false
    }

    fun show(durationMillis: Long, finishedAtMillis: Long?) {
        text = buildString {
            append("Worked for ").append(formatDuration(durationMillis))
            finishedAtMillis?.let { append("  ·  done ").append(formatClock(it)) }
        }
        isVisible = true
    }
}

/** Claude's reply as it is being written, replaced by the real message once that is saved. */
internal class LiveReplyCard : Card(surface = Ui.CARD_SURFACE, outlined = false) {

    private val body = JBPanel<JBPanel<*>>(VerticalLayout(JBUI.scale(6))).apply { isOpaque = false }

    init {
        border = JBUI.Borders.empty(6, 12, 6, 12)
        add(
            JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                isOpaque = false
                add(RoleBadge("Claude", Ui.ROLE_CLAUDE))
            },
            BorderLayout.NORTH,
        )
        add(body.apply { border = JBUI.Borders.emptyTop(5) }, BorderLayout.CENTER)
    }

    /** A half-written reply may stop mid-fence, so code is shown plain here and coloured once it is final. */
    fun showText(text: String) {
        body.removeAll()
        Markdown.parse(text).forEach { block ->
            when (block) {
                is MarkdownBlock.Prose -> body.add(ProseText(block.html))
                is MarkdownBlock.Code -> body.add(CodeText(null, block.code))
            }
        }
        revalidate()
        repaint()
    }
}

/**
 * Claude asking before it acts. Shown in the conversation, at the point it is waiting, with the
 * change in front of you rather than described.
 */
internal class PermissionCard(
    request: PermissionRequest,
    onAllow: (rememberSuggestions: Boolean) -> Unit,
    onDeny: () -> Unit,
) : Card(surface = Ui.CARD_SURFACE, rail = Ui.ATTENTION) {

    init {
        border = JBUI.Borders.empty(10, 16, 10, 12)

        val heading = JBLabel("Claude wants to use ${request.displayName}").apply {
            font = JBFont.label().asBold()
        }
        add(heading, BorderLayout.NORTH)
        add(preview(request).apply { border = JBUI.Borders.empty(6, 0, 8, 0) }, BorderLayout.CENTER)

        val buttons = JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(ActionChip("Allow", primary = true) { onAllow(false) })
            rememberLabel(request.suggestions)?.let { label -> add(ActionChip(label) { onAllow(true) }) }
            add(ActionChip("Deny") { onDeny() })
        }
        add(buttons, BorderLayout.SOUTH)
    }

    private fun preview(request: PermissionRequest): JComponent {
        val panel = JBPanel<JBPanel<*>>(VerticalLayout(JBUI.scale(6))).apply { isOpaque = false }
        val edits = fileEditsOf(request.toolName, request.input)
        val command = request.input.stringOrNull("command")
        val plan = request.input.stringOrNull("plan")
        when {
            edits.isNotEmpty() -> edits.forEach { panel.add(DiffView(it)) }
            command != null -> panel.add(CodeText(null, command))
            plan != null -> Markdown.parse(plan).forEach { block ->
                when (block) {
                    is MarkdownBlock.Prose -> panel.add(ProseText(block.html))
                    is MarkdownBlock.Code -> panel.add(CodeText(null, block.code))
                }
            }

            else -> panel.add(CodeText(null, request.description ?: request.input.toString(), muted = true))
        }
        return panel
    }

    /** Claude Code's own offer, worded for a person: "accept edits for this session", "always allow this". */
    private fun rememberLabel(suggestions: JsonArray): String? {
        val first = suggestions.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return when (first.stringOrNull("type")) {
            "setMode" -> if (first.stringOrNull("mode") == "acceptEdits") "Allow and accept edits this session" else "Allow and switch mode"
            "addRules" -> "Always allow this"
            else -> "Allow and remember"
        }
    }
}
