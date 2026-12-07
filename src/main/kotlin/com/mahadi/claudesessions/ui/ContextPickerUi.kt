package com.mahadi.claudesessions.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.CollectionListModel
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.mahadi.claudesessions.ProjectEntry
import com.mahadi.claudesessions.ProjectFiles
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.ScrollPaneConstants
import javax.swing.event.DocumentEvent

internal enum class ContextAction { FILES, FOLDERS, GLOBAL, OPEN_FILES }

/** One line in the picker. */
internal sealed class ContextRow {

    /** A choice at the top level. [opensList] shows the chevron for the two that lead to a list of the project. */
    class Choice(val action: ContextAction, val label: String, val icon: Icon, val opensList: Boolean, val enabled: Boolean = true) : ContextRow()

    /** A file or folder of the project. */
    class Item(val entry: ProjectEntry) : ContextRow()

    /** Something to read rather than pick: that it is still loading, or that nothing matched. */
    class Note(val text: String) : ContextRow()

    val isPickable: Boolean get() = this is Item || (this is Choice && enabled)
}

private enum class Section(val title: String) { ROOT("Context"), FILES("Files"), FOLDERS("Folders") }

private const val RESULT_LIMIT = 100
private const val VISIBLE_ROWS = 7

/**
 * What the paperclip opens: a search box over a short list. Type to find any file or folder of the
 * project, or pick Files or Folders to browse them, Global Files and Folders for anything else on
 * the disk, or Add All Open Files for what is open in the editor right now.
 *
 * Nothing here animates. It is opened often and driven from the keyboard (Up, Down, Enter), where
 * motion only slows the answer down.
 */
