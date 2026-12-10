package com.mahadi.claudesessions.ui

import com.intellij.ui.ColorUtil
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.mahadi.claudesessions.AskedQuestion
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.geom.Path2D
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.DocumentEvent

/** Bold paints a few pixels wider than it measures; see [WrappedTextPane.measureSlack]. */
private const val BOLD_MEASURE_SLACK = 8

/** How long a question may wait for Claude Code before the card says why it cannot be answered yet. */
private const val WAITING_HINT_MILLIS = 1500

/**
 * Claude asking you to choose, shown in the conversation where it is waiting. Each question lists
 * its options as rows you click (one for a single choice, any number for a multiple choice), and
 * every question ends with an "Other" row that opens a box to type your own answer. **Send answer**
 * wakes up once every question has one; **Skip** leaves them unanswered, and Claude carries on
 * knowing you did not answer.
 *
 * The card is shown as soon as Claude writes the question, which can be before Claude Code asks
 * whether the question may be put to you: a hook on `AskUserQuestion` (a notch app that shows the
 * question itself) holds that request. Until [bind] connects the card to the request, Send and Skip
 * are quiet and, after a moment, a line says what is being waited for. Rows can be picked meanwhile.
 */
internal class QuestionCard(
    private val questions: List<AskedQuestion>,
    onAnswer: ((Map<String, String>) -> Unit)? = null,
    onSkip: (() -> Unit)? = null,
) : Card(surface = Ui.CARD_SURFACE, rail = Ui.ACCENT) {

    private var answerHandler = onAnswer
    private var skipHandler = onSkip

    /** True once Claude Code is waiting for the answer, so Send and Skip do something. */
    val isLive: Boolean get() = answerHandler != null

    private val blocks = questions.map { asked -> QuestionBlock(asked) { refresh() } }
    private val sendChip = ActionChip("Send answer", primary = true) { answers()?.let { given -> answerHandler?.invoke(given) } }
    private val skipChip = ActionChip("Skip") { skipHandler?.invoke() }
    private val leftLabel = JBLabel().apply {
        font = JBFont.small()
        foreground = Ui.inkMuted
    }
    private val waitingHint = ProseText(
        "<font size=\"-1\" color=\"#${ColorUtil.toHex(Ui.inkMuted)}\">Waiting for Claude Code to ask for your answer. " +
            "If another app, such as a notch, is showing this question, answer it there, " +
            "or choose its Reply in terminal and answer here.</font>",
    ).apply { isVisible = false }
    private val hintTimer = Timer(WAITING_HINT_MILLIS) { revealWaitingHint() }.apply { isRepeats = false }

    init {
        border = JBUI.Borders.empty(10, 16, 12, 12)

        val heading = if (questions.size == 1) "Claude has a question" else "Claude has ${questions.size} questions"
        add(JBLabel(heading).apply { font = JBFont.label().asBold() }, BorderLayout.NORTH)
        add(
            JBPanel<JBPanel<*>>(VerticalLayout(JBUI.scale(16))).apply {
                isOpaque = false
                border = JBUI.Borders.empty(8, 0, 12, 0)
                blocks.forEach { add(it) }
            },
            BorderLayout.CENTER,
        )
        add(
            JBPanel<JBPanel<*>>(VerticalLayout(JBUI.scale(6))).apply {
                isOpaque = false
                add(JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                    isOpaque = false
                    add(sendChip)
                    add(skipChip)
                    add(leftLabel)
                })
                add(waitingHint)
            },
            BorderLayout.SOUTH,
        )
        refresh()
    }

    internal fun revealWaitingHint() {
        if (isLive) return
        waitingHint.isVisible = true
        revalidate()
        repaint()
    }

    /** Claude Code is now waiting for the answer: Send and Skip start working. */
    fun bind(onAnswer: (Map<String, String>) -> Unit, onSkip: () -> Unit) {
        answerHandler = onAnswer
        skipHandler = onSkip
        hintTimer.stop()
        waitingHint.isVisible = false
        refresh()
        revalidate()
        repaint()
    }

    override fun addNotify() {
        super.addNotify()
        if (!isLive) hintTimer.start()
    }

    override fun removeNotify() {
        hintTimer.stop()
        super.removeNotify()
    }

    /** What was chosen for every question, keyed by the question's text, or null while any question has no answer yet. */
    fun answers(): Map<String, String>? {
        val given = blocks.map { it.answer() }
        if (given.any { it == null }) return null
        return questions.map { it.question }.zip(given.filterNotNull()).toMap()
    }

    internal val choiceRows: List<ChoiceRow> get() = blocks.flatMap { it.choices }

    private fun refresh() {
        val unanswered = blocks.count { it.answer() == null }
        sendChip.isEnabled = isLive && unanswered == 0
        skipChip.isEnabled = isLive
        leftLabel.text = if (unanswered == 0 || questions.size == 1) "" else "$unanswered left"
    }
}

