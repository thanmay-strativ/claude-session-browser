package com.mahadi.claudesessions.ui

import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.ui.CollectionListModel
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.mahadi.claudesessions.SlashCommand
import com.mahadi.claudesessions.SlashCommandList
import com.mahadi.claudesessions.SlashCommandSearch
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.ScrollPaneConstants

private const val SLASH_VISIBLE_ROWS = 8
private const val SLASH_ROW_HEIGHT = 28
private const val SLASH_MIN_WIDTH = 380
private const val SLASH_MAX_WIDTH = 720
private const val SLASH_LIST_PADDING = 4

/** What a command takes (`<model>`) gets at most this fraction of the room after its name, so the description keeps the rest. */
private const val HINT_SHARE = 3

/**
 * What follows the `/` while the box holds a command being typed, otherwise null. A command is
 * being typed while the text starts with `/` and has no space yet; after the space come its
 * arguments, which the menu has nothing to say about.
 */
internal fun slashQueryOf(text: String): String? =
    if (text.startsWith("/") && text.none { character -> character.isWhitespace() }) text.substring(1) else null

/** One line of the menu. */
internal sealed class SlashRow {

    class Command(val command: SlashCommand) : SlashRow()

    /** Something to read rather than pick: that the commands are still loading, or that nothing matched. */
    class Note(val text: String) : SlashRow()

    val isPickable: Boolean get() = this is Command
}

/**
 * The list of commands that opens above the reply box when `/` is typed: type to narrow it down,
 * Up and Down to move, Tab or Enter to take the highlighted one.
 *
 * The keys are handled here, not by a list that has the focus, because the focus never leaves the
 * box: typing goes on while the list narrows. Nothing here animates. It is opened often and driven
 * from the keyboard, where motion only slows the answer down.
 */
internal class SlashMenuPanel(private val onChoose: (SlashCommand) -> Unit) : JBPanel<SlashMenuPanel>(BorderLayout()) {

    private val model = CollectionListModel<SlashRow>()
    private val list = JBList(model)
    private var menuWidth = JBUI.scale(SLASH_MIN_WIDTH)

    /** What follows the `/` right now, or null while no command is being typed. */
    var query: String? = null
        private set

    val isActive: Boolean get() = query != null