internal class ContextPickerPanel(
    private val projectFolder: File?,
    private val openFiles: () -> List<File>,
    private val onPicked: (List<File>) -> Unit,
    private val onBrowse: () -> Unit,
    private val onClose: () -> Unit,
) : JBPanel<ContextPickerPanel>(BorderLayout()) {

    private var section = Section.ROOT
    private var entries: List<ProjectEntry>? = null

    val searchField = SearchTextField(false)
    private val model = CollectionListModel<ContextRow>()
    private val list = JBList(model)
    private val titleLabel = JBLabel("", JBLabel.CENTER).apply { font = JBFont.label().asBold() }
    private val backButton = BackButton { goBack() }

    init {
        val header = JBPanel<JBPanel<*>>(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(10, 10, 6, 10)
            add(backButton, BorderLayout.WEST)
            add(titleLabel, BorderLayout.CENTER)
            add(javax.swing.Box.createHorizontalStrut(backButton.preferredSize.width), BorderLayout.EAST)
        }
        val search = JBPanel<JBPanel<*>>(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, 10, 8, 10)
            add(searchField, BorderLayout.CENTER)
        }
        add(JBPanel<JBPanel<*>>(BorderLayout()).apply {
            isOpaque = false
            add(header, BorderLayout.NORTH)
            add(search, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)

        list.apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            fixedCellHeight = JBUI.scale(ROW_HEIGHT)
            visibleRowCount = VISIBLE_ROWS
            isFocusable = false
            isOpaque = false
            cellRenderer = ContextRowRenderer()
        }
        add(
            JBScrollPane(list).apply {
                border = JBUI.Borders.customLine(Ui.CARD_BORDER, 1, 0, 0, 0)
                viewportBorder = JBUI.Borders.empty(4, 0)
                isOpaque = false
                viewport.isOpaque = false
                horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            },
            BorderLayout.CENTER,
        )
        preferredSize = Dimension(JBUI.scale(PANEL_WIDTH), preferredSize.height)

        searchField.textEditor.emptyText.text = "Search files and folders"
        searchField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) = refresh()
        })
        searchField.textEditor.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(event: KeyEvent) {
                if (handleKey(event.keyCode)) event.consume()
            }
        })
        installMouse()
        refresh()
    }

    /** The project's files arrive after the picker is already on screen, because listing a big tree takes a moment. */
    fun showEntries(loaded: List<ProjectEntry>) {
        entries = loaded
        refresh()
    }

    /** The text of each line as shown, for checking what a state of the picker says. */
    internal val shownLines: List<String>
        get() = model.items.map {
            when (it) {
                is ContextRow.Choice -> it.label
                is ContextRow.Item -> it.entry.relativePath
                is ContextRow.Note -> it.text
            }
        }

    internal val selectedRow: ContextRow? get() = list.selectedValue

    internal val shownRows: List<ContextRow> get() = model.items

    /** Up, Down, Enter and Backspace on an empty search. True when the key was used. */
    internal fun handleKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.VK_DOWN -> move(1).let { true }
        KeyEvent.VK_UP -> move(-1).let { true }
        KeyEvent.VK_ENTER -> activate(list.selectedValue).let { true }
        KeyEvent.VK_BACK_SPACE -> (searchField.text.isEmpty() && section != Section.ROOT).also { if (it) goBack() }
        else -> false
    }

    internal fun activate(row: ContextRow?) {
        when (row) {
            is ContextRow.Choice -> if (row.enabled) activateChoice(row.action)
            is ContextRow.Item -> {
                onClose()
                onPicked(listOf(File(projectFolder, row.entry.relativePath)))
            }

            else -> Unit
        }
    }

    private fun activateChoice(action: ContextAction) {
        when (action) {
            ContextAction.FILES -> enter(Section.FILES)
            ContextAction.FOLDERS -> enter(Section.FOLDERS)
            ContextAction.GLOBAL -> {
                onClose()
                onBrowse()
            }

            ContextAction.OPEN_FILES -> {
                onClose()
                onPicked(openFiles())
            }
        }
    }

    private fun enter(next: Section) {
        section = next
        searchField.text = ""
        refresh()
        searchField.textEditor.requestFocusInWindow()
    }

    private fun goBack() = enter(Section.ROOT)

    private fun refresh() {
        titleLabel.text = section.title
        backButton.isVisible = section != Section.ROOT
        val query = searchField.text.trim()
        model.replaceAll(if (section == Section.ROOT && query.isEmpty()) topLevelRows() else resultRows(query))
        list.selectedIndex = model.items.indexOfFirst { it.isPickable }
        list.repaint()
    }

    private fun topLevelRows(): List<ContextRow> = buildList {
        if (projectFolder != null) {
            add(ContextRow.Choice(ContextAction.FILES, "Files", AllIcons.FileTypes.Any_type, opensList = true))
            add(ContextRow.Choice(ContextAction.FOLDERS, "Folders", AllIcons.Nodes.Folder, opensList = true))
        }
        add(ContextRow.Choice(ContextAction.GLOBAL, "Global Files and Folders", AllIcons.General.OpenDisk, opensList = false))
        add(ContextRow.Choice(ContextAction.OPEN_FILES, "Add All Open Files", AllIcons.General.Add, opensList = false, enabled = openFiles().isNotEmpty()))
        if (projectFolder != null) add(ContextRow.Note("Or type to search ${projectFolder.name}"))
    }

    private fun resultRows(query: String): List<ContextRow> {
        if (projectFolder == null) return listOf(ContextRow.Note("This session has no project folder to search."))
        val loaded = entries ?: return listOf(ContextRow.Note("Looking through ${projectFolder.name}…"))
        val inScope = when (section) {
            Section.FILES -> loaded.filter { !it.isFolder }
            Section.FOLDERS -> loaded.filter { it.isFolder }
            Section.ROOT -> loaded
        }
        val found = ProjectFiles.search(inScope, query, RESULT_LIMIT + 1)
        if (found.isEmpty()) {
            return listOf(ContextRow.Note(if (query.isEmpty()) "Nothing to show in ${projectFolder.name}." else "Nothing in ${projectFolder.name} matches \"$query\"."))
        }
        val rows = found.take(RESULT_LIMIT).map { ContextRow.Item(it) }
        return if (found.size > RESULT_LIMIT) rows + ContextRow.Note("Showing the first $RESULT_LIMIT, type to narrow down") else rows
    }

    private fun move(step: Int) {
        val rows = model.items
        var index = list.selectedIndex
        while (true) {
            index += step
            if (index !in rows.indices) return
            if (rows[index].isPickable) break
        }
        list.selectedIndex = index
        list.ensureIndexIsVisible(index)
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
                if (index >= 0) activate(model.getElementAt(index))
            }
        })
    }

    /** The row under the pointer when it can be picked, otherwise -1; the empty space under the last row is not a row. */
    private fun rowAt(event: MouseEvent): Int {
        val index = list.locationToIndex(event.point)
        if (index < 0 || list.getCellBounds(index, index)?.contains(event.point) != true) return -1
        return if (model.getElementAt(index).isPickable) index else -1
    }

    companion object {
        const val PANEL_WIDTH = 380
        const val ROW_HEIGHT = 28
    }
}