/** One question: its heading, the question, and a row for each option plus "Other". */
private class QuestionBlock(
    private val asked: AskedQuestion,
    private val onChange: () -> Unit,
) : JBPanel<QuestionBlock>(VerticalLayout(JBUI.scale(6))) {

    val choices = ArrayList<ChoiceRow>()
    private val otherField = JBTextField().apply {
        emptyText.text = "Type your answer"
        document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) = onChange()
        })
    }

    init {
        isOpaque = false

        val tags = JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            asked.header?.let { add(Chip(it, Ui.ACCENT)) }
            if (asked.multiSelect) add(JBLabel("Choose any that apply").apply {
                font = JBFont.small()
                foreground = Ui.inkMuted
            })
        }
        if (tags.componentCount > 0) add(tags)
        add(ProseText("<b>${Markdown.escapeHtml(asked.question)}</b>", BOLD_MEASURE_SLACK))

        asked.options.forEachIndexed { index, option ->
            choices.add(ChoiceRow(option.label, option.description, asked.multiSelect) { press(index) })
        }
        choices.add(ChoiceRow("Other", null, asked.multiSelect, extra = otherField) { press(choices.lastIndex) })
        choices.forEach { add(it) }
    }

    private fun press(index: Int) {
        val row = choices[index]
        if (asked.multiSelect) {
            row.selected = !row.selected
        } else {
            choices.forEachIndexed { position, other -> other.selected = position == index }
        }
        if (index == choices.lastIndex && row.selected) SwingUtilities.invokeLater { otherField.requestFocusInWindow() }
        onChange()
    }

    /** The labels picked, then whatever was typed under "Other", or null when nothing is picked or "Other" is picked but empty. */
    fun answer(): String? {
        val picked = asked.options.indices.filter { choices[it].selected }.map { asked.options[it].label }
        val typed = if (choices.last().selected) otherField.text.trim().ifEmpty { return null } else null
        return (picked + listOfNotNull(typed)).joinToString(", ").ifEmpty { null }
    }
}

/**
 * A choice you click: a round marker (a square when several may be picked), the option in bold and
 * what it means under it. The row is the click target, not just the marker. [extra] is shown only
 * while the row is selected, which is how "Other" opens its text box.
 */
internal class ChoiceRow(
    label: String,
    description: String?,
    multi: Boolean,
    private val extra: JComponent? = null,
    private val onPress: () -> Unit,
) : JBPanel<ChoiceRow>(BorderLayout(JBUI.scale(10), 0)) {

    var selected: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            extra?.isVisible = value
            revalidate()
            repaint()
        }

    private var hovered = false

    init {
        isOpaque = false
        border = JBUI.Borders.empty(8, 10, 8, 12)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)

        val html = buildString {
            append("<b>").append(Markdown.escapeHtml(label)).append("</b>")
            description?.let {
                append("<br><font color=\"#").append(ColorUtil.toHex(Ui.inkMuted)).append("\">")
                append(Markdown.escapeHtml(it)).append("</font>")
            }
        }
        val text = JBPanel<JBPanel<*>>(VerticalLayout(JBUI.scale(6))).apply {
            isOpaque = false
            add(ProseText(html, BOLD_MEASURE_SLACK).apply {
                isFocusable = false
                highlighter = null
            })
            extra?.let {
                it.isVisible = false
                add(it)
            }
        }
        add(ChoiceMarker(multi) { selected }, BorderLayout.WEST)
        add(text, BorderLayout.CENTER)

        val listener = object : MouseAdapter() {
            override fun mouseEntered(event: MouseEvent) = hover(true)

            override fun mouseExited(event: MouseEvent) = hover(getMousePosition(true) != null)

            override fun mouseReleased(event: MouseEvent) {
                val inside = SwingUtilities.convertPoint(event.component, event.point, this@ChoiceRow)
                if (inside.x in 0 until width && inside.y in 0 until height) onPress()
            }
        }
        fun listenTo(component: Component) {
            if (component === extra) return
            component.addMouseListener(listener)
            if (component is Container) component.components.forEach(::listenTo)
        }
        listenTo(this)
    }

    /** The click, for a test that has no pointer. */
    internal fun press() = onPress()

    private fun hover(value: Boolean) {
        if (hovered == value) return
        hovered = value
        repaint()
    }

    override fun paintComponent(graphics: Graphics) {
        val canvas = Ui.antialiased(graphics.create())
        try {
            val radius = JBUI.scale(8)
            if (selected || hovered) {
                canvas.color = if (selected) Ui.ACCENT_WASH else Ui.HOVER_WASH
                canvas.fillRoundRect(0, 0, width - 1, height - 1, radius, radius)
            }
            canvas.color = if (selected) Ui.ACCENT else Ui.CARD_BORDER
            canvas.stroke = BasicStroke(if (selected) JBUI.scale(1) * 1.5f else JBUI.scale(1).toFloat())
            canvas.drawRoundRect(0, 0, width - 1, height - 1, radius, radius)
        } finally {
            canvas.dispose()
        }
    }
}

/** The round (single choice) or square (several) mark at the start of a [ChoiceRow]. */
private class ChoiceMarker(private val multi: Boolean, private val isSelected: () -> Boolean) : JComponent() {

    init {
        isOpaque = false
    }

    override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(16), JBUI.scale(20))

    override fun paintComponent(graphics: Graphics) {
        val canvas = Ui.antialiased(graphics.create())
        try {
            val size = JBUI.scale(14)
            val left = (width - size) / 2
            val top = JBUI.scale(2)
            val corner = if (multi) JBUI.scale(4) else size
            if (isSelected()) {
                canvas.color = Ui.ACCENT
                canvas.fillRoundRect(left, top, size, size, corner, corner)
                canvas.color = java.awt.Color.WHITE
                if (multi) {
                    canvas.stroke = BasicStroke(JBUI.scale(2) * 0.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                    canvas.draw(Path2D.Float().apply {
                        moveTo(left + size * 0.25, top + size * 0.52)
                        lineTo(left + size * 0.43, top + size * 0.70)
                        lineTo(left + size * 0.76, top + size * 0.30)
                    })
                } else {
                    val dot = size / 2
                    canvas.fillOval(left + (size - dot) / 2, top + (size - dot) / 2, dot, dot)
                }
            } else {
                canvas.color = ColorUtil.withAlpha(Ui.inkMuted, 0.8)
                canvas.stroke = BasicStroke(JBUI.scale(1).toFloat())
                canvas.drawRoundRect(left, top, size - 1, size - 1, corner, corner)
            }
        } finally {
            canvas.dispose()
        }
    }
}