    init {
        list.apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            fixedCellHeight = JBUI.scale(SLASH_ROW_HEIGHT)
            visibleRowCount = SLASH_VISIBLE_ROWS
            isFocusable = false
            isOpaque = false
            cellRenderer = SlashRowRenderer()
        }
        add(
            JBScrollPane(list).apply {
                border = JBUI.Borders.empty()
                viewportBorder = JBUI.Borders.empty(SLASH_LIST_PADDING, 0)
                isOpaque = false
                viewport.isOpaque = false
                horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            },
            BorderLayout.CENTER,
        )
        installMouse()
    }

    /** The name of each line as shown, or the text of a note, for checking what the menu says. */
    internal val shownLines: List<String>
        get() = model.items.map { row ->
            when (row) {
                is SlashRow.Command -> row.command.name
                is SlashRow.Note -> row.text
            }
        }

    internal val selectedCommand: SlashCommand? get() = (list.selectedValue as? SlashRow.Command)?.command

    /** Shows what matches [newQuery], or closes the menu when it is null. */
    fun update(newQuery: String?, commands: SlashCommandList?) {
        query = newQuery
        if (newQuery == null || commands == null) {
            model.removeAll()
            return
        }
        model.replaceAll(rowsFor(newQuery, commands))
        list.selectedIndex = model.items.indexOfFirst { it.isPickable }
        if (list.selectedIndex >= 0) list.ensureIndexIsVisible(list.selectedIndex)
        revalidate()
        repaint()
    }

    private fun rowsFor(typed: String, commands: SlashCommandList): List<SlashRow> = when (commands) {
        is SlashCommandList.Loading -> listOf(SlashRow.Note("Loading commands…"))
        is SlashCommandList.Unavailable -> listOf(SlashRow.Note("Could not read the command list. Type the command and press Enter."))
        is SlashCommandList.Ready ->
            SlashCommandSearch.filter(commands.commands, typed)
                .map { command -> SlashRow.Command(command) }
                .ifEmpty { listOf(SlashRow.Note("No command matches /$typed")) }
    }

    /**
     * Up, Down, Tab, Enter and Esc. True when the key was used here and must not reach the box.
     * With nothing to pick (loading, no match) every key but Esc goes on to the box, so Enter still
     * sends what was typed and Up still walks back through earlier messages.
     *
     * Enter takes the highlighted command, except when it is already what was typed: then there is
     * nothing left to complete and Enter sends it.
     */
    fun handleKey(keyCode: Int): Boolean {
        if (!isActive) return false
        if (keyCode == KeyEvent.VK_ESCAPE) {
            update(null, null)
            return true
        }
        val selected = selectedCommand ?: return false
        return when (keyCode) {
            KeyEvent.VK_DOWN -> move(1).let { true }
            KeyEvent.VK_UP -> move(-1).let { true }
            KeyEvent.VK_TAB -> choose(selected)
            KeyEvent.VK_ENTER -> !selected.name.equals(query, ignoreCase = true) && choose(selected)
            else -> false
        }
    }

    private fun choose(command: SlashCommand): Boolean {
        onChoose(command)
        return true
    }

    private fun move(step: Int) {
        val index = list.selectedIndex + step
        if (index !in model.items.indices) return
        list.selectedIndex = index
        list.ensureIndexIsVisible(index)
    }

    /** As wide as the box it opens over, within reason. */
    fun fitWidth(boxWidth: Int) {
        menuWidth = boxWidth.coerceIn(JBUI.scale(SLASH_MIN_WIDTH), JBUI.scale(SLASH_MAX_WIDTH))
    }

    override fun getPreferredSize(): Dimension {
        val rows = model.size.coerceIn(1, SLASH_VISIBLE_ROWS)
        return Dimension(menuWidth, JBUI.scale(SLASH_ROW_HEIGHT) * rows + JBUI.scale(SLASH_LIST_PADDING) * 2)
    }

    private fun installMouse() {
        list.addMouseMotionListener(object : MouseAdapter() {
            override fun mouseMoved(event: MouseEvent) {
                val index = rowAt(event)
                list.cursor = Cursor.getPredefinedCursor(if (index >= 0) Cursor.HAND_CURSOR else Cursor.DEFAULT_CURSOR)
                if (index >= 0 && index != list.selectedIndex) list.selectedIndex = index
            }
        })
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseReleased(event: MouseEvent) {
                val index = rowAt(event)
                if (index >= 0) (model.getElementAt(index) as? SlashRow.Command)?.let { choose(it.command) }
            }
        })
    }

    /** The command under the pointer, otherwise -1; the space under the last row and a note are not rows to pick. */
    private fun rowAt(event: MouseEvent): Int {
        val index = list.locationToIndex(event.point)
        if (index < 0 || list.getCellBounds(index, index)?.contains(event.point) != true) return -1
        return if (model.getElementAt(index).isPickable) index else -1
    }
}

/** Paints a line of the menu: the command in full, then what it takes and what it does, muted. */
private class SlashRowRenderer : JComponent(), ListCellRenderer<SlashRow> {

    private var row: SlashRow = SlashRow.Note("")
    private var selected = false

    init {
        isOpaque = false
    }

    override fun getListCellRendererComponent(list: JList<out SlashRow>, value: SlashRow, index: Int, isSelected: Boolean, cellHasFocus: Boolean): JComponent {
        row = value
        selected = isSelected && value.isPickable
        return this
    }