/** The arrow that takes the picker back from Files or Folders to the top. It has no fill until the pointer is over it. */
private class BackButton(private val onPress: () -> Unit) : JComponent() {

    private var hovered = false

    init {
        isOpaque = false
        isVisible = false
        toolTipText = "Back"
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(event: MouseEvent) = hover(true)

            override fun mouseExited(event: MouseEvent) = hover(false)

            override fun mouseReleased(event: MouseEvent) {
                if (contains(event.point)) onPress()
            }
        })
    }

    private fun hover(value: Boolean) {
        hovered = value
        repaint()
    }

    override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(24), JBUI.scale(24))

    override fun paintComponent(graphics: Graphics) {
        val canvas = Ui.antialiased(graphics.create())
        try {
            if (hovered) {
                canvas.color = Ui.HOVER_WASH
                canvas.fillRoundRect(0, 0, width, height, JBUI.scale(8), JBUI.scale(8))
            }
            canvas.color = Ui.ink
            canvas.stroke = BasicStroke(JBUI.scale(1).toFloat() * 1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            val reach = JBUI.scale(4)
            val centerX = width / 2
            val centerY = height / 2
            canvas.drawLine(centerX + reach / 2, centerY - reach, centerX - reach / 2, centerY)
            canvas.drawLine(centerX - reach / 2, centerY, centerX + reach / 2, centerY + reach)
        } finally {
            canvas.dispose()
        }
    }
}

/** Paints a line of the picker: icon, name, and for a project entry the folder it sits in, muted. */
private class ContextRowRenderer : JComponent(), ListCellRenderer<ContextRow> {

    private var row: ContextRow = ContextRow.Note("")
    private var selected = false

    init {
        isOpaque = false
    }

    override fun getListCellRendererComponent(list: JList<out ContextRow>, value: ContextRow, index: Int, isSelected: Boolean, cellHasFocus: Boolean): JComponent {
        row = value
        selected = isSelected && value.isPickable
        return this
    }