    override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(SLASH_MIN_WIDTH), JBUI.scale(SLASH_ROW_HEIGHT))

    override fun paintComponent(graphics: Graphics) {
        val canvas = Ui.antialiased(graphics.create())
        try {
            if (selected) {
                canvas.color = Ui.HOVER_WASH
                canvas.fillRoundRect(JBUI.scale(4), 0, width - JBUI.scale(8), height, JBUI.scale(8), JBUI.scale(8))
            }
            when (val current = row) {
                is SlashRow.Command -> paintCommand(canvas, current.command)
                is SlashRow.Note -> paintNote(canvas, current.text)
            }
        } finally {
            canvas.dispose()
        }
    }

    private fun paintCommand(canvas: Graphics2D, command: SlashCommand) {
        val left = JBUI.scale(14)
        canvas.font = JBFont.label()
        canvas.color = Ui.ink
        val name = fitted(canvas, "/${command.name}", width - left - JBUI.scale(12), fromStart = false)
        drawText(canvas, name, left)
        var detailLeft = left + canvas.fontMetrics.stringWidth(name) + JBUI.scale(10)
        if (detailLeft >= width - JBUI.scale(60)) return
        canvas.font = JBFont.small()
        canvas.color = Ui.inkMuted
        if (command.argumentHint.isNotEmpty()) {
            val hint = fitted(canvas, command.argumentHint, (width - detailLeft) / HINT_SHARE, fromStart = false)
            drawText(canvas, hint, detailLeft)
            detailLeft += canvas.fontMetrics.stringWidth(hint) + JBUI.scale(8)
        }
        if (command.description.isNotEmpty() && detailLeft < width - JBUI.scale(40)) {
            drawText(canvas, fitted(canvas, command.description, width - detailLeft - JBUI.scale(12), fromStart = false), detailLeft)
        }
    }

    private fun paintNote(canvas: Graphics2D, text: String) {
        canvas.font = JBFont.small()
        canvas.color = Ui.inkMuted
        drawText(canvas, fitted(canvas, text, width - JBUI.scale(28), fromStart = false), JBUI.scale(14))
    }

    private fun drawText(canvas: Graphics2D, text: String, x: Int) {
        val metrics = canvas.fontMetrics
        canvas.drawString(text, x, (height - metrics.height) / 2 + metrics.ascent)
    }
}

/**
 * Puts a [SlashMenuPanel] in a popup just above [anchor] (the reply box) while a command is being
 * typed. The popup never takes the focus. Nothing is shown while the box is not on screen, but the
 * panel keeps its state, which is what the keys act on.
 */
internal class SlashMenu(private val anchor: JComponent, onChoose: (SlashCommand) -> Unit) {

    val panel = SlashMenuPanel(onChoose)
    private var popup: JBPopup? = null

    val isOpen: Boolean get() = panel.isActive

    fun update(query: String?, commands: SlashCommandList?) {
        panel.update(query, commands)
        sync()
    }

    fun handleKey(keyCode: Int): Boolean = panel.handleKey(keyCode).also { sync() }

    fun close() = update(null, null)

    private fun sync() {
        if (panel.isActive) present() else hide()
    }

    private fun present() {
        if (!anchor.isShowing) return
        panel.fitWidth(anchor.width)
        val size = panel.preferredSize
        val aboveTheBox = RelativePoint(anchor, Point(0, -size.height - JBUI.scale(6)))
        val open = popup?.takeIf { it.isVisible }
        if (open != null) {
            open.size = size
            open.setLocation(aboveTheBox.screenPoint)
            return
        }
        val created = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(panel, null)
            .setRequestFocus(false)
            .setFocusable(false)
            .setResizable(false)
            .setMovable(false)
            .setCancelKeyEnabled(false)
            .setCancelOnClickOutside(true)
            .addListener(object : JBPopupListener {
                override fun onClosed(event: LightweightWindowEvent) {
                    popup = null
                    panel.update(null, null)
                }
            })
            .createPopup()
        popup = created
        created.show(aboveTheBox)
    }

    private fun hide() {
        val current = popup ?: return
        popup = null
        if (!current.isDisposed) current.cancel()
    }
}