    override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(ContextPickerPanel.PANEL_WIDTH), JBUI.scale(ContextPickerPanel.ROW_HEIGHT))

    override fun paintComponent(graphics: Graphics) {
        val canvas = Ui.antialiased(graphics.create())
        try {
            if (selected) {
                canvas.color = Ui.HOVER_WASH
                canvas.fillRoundRect(JBUI.scale(4), 0, width - JBUI.scale(8), height, JBUI.scale(8), JBUI.scale(8))
            }
            when (val current = row) {
                is ContextRow.Choice -> paintChoice(canvas, current)
                is ContextRow.Item -> paintItem(canvas, current.entry)
                is ContextRow.Note -> paintNote(canvas, current.text)
            }
        } finally {
            canvas.dispose()
        }
    }

    private fun paintChoice(canvas: java.awt.Graphics2D, choice: ContextRow.Choice) {
        val left = JBUI.scale(14)
        paintIcon(canvas, choice.icon, left)
        canvas.font = JBFont.label()
        canvas.color = if (choice.enabled) Ui.ink else Ui.inkMuted
        drawText(canvas, choice.label, left + choice.icon.iconWidth + JBUI.scale(8))
        if (choice.opensList) paintChevron(canvas)
    }

    private fun paintItem(canvas: java.awt.Graphics2D, entry: ProjectEntry) {
        val left = JBUI.scale(14)
        val icon = if (entry.isFolder) AllIcons.Nodes.Folder else FileTypeManager.getInstance().getFileTypeByFileName(entry.name).icon ?: AllIcons.FileTypes.Any_type
        paintIcon(canvas, icon, left)
        var x = left + icon.iconWidth + JBUI.scale(8)
        canvas.font = JBFont.label()
        canvas.color = Ui.ink
        val name = fitted(canvas, entry.name, width - x - JBUI.scale(12), fromStart = false)
        drawText(canvas, name, x)
        x += canvas.fontMetrics.stringWidth(name) + JBUI.scale(8)
        if (entry.parent.isNotEmpty() && x < width - JBUI.scale(40)) {
            canvas.font = JBFont.small()
            canvas.color = Ui.inkMuted
            drawText(canvas, fitted(canvas, entry.parent, width - x - JBUI.scale(12), fromStart = true), x)
        }
    }

    private fun paintNote(canvas: java.awt.Graphics2D, text: String) {
        canvas.font = JBFont.small()
        canvas.color = Ui.inkMuted
        drawText(canvas, fitted(canvas, text, width - JBUI.scale(28), fromStart = false), JBUI.scale(14))
    }

    private fun paintIcon(canvas: java.awt.Graphics2D, icon: Icon, left: Int) {
        icon.paintIcon(this, canvas, left, (height - icon.iconHeight) / 2)
    }

    private fun drawText(canvas: java.awt.Graphics2D, text: String, x: Int) {
        val metrics = canvas.fontMetrics
        canvas.drawString(text, x, (height - metrics.height) / 2 + metrics.ascent)
    }

    private fun paintChevron(canvas: java.awt.Graphics2D) {
        canvas.color = Ui.inkMuted
        canvas.stroke = BasicStroke(JBUI.scale(1).toFloat() * 1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        val right = width - JBUI.scale(18)
        val reach = JBUI.scale(4)
        canvas.drawLine(right - reach / 2, height / 2 - reach, right + reach / 2, height / 2)
        canvas.drawLine(right + reach / 2, height / 2, right - reach / 2, height / 2 + reach)
    }

    /** [text] cut to fit [maxWidth] with an ellipsis, from the front for a path (its end matters) and from the back for a name. */
    private fun fitted(canvas: java.awt.Graphics2D, text: String, maxWidth: Int, fromStart: Boolean): String {
        val metrics = canvas.fontMetrics
        if (metrics.stringWidth(text) <= maxWidth) return text
        var cut = text
        while (cut.length > 1 && metrics.stringWidth(if (fromStart) "…$cut" else "$cut…") > maxWidth) {
            cut = if (fromStart) cut.drop(1) else cut.dropLast(1)
        }
        return if (fromStart) "…$cut" else "$cut…"
    }
}

/** Opens the picker above [anchor] and fills in the project's files once they have been listed. */
internal object ContextPicker {

    fun show(
        anchor: JComponent,
        projectFolder: File?,
        openFiles: () -> List<File>,
        onPicked: (List<File>) -> Unit,
        onBrowse: () -> Unit,
    ) {
        lateinit var popup: JBPopup
        val panel = ContextPickerPanel(projectFolder, openFiles, onPicked, onBrowse) { popup.cancel() }
        popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(panel, panel.searchField.textEditor)
            .setRequestFocus(true)
            .setFocusable(true)
            .setResizable(false)
            .setMovable(false)
            .setCancelOnClickOutside(true)
            .createPopup()
        popup.show(RelativePoint.getNorthWestOf(anchor))
        if (projectFolder != null) loadEntries(projectFolder, panel, popup)
    }

    private fun loadEntries(projectFolder: File, panel: ContextPickerPanel, popup: JBPopup) {
        ApplicationManager.getApplication().executeOnPooledThread {
            val loaded = ProjectFiles.list(projectFolder)
            ApplicationManager.getApplication().invokeLater({ panel.showEntries(loaded) }, { popup.isDisposed })
        }
    }
}
