package com.mahadi.claudesessions.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.ColorUtil
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.mahadi.claudesessions.ClaudeBinaryLocator
import com.mahadi.claudesessions.ClaudeEnvironment
import com.mahadi.claudesessions.ClaudeSessionScanner
import com.mahadi.claudesessions.ClaudeSessionVirtualFile
import com.mahadi.claudesessions.ClaudeTranscriptReader
import com.mahadi.claudesessions.McpRuntime
import com.mahadi.claudesessions.NewSession
import com.mahadi.claudesessions.SessionAutoTagger
import com.mahadi.claudesessions.SessionDeleter
import com.mahadi.claudesessions.SessionExporter
import com.mahadi.claudesessions.SessionFileTracker
import com.mahadi.claudesessions.SessionMetadataStore
import com.mahadi.claudesessions.SessionResumer
import com.mahadi.claudesessions.SessionSettings
import com.mahadi.claudesessions.SessionTags
import com.mahadi.claudesessions.model.ClaudeSession
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagLayout
import java.awt.Point
import java.awt.datatransfer.StringSelection
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import javax.swing.JButton
import javax.swing.JCheckBoxMenuItem
import javax.swing.JComponent
import javax.swing.JPopupMenu
import javax.swing.JRadioButtonMenuItem
import javax.swing.JScrollPane
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeExpansionListener
import javax.swing.tree.TreeCellRenderer
import javax.swing.event.DocumentEvent
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

private val LOG = logger<SessionBrowserPanel>()

private const val RUNNING_WINDOW_MILLIS = 20_000L
private const val NEW_SESSION_FOLDER_LIMIT = 8
private const val SESSION_ROW_HEIGHT = 40
private const val GROUP_ROW_HEIGHT = 26
private const val INDENT_PER_LEVEL = 20

/**
 * Width of the strip at the *start* of a row that resumes the session when clicked.
 *
 * Leading, not trailing, and that is the whole point: a row's left edge is its indent, which the
 * renderer and the click handler both get from the same place. The right edge is derived from a
 * viewport width the tree caches, so the painted arrow and its hit target could disagree — and it
 * put the arrow underneath the overlay scrollbar besides.
 */
private fun resumeZoneWidth(): Int = JBUI.scale(24)

/**
 * Space to keep clear at the right of a row.
 *
 * The IDE draws overlay scrollbars *on top of* the viewport rather than beside it, so the
 * viewport's own width still includes the strip the scrollbar covers. A row sized to that full
 * width puts the resume arrow underneath the scrollbar.
 */
private fun scrollbarReserve(tree: JTree): Int {
    val scrollBar = UIUtil.getParentOfType(JScrollPane::class.java, tree)?.verticalScrollBar
    val barWidth = if (scrollBar != null && scrollBar.isVisible) scrollBar.width else 0
    return maxOf(barWidth, JBUI.scale(12)) + JBUI.scale(4)
}

private data class ProjectGroup(
    val name: String,
    val path: String,
    val sessions: List<ClaudeSession>,
)

private enum class SessionFilter(private val label: String) {
    ALL("All sessions"),
    TODAY("Today"),
    THIS_WEEK("This week"),
    PINNED("Pinned"),
    UNTAGGED("Untagged"),
    ;

    override fun toString(): String = label
}

/**
 * The left tool-window panel: a searchable, project-grouped tree of every Claude
 * Code session. Double-click (or Enter) opens the transcript viewer.
 */
class SessionBrowserPanel(
    private val project: Project,
) : JBPanel<SessionBrowserPanel>(BorderLayout()) {

    private val scanner = ClaudeSessionScanner.shared
    private val rootNode = DefaultMutableTreeNode()
    private val treeModel = DefaultTreeModel(rootNode)
    private val tree = Tree(treeModel)
    private val cellRenderer = SessionRowRenderer()
    private val treeScroll = JBScrollPane(tree)
    private val searchField = SearchTextField()
    private val searchEverythingToggle = ToggleChip("All") { onSearchChanged() }.apply {
        toolTipText = "Search everything, including the text of every message (slower). " +
            "Off, the search covers titles, prompts, projects, branches and tags."
    }
    private var activeFilter = SessionFilter.ALL
    private val filterChip = DropdownChip(SessionFilter.ALL.toString()) { anchor -> showFilterPopup(anchor) }
    private val environmentChip = DropdownChip("") { anchor -> showEnvironmentPopup(anchor) }
    private val refreshButton = JButton(AllIcons.Actions.Refresh).apply {
        isFocusable = false
        addActionListener { reload(keepView = true) }
    }
    private val newSessionChip: ActionChip = ActionChip("+ New session", primary = true) { showNewSessionMenu() }.apply {
        toolTipText = "Start a new Claude session in a folder, and talk to it from here"
    }
    private val syncStrip = TeamSyncStatusStrip(project)
    private val autoRefreshTimer = Timer(SessionSettings.autoRefreshSeconds() * 1000) {
        if (!project.isDisposed) reload(keepView = true, showBusy = false)
    }.apply { isRepeats = true }
    private var allSessions: List<ClaudeSession> = emptyList()
    private var contentMatchIds: Set<String> = emptySet()
    private var searchGeneration = 0

    init {
        background = UIUtil.getPanelBackground()
        add(buildToolbar(), BorderLayout.NORTH)
        configureTree()
        add(treeScroll, BorderLayout.CENTER)
        reload()
        applyAutoRefreshSetting()
        upgradeMcpIfStale()
        addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.DISPLAYABILITY_CHANGED.toLong() != 0L && !isDisplayable) {
                autoRefreshTimer.stop()
                syncStrip.stopTimer()
            }
        }
    }


    /**
     * Two aligned rows and a status strip.
     *
     * The action buttons are icon-only and uniformly sized: a text "Stats" button rendered
     * at a different width from the icon buttons beside it, which is what made the previous
     * row look ragged. Every control on a row now shares one height, so the baseline runs
     * straight across.
     *
     * The All toggle sits with the search field because it widens the search — and it is a chip
     * rather than a labelled checkbox because the checkbox cost twice the width for the same
     * one-bit answer, which is what left this row too tight in a narrow tool window. Session
     * search (MCP) is set up once and then forgotten, so it moved to Settings → General rather
     * than holding a permanent seat here.
     */
    private fun buildToolbar(): JComponent {
        searchField.textEditor.emptyText.text = "Search title, branch, tag, project…"
        searchField.toolTipText = "Matches the title, opening message, project, git branch and " +
            "tags (including the auto-derived ticket id). Turn on All to search message text too."
        searchField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) = onSearchChanged()
        })

        val stats = toolbarButton(BarChartIcon, "Session statistics and health") {
            StatsDialog(project, allSessions).show()
        }
        val settings = toolbarButton(AllIcons.General.GearPlain, "Settings: environments, team sync") {
            openSettings()
        }
        styleToolbarButton(refreshButton)

        val actions = JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.RIGHT, JBUI.scale(2), 0)).apply {
            isOpaque = false
            add(stats)
            add(settings)
            add(refreshButton)
        }

        val searchRow = JBPanel<JBPanel<*>>(BorderLayout(JBUI.scale(5), 0)).apply {
            isOpaque = false
            add(
                // Wrapped so the chip keeps its own height instead of being stretched to the
                // search field's by BorderLayout.
                JBPanel<JBPanel<*>>(GridBagLayout()).apply {
                    isOpaque = false
                    add(searchEverythingToggle)
                },
                BorderLayout.WEST,
            )
            add(searchField, BorderLayout.CENTER)
            add(actions, BorderLayout.EAST)
        }

        // The chips on the left drop off if the window is too narrow; "New session" keeps its place.
        val filterRow = JBPanel<JBPanel<*>>(BorderLayout(JBUI.scale(7), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyTop(7)
            add(
                JBPanel<JBPanel<*>>(OverflowRowLayout(JBUI.scale(7))).apply {
                    isOpaque = false
                    add(environmentChip)
                    add(filterChip)
                },
                BorderLayout.CENTER,
            )
            add(newSessionChip, BorderLayout.EAST)
        }

        refreshEnvironmentCombo()

        return JBPanel<JBPanel<*>>(BorderLayout()).apply {
            border = JBUI.Borders.empty(6, 6, 2, 6)
            background = UIUtil.getPanelBackground()
            add(
                JBPanel<JBPanel<*>>(BorderLayout()).apply {
                    isOpaque = false
                    add(searchRow, BorderLayout.NORTH)
                    add(filterRow, BorderLayout.SOUTH)
                },
                BorderLayout.NORTH,
            )
            add(syncStrip, BorderLayout.SOUTH)
        }
    }

    private fun toolbarButton(icon: javax.swing.Icon, tooltip: String, onClick: () -> Unit): JButton =
        JButton(icon).apply {
            toolTipText = tooltip
            isFocusable = false
            addActionListener { onClick() }
            styleToolbarButton(this)
        }

    /** One size for every toolbar button, so the row reads as a single control group. */
    private fun styleToolbarButton(button: JButton) {
        val side = JBUI.scale(28)
        button.preferredSize = Dimension(side, side)
        button.minimumSize = button.preferredSize
        button.maximumSize = button.preferredSize
        button.margin = JBUI.emptyInsets()
        button.putClientProperty("JButton.buttonType", "toolBarButton")
    }

    private fun configureTree() {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.selectionModel.selectionMode = TreeSelectionModel.DISCONTIGUOUS_TREE_SELECTION
        tree.cellRenderer = cellRenderer
        tree.rowHeight = 0
        tree.border = JBUI.Borders.empty(4, 4, 4, 0)

        // Rows size themselves from the viewport width, and the tree caches those sizes. Without
        // this the resume arrow keeps the position it had at the width the rows were first laid
        // out for. Re-setting rowHeight is what invalidates that cache; expansion state survives.
        tree.addComponentListener(object : ComponentAdapter() {
            private var lastWidth = 0

            override fun componentResized(event: ComponentEvent) {
                if (tree.width == lastWidth) return
                lastWidth = tree.width
                tree.rowHeight = 1
                tree.rowHeight = 0
            }
        })

        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                when (event.clickCount) {
                    1 -> handleInlineResumeClick(event)
                    2 -> selectedSession()?.let(::openTranscript)
                }
            }

            override fun mousePressed(event: MouseEvent) = maybeShowPopup(event)
            override fun mouseReleased(event: MouseEvent) = maybeShowPopup(event)
        })

        tree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(event: KeyEvent) {
                if (event.keyCode == KeyEvent.VK_ENTER) selectedSession()?.let(::openTranscript)
            }
        })

        installRowFeedback()
    }

    /**
     * The row under the pointer is tinted and, over the play disc, the disc fills green and the
     * cursor becomes a hand, so a click on it is promised before it is made. Pressing it shrinks it a
     * little. None of this animates: a list is moved over hundreds of times a day, and a tint that
     * fades in is a tint that arrives late.
     *
     * Rows are addressed by index, which means scrolling or rebuilding the list moves the content
     * out from under a stationary pointer without any mouse event, so those recompute it.
     */
    private fun installRowFeedback() {
        tree.addMouseMotionListener(object : MouseAdapter() {
            override fun mouseMoved(event: MouseEvent) = updateHover(event.point)
        })
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseExited(event: MouseEvent) {
                updateHover(null)
                setPressedRow(-1)
            }

            override fun mousePressed(event: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(event) && resumableSessionAt(event.point) != null) {
                    setPressedRow(tree.getRowForLocation(event.x, event.y))
                }
            }

            override fun mouseReleased(event: MouseEvent) = setPressedRow(-1)
        })
        treeScroll.verticalScrollBar.addAdjustmentListener { updateHover(tree.mousePosition) }
        tree.addTreeExpansionListener(object : TreeExpansionListener {
            override fun treeExpanded(event: TreeExpansionEvent) = updateHover(tree.mousePosition)

            override fun treeCollapsed(event: TreeExpansionEvent) = updateHover(tree.mousePosition)
        })
    }

    private fun updateHover(point: Point?) {
        val row = point?.let { tree.getRowForLocation(it.x, it.y) } ?: -1
        val overResume = row >= 0 && point != null && resumableSessionAt(point) != null
        tree.cursor = Cursor.getPredefinedCursor(if (overResume) Cursor.HAND_CURSOR else Cursor.DEFAULT_CURSOR)
        if (row == cellRenderer.hoveredRow && overResume == cellRenderer.resumeHovered) return
        repaintRow(cellRenderer.hoveredRow)
        cellRenderer.hoveredRow = row
        cellRenderer.resumeHovered = overResume
        repaintRow(row)
    }

    private fun setPressedRow(row: Int) {
        if (row == cellRenderer.pressedRow) return
        repaintRow(cellRenderer.pressedRow)
        cellRenderer.pressedRow = row
        repaintRow(row)
    }

    private fun repaintRow(row: Int) {
        if (row < 0) return
        tree.getRowBounds(row)?.let { bounds -> tree.repaint(0, bounds.y, tree.width, bounds.height) }
    }

    private fun maybeShowPopup(event: MouseEvent) {
        if (!event.isPopupTrigger) return
        val path = tree.getPathForLocation(event.x, event.y) ?: return
        if (tree.selectionPaths?.contains(path) != true) {
            tree.selectionPath = path
        }
        val sessions = selectedSessions()
        if (sessions.isEmpty()) return
        buildContextMenu(sessions).show(tree, event.x, event.y)
    }

    private fun openSettings() {
        val previousRoot = SessionMetadataStore.sessionRoot()
        if (!SessionSettingsDialog(project).showAndGet()) return

        applyAutoRefreshSetting()
        refreshEnvironmentCombo()
        syncStrip.refresh()
        if (SessionMetadataStore.sessionRoot() != previousRoot) {
            searchField.text = ""
            contentMatchIds = emptySet()
        }
        reload()
    }

    /** Repoints the account chip at whatever the store now holds — after settings, or a switch. */
    private fun refreshEnvironmentCombo() {
        val active = SessionMetadataStore.activeEnvironment()
        environmentChip.isVisible = SessionMetadataStore.environments().isNotEmpty()
        environmentChip.setLabel(active.name)
        updateEnvironmentTooltips(active)
    }

    private fun updateEnvironmentTooltips(environment: ClaudeEnvironment) {
        environmentChip.toolTipText = "<html><b>${environment.name}</b><br>" +
            "Sessions: ${environment.sessionRoot}<br>" +
            "Binary: ${environment.claudeBinary ?: ClaudeBinaryLocator.resolve()}<br>" +
            "CLAUDE_CONFIG_DIR: ${environment.configDir ?: "default"}<br><br>" +
            "Switch account here; add one with the gear button.</html>"
        refreshButton.toolTipText = "Rescan ${environment.sessionRoot}"
    }

    /**
     * A plain menu, not a chooser popup.
     *
     * The chooser gives a two-item picker a full popup frame with a bold title banner taller
     * than the list under it. A menu is what this actually is: the current value ticked, the
     * alternatives beneath, anchored to the chip that opened it.
     */
    private fun showEnvironmentPopup(anchor: DropdownChip) {
        val environments = SessionMetadataStore.environments()
        if (environments.isEmpty()) return
        val active = SessionMetadataStore.activeEnvironment().name
        val menu = JPopupMenu()
        environments.forEach { environment ->
            menu.add(
                JRadioButtonMenuItem(environment.name, environment.name == active).apply {
                    addActionListener { selectEnvironment(environment) }
                }
            )
        }
        menu.show(anchor, 0, anchor.height + JBUI.scale(2))
    }

    private fun selectEnvironment(selected: ClaudeEnvironment) {
        if (selected.name == SessionMetadataStore.activeEnvironment().name) return

        SessionMetadataStore.setActiveEnvironment(selected.name)
        searchField.text = ""
        contentMatchIds = emptySet()
        environmentChip.setLabel(selected.name)
        updateEnvironmentTooltips(selected)
        reload()
    }

    private fun showFilterPopup(anchor: DropdownChip) {
        val menu = JPopupMenu()
        SessionFilter.entries.forEach { filter ->
            menu.add(
                JRadioButtonMenuItem(filter.toString(), filter == activeFilter).apply {
                    addActionListener {
                        activeFilter = filter
                        filterChip.setLabel(filter.toString())
                        rebuildTree(searchField.text)
                    }
                }
            )
        }
        menu.show(anchor, 0, anchor.height + JBUI.scale(2))
    }

    /**
     * This project's folder first, then the folders sessions already exist in, most recent first.
     * A folder that has since been deleted is left out: Claude cannot be started in it.
     */
    private fun showNewSessionMenu() {
        val folders = (listOfNotNull(project.basePath) + allSessions.sortedByDescending { it.lastModifiedMillis }.map { it.projectPath })
            .distinct()
            .filter { File(it).isDirectory }
            .take(NEW_SESSION_FOLDER_LIMIT)

        val menu = JPopupMenu()
        folders.forEach { folder ->
            menu.add(menuItem(FileUtil.getLocationRelativeToUserHome(folder)) { openNewSession(folder) })
        }
        if (folders.isNotEmpty()) menu.addSeparator()
        menu.add(menuItem("Choose folder…") { chooseFolderForNewSession() })
        menu.show(newSessionChip, 0, newSessionChip.height + JBUI.scale(2))
    }

    private fun chooseFolderForNewSession() {
        val chosen = FileChooser.chooseFile(FileChooserDescriptorFactory.createSingleFolderDescriptor(), project, null) ?: return
        openNewSession(chosen.path)
    }

    private fun openNewSession(folder: String) {
        val session = NewSession.create(folder)
        LOG.info("Opening new session ${session.sessionId} in $folder")
        openTranscript(session)
    }

    private fun applyAutoRefreshSetting() {
        if (SessionSettings.isAutoRefreshEnabled()) {
            if (!autoRefreshTimer.isRunning) autoRefreshTimer.start()
        } else {
            autoRefreshTimer.stop()
        }
    }

    /**
     * Moves an install from the old pair of launchd agents to the single merged job.
     *
     * Silent and idempotent: it rewrites nothing when the agent already matches, so this costs a
     * file comparison on every open and does real work exactly once, after the upgrade.
     */
    private fun migrateScheduledAgent() {
        ApplicationManager.getApplication().executeOnPooledThread {
            McpRuntime.reconcileAgent(SessionMetadataStore.teamSync())
        }
    }

    /**
     * Brings an already-installed session cache up to this plugin build's version.
     *
     * Only the enable path ever installed the server, so someone who ticked MCP months ago kept
     * running that month's Python — new queries the plugin asks for would just come back empty.
     * Silent by design: nothing was broken and nothing is being asked of the user, so it reports
     * only when it fails.
     */
    private fun upgradeMcpIfStale() {
        if (!McpRuntime.isInstalled() || !McpRuntime.isStale()) {
            migrateScheduledAgent()
            return
        }

        object : Task.Backgroundable(project, "Updating Claude session cache", false) {
            private var failure: String? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val failed = McpRuntime.install { indicator.text = it }.firstOrNull { !it.ok }
                failure = failed?.let { "${it.label}: ${it.detail}" }
            }

            // Only once the new Python is in place: rescheduling runs the job immediately, and the
            // command it now runs does not exist in the version being replaced.
            override fun onFinished() {
                failure?.let { LOG.warn("Could not update the bundled session cache — $it") }
                if (failure == null) migrateScheduledAgent()
            }
        }.queue()
    }

    /**
     * The row's leading [resumeZoneWidth] strip is the play button.
     *
     * The target is measured from `bounds.x` alone — the row's own start. The previous version
     * measured back from `bounds.width`, which is the cached layout width rather than the width the
     * renderer painted with, so a resize could leave the target sitting somewhere other than under
     * the arrow.
     */
    private fun handleInlineResumeClick(event: MouseEvent) {
        resumableSessionAt(event.point)?.let { session -> SessionResumer.resume(project, session) }
    }

    /** The session whose play disc is at [point], or null when the point is anywhere else. */
    private fun resumableSessionAt(point: Point): ClaudeSession? {
        val path = tree.getPathForLocation(point.x, point.y) ?: return null
        val session = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? ClaudeSession ?: return null
        val bounds = tree.getPathBounds(path) ?: return null
        return session.takeIf { point.x - bounds.x <= resumeZoneWidth() }
    }

    private fun buildContextMenu(sessions: List<ClaudeSession>): JPopupMenu {
        if (sessions.size > 1) {
            return JPopupMenu().apply {
                if (SessionMetadataStore.teamSync().enabled) {
                    add(menuItem("Share ${sessions.size} sessions with the team") {
                        setShared(sessions, shared = true)
                    })
                    add(menuItem("Keep ${sessions.size} sessions private") {
                        setShared(sessions, shared = false)
                    })
                    addSeparator()
                }
                add(menuItem("Delete ${sessions.size} sessions…") { deleteSessions(sessions) })
            }
        }

        val session = sessions.single()
        return JPopupMenu().apply {
            add(menuItem("Open transcript") { openTranscript(session) })
            add(menuItem("Continue in Terminal") { SessionResumer.resume(project, session) })
            addSeparator()
            add(menuItem("Rename title…") { renameSession(session) })
            if (SessionMetadataStore.customTitle(session.sessionId) != null) {
                add(menuItem("Reset title") { resetTitle(session) })
            }
            add(menuItem("Edit tags…") { editTags(session) })
            add(menuItem("Suggest tags (AI)…") { suggestTags(session) })
            add(menuItem(if (SessionMetadataStore.isPinned(session.sessionId)) "Unpin session" else "Pin session") {
                togglePin(session)
            })
            if (SessionMetadataStore.teamSync().enabled) {
                add(shareWithTeamItem(session))
            }
            addSeparator()
            add(menuItem("Export as Markdown…") { SessionExporter.export(project, session) })
            addSeparator()
            add(menuItem("Copy session id") { copyToClipboard(session.sessionId) })
            add(menuItem("Copy resume command") {
                copyToClipboard(
                    "cd \"${session.projectPath}\" && " +
                        "${ClaudeBinaryLocator.resolve()} --resume ${session.sessionId}"
                )
            })
            add(menuItem("Reveal transcript in Finder") {
                RevealFileAction.openFile(session.transcriptPath.toFile())
            })
            addSeparator()
            add(menuItem("Delete session…") { deleteSessions(listOf(session)) })
        }
    }

    private fun menuItem(text: String, action: () -> Unit): javax.swing.JMenuItem =
        javax.swing.JMenuItem(text).apply { addActionListener { action() } }

    private fun openTranscript(session: ClaudeSession) {
        FileEditorManager.getInstance(project).openFile(ClaudeSessionVirtualFile.of(session), true)
    }

    private fun renameSession(session: ClaudeSession) {
        val newTitle = Messages.showInputDialog(
            project,
            "Title for this session:",
            "Rename Session",
            null,
            session.title,
            null,
        )?.trim()
        if (newTitle.isNullOrEmpty()) return

        SessionMetadataStore.setTitle(session.sessionId, newTitle)
        allSessions = allSessions.map {
            if (it.sessionId == session.sessionId) it.copy(title = newTitle) else it
        }
        rebuildTree(searchField.text)
    }

    private fun resetTitle(session: ClaudeSession) {
        SessionMetadataStore.clearTitle(session.sessionId)
        reload()
    }

    private fun editTags(session: ClaudeSession) {
        val currentTags = SessionMetadataStore.tags(session.sessionId).joinToString(", ")
        val input = Messages.showInputDialog(
            project,
            "Comma-separated tags:",
            "Edit Tags",
            null,
            currentTags,
            null,
        ) ?: return

        SessionMetadataStore.setTags(session.sessionId, input.split(","))
        rebuildTree(searchField.text)
    }

    private fun suggestTags(session: ClaudeSession) {
        tree.setPaintBusy(true)
        SessionAutoTagger.suggestTags(session) { suggested ->
            tree.setPaintBusy(false)
            if (suggested.isEmpty()) {
                Messages.showWarningDialog(project, "Couldn't get tag suggestions for this session.", "Suggest Tags")
                return@suggestTags
            }
            val merged = (SessionMetadataStore.tags(session.sessionId) + suggested).distinct()
            SessionMetadataStore.setTags(session.sessionId, merged)
            rebuildTree(searchField.text)
        }
    }

    private fun togglePin(session: ClaudeSession) {
        SessionMetadataStore.setPinned(session.sessionId, !SessionMetadataStore.isPinned(session.sessionId))
        rebuildTree(searchField.text)
    }

    /**
     * Sharing is the default and is shown as a ticked box, not as an opt-in: every
     * allowlisted session already syncs, so the honest control is one that starts checked
     * and is unticked to hold a session back.
     */
    private fun shareWithTeamItem(session: ClaudeSession): JCheckBoxMenuItem =
        JCheckBoxMenuItem("Share with team").apply {
            isSelected = !SessionMetadataStore.isExcludedFromSync(session.sessionId)
            toolTipText = if (isSelected) {
                "Untick to keep this session on your machine. If it already synced, it is retracted " +
                    "from your teammates' caches on the next run."
            } else {
                "Tick to include this session in the next team sync."
            }
            addActionListener { setShared(listOf(session), shared = isSelected) }
        }

    private fun setShared(sessions: List<ClaudeSession>, shared: Boolean) {
        sessions.forEach { session ->
            SessionMetadataStore.setExcludedFromSync(session.sessionId, !shared)
        }
        rebuildTree(searchField.text)
    }

    private fun deleteSessions(sessions: List<ClaudeSession>) {
        val message = if (sessions.size == 1) {
            "Delete \"${sessions.first().title}\" and all its data? This cannot be undone."
        } else {
            "Delete ${sessions.size} sessions and all their data? This cannot be undone."
        }
        val confirmed = Messages.showYesNoDialog(
            project,
            message,
            "Delete Claude Session" + if (sessions.size > 1) "s" else "",
            "Delete",
            "Cancel",
            Messages.getWarningIcon(),
        )
        if (confirmed != Messages.YES) return

        val fileEditorManager = FileEditorManager.getInstance(project)
        var failureCount = 0
        for (session in sessions) {
            fileEditorManager.closeFile(ClaudeSessionVirtualFile.of(session))
            if (!SessionDeleter.delete(session)) failureCount++
        }
        if (failureCount > 0) {
            Messages.showErrorDialog(
                project,
                "$failureCount of ${sessions.size} session(s) couldn't be fully deleted. Check idea.log for details.",
                "Delete Failed",
            )
        }

        val deletedIds = sessions.map { it.sessionId }.toSet()
        allSessions = allSessions.filterNot { it.sessionId in deletedIds }
        rebuildTree(searchField.text)
    }

    private fun selectedSession(): ClaudeSession? {
        val node = tree.selectionPath?.lastPathComponent as? DefaultMutableTreeNode ?: return null
        return node.userObject as? ClaudeSession
    }

    private fun selectedSessions(): List<ClaudeSession> =
        (tree.selectionPaths ?: emptyArray())
            .mapNotNull { (it.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? ClaudeSession }

    private fun copyToClipboard(text: String) =
        CopyPasteManager.getInstance().setContents(StringSelection(text))

    /**
     * [keepView] leaves the groups you opened open and the selected rows selected, which is what a
     * refresh of the same list should do; switching account or folder starts the view afresh.
     * [showBusy] is off for the timer, because a scan that usually takes milliseconds would
     * otherwise flash a spinner every few seconds. A refresh that finds the same list only repaints,
     * so the relative times stay fresh without the tree being rebuilt under the pointer.
     */
    private fun reload(keepView: Boolean = false, showBusy: Boolean = true) {
        if (showBusy) {
            tree.setPaintBusy(true)
            tree.emptyText.text = "Loading sessions…"
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            val sessions = try {
                scanner.scan()
            } catch (throwable: Throwable) {
                emptyList()
            }
            ApplicationManager.getApplication().invokeLater {
                val unchanged = keepView && sessions == allSessions
                allSessions = sessions
                tree.setPaintBusy(false)
                tree.emptyText.text = if (sessions.isEmpty()) "No Claude sessions found" else "No matches"
                if (unchanged) tree.repaint() else rebuildTree(searchField.text, keepView)
            }
        }
    }

    private fun onSearchChanged() {
        contentMatchIds = emptySet()
        rebuildTree(searchField.text)
        triggerContentSearch(searchField.text)
    }

    private fun quickMatches(session: ClaudeSession, filter: String): Boolean =
        session.title.lowercase().contains(filter) ||
            session.firstPrompt.lowercase().contains(filter) ||
            session.projectName.lowercase().contains(filter) ||
            session.projectPath.lowercase().contains(filter) ||
            session.gitBranch?.lowercase()?.contains(filter) == true ||
            SessionTags.all(session).any { it.lowercase().contains(filter) }

    private fun matchesQuickFilters(session: ClaudeSession): Boolean {
        val ageMillis = System.currentTimeMillis() - session.lastModifiedMillis
        return when (activeFilter) {
            SessionFilter.ALL -> true
            SessionFilter.TODAY -> ageMillis <= 86_400_000L
            SessionFilter.THIS_WEEK -> ageMillis <= 604_800_000L
            SessionFilter.PINNED -> SessionMetadataStore.isPinned(session.sessionId)
            SessionFilter.UNTAGGED -> SessionMetadataStore.tags(session.sessionId).isEmpty()
        }
    }

    private fun triggerContentSearch(rawFilter: String?) {
        val filter = rawFilter?.trim().orEmpty()
        if (!searchEverythingToggle.isSelected || filter.length < 2) return

        val generation = ++searchGeneration
        val sessionsSnapshot = allSessions
        tree.setPaintBusy(true)
        ApplicationManager.getApplication().executeOnPooledThread {
            val matches = mutableSetOf<String>()
            for (session in sessionsSnapshot) {
                if (generation != searchGeneration) break
                val entries = try {
                    ClaudeTranscriptReader().read(session.transcriptPath)
                } catch (throwable: Throwable) {
                    emptyList()
                }
                if (entries.any { it.text.contains(filter, ignoreCase = true) }) {
                    matches.add(session.sessionId)
                }
            }
            ApplicationManager.getApplication().invokeLater {
                if (generation != searchGeneration) return@invokeLater
                tree.setPaintBusy(false)
                contentMatchIds = matches
                rebuildTree(searchField.text)
            }
        }
    }

    /**
     * With [keepView] the list stays where it was scrolled: opening the groups again would otherwise
     * scroll the tree (JTree scrolls to show what it opens), so the list jumped on every refresh.
     */
    private fun rebuildTree(rawFilter: String?, keepView: Boolean = false) {
        val filter = rawFilter?.trim()?.lowercase().orEmpty()
        val previousExpansion = if (keepView) groupExpansion() else null
        val previousScroll = if (keepView) treeScroll.viewport.viewPosition else null
        val selectedIds = if (keepView) selectedSessions().map { it.sessionId }.toSet() else emptySet()
        val filtered = allSessions.filter { session ->
            matchesQuickFilters(session) &&
                (filter.isEmpty() || quickMatches(session, filter) || session.sessionId in contentMatchIds)
        }

        val currentBase = project.basePath
        val groups = filtered
            .groupBy { it.projectPath }
            .map { (path, sessions) ->
                ProjectGroup(
                    name = sessions.first().projectName,
                    path = path,
                    sessions = sessions.sortedWith(
                        compareByDescending<ClaudeSession> { SessionMetadataStore.isPinned(it.sessionId) }
                            .thenByDescending { it.lastModifiedMillis },
                    ),
                )
            }
            .sortedWith(
                compareByDescending<ProjectGroup> { it.path == currentBase }
                    .thenByDescending { group -> group.sessions.maxOf { it.lastModifiedMillis } },
            )

        rootNode.removeAllChildren()
        for (group in groups) {
            val groupNode = DefaultMutableTreeNode(group)
            for (session in group.sessions) groupNode.add(DefaultMutableTreeNode(session))
            rootNode.add(groupNode)
        }
        treeModel.reload()

        when {
            filter.isNotEmpty() -> expandAll()
            previousExpansion != null -> restoreExpansion(previousExpansion)
            rootNode.childCount > 0 -> tree.expandPath(TreePath(arrayOf<Any>(rootNode, rootNode.getChildAt(0))))
        }
        restoreSelection(selectedIds)
        previousScroll?.let { treeScroll.viewport.viewPosition = it }
        updateHover(tree.mousePosition)
    }

    /** Whether each project group is open, by its path, or null when there is no list yet to remember. */
    private fun groupExpansion(): Map<String, Boolean>? {
        if (rootNode.childCount == 0) return null
        return (0 until rootNode.childCount)
            .map { index -> rootNode.getChildAt(index) as DefaultMutableTreeNode }
            .associate { groupNode ->
                (groupNode.userObject as ProjectGroup).path to tree.isExpanded(TreePath(arrayOf<Any>(rootNode, groupNode)))
            }
    }

    /** A group that was not in the list before is opened, so a session started in a new folder is not hidden. */
    private fun restoreExpansion(previous: Map<String, Boolean>) {
        for (index in 0 until rootNode.childCount) {
            val groupNode = rootNode.getChildAt(index) as DefaultMutableTreeNode
            val group = groupNode.userObject as ProjectGroup
            if (previous[group.path] != false) tree.expandPath(TreePath(arrayOf<Any>(rootNode, groupNode)))
        }
    }

    private fun restoreSelection(sessionIds: Set<String>) {
        if (sessionIds.isEmpty()) return
        val selected = ArrayList<TreePath>()
        for (groupIndex in 0 until rootNode.childCount) {
            val groupNode = rootNode.getChildAt(groupIndex) as DefaultMutableTreeNode
            for (sessionIndex in 0 until groupNode.childCount) {
                val sessionNode = groupNode.getChildAt(sessionIndex) as DefaultMutableTreeNode
                if ((sessionNode.userObject as ClaudeSession).sessionId in sessionIds) {
                    selected.add(TreePath(arrayOf<Any>(rootNode, groupNode, sessionNode)))
                }
            }
        }
        if (selected.isNotEmpty()) tree.selectionPaths = selected.toTypedArray()
    }

    private fun expandAll() {
        var row = 0
        while (row < tree.rowCount) {
            tree.expandRow(row)
            row++
        }
    }

}

/**
 * Paints a session as two lines — title above, metadata and tags below — with the resume
 * affordance parked in a fixed-width zone at the row's right edge.
 *
 * Hand-painted rather than assembled from labels because a tree renderer is asked for its
 * appearance hundreds of times while scrolling; and painted rather than text-fragment based
 * because fragments are a single line, which is what made the old row a run-on sentence.
 *
 * The row width is derived from the viewport and deliberately left a few pixels short: the
 * tree would otherwise gain a horizontal scrollbar. [resumeZoneWidth] is the one number the
 * painter and [SessionBrowserPanel.handleInlineResumeClick] must agree on, and both read the
 * same row width, so the arrow cannot drift away from its own hit target.
 */
internal class SessionRowRenderer : JComponent(), TreeCellRenderer {

    private var group: ProjectGroup? = null
    private var session: ClaudeSession? = null
    private var tags: List<String> = emptyList()
    private var pinned = false
    private var heldBack = false
    private var active = false
    private var isSelected = false
    private var hasTreeFocus = false
    private var isHovered = false
    private var resumeHighlighted = false
    private var resumePressed = false

    /** Set by the panel as the pointer moves: the row under it, and whether it is over that row's play disc. */
    var hoveredRow = -1
    var resumeHovered = false
    var pressedRow = -1

    override fun getTreeCellRendererComponent(
        tree: JTree,
        value: Any?,
        selected: Boolean,
        expanded: Boolean,
        leaf: Boolean,
        row: Int,
        hasFocus: Boolean,
    ): JComponent {
        isSelected = selected
        hasTreeFocus = tree.hasFocus()
        isHovered = !selected && row == hoveredRow
        resumeHighlighted = row == hoveredRow && resumeHovered
        resumePressed = row == pressedRow
        group = null
        session = null
        tags = emptyList()
        pinned = false
        heldBack = false
        active = false

        when (val userObject = (value as? DefaultMutableTreeNode)?.userObject) {
            is ProjectGroup -> {
                group = userObject
                toolTipText = userObject.path
            }

            is ClaudeSession -> {
                session = userObject
                tags = SessionTags.all(userObject)
                pinned = SessionMetadataStore.isPinned(userObject.sessionId)
                heldBack = SessionMetadataStore.teamSync().enabled &&
                    SessionMetadataStore.isExcludedFromSync(userObject.sessionId)
                active = System.currentTimeMillis() - userObject.lastModifiedMillis < RUNNING_WINDOW_MILLIS
                toolTipText = sessionTooltip(userObject)
            }
        }

        val depth = if (session != null) 2 else 1
        val available = tree.visibleRect.width.takeIf { it > 0 } ?: tree.width
        val width = (available - JBUI.scale(INDENT_PER_LEVEL * depth) - scrollbarReserve(tree))
            .coerceAtLeast(JBUI.scale(200))
        preferredSize = Dimension(width, JBUI.scale(if (session != null) SESSION_ROW_HEIGHT else GROUP_ROW_HEIGHT))
        return this
    }

    override fun paintComponent(graphics: Graphics) {
        val canvas = Ui.antialiased(graphics.create())
        try {
            if (isSelected || isHovered) {
                canvas.color = if (isSelected) UIUtil.getTreeSelectionBackground(hasTreeFocus) else Ui.HOVER_WASH
                canvas.fillRoundRect(0, 0, width, height, JBUI.scale(6), JBUI.scale(6))
            }
            group?.let { paintGroup(canvas, it) }
            session?.let { paintSession(canvas, it) }
        } finally {
            canvas.dispose()
        }
    }

    /**
     * Project name, a count pill, then a hairline running to the row's end.
     *
     * The rule is what separates one project from the sessions of the one above it —
     * previously the two levels were told apart by weight alone, which at a glance made
     * a long list read as undifferentiated.
     */
    private fun paintGroup(canvas: Graphics2D, group: ProjectGroup) {
        canvas.font = JBFont.label().asBold()
        val metrics = canvas.fontMetrics
        val baseline = (height - metrics.height) / 2 + metrics.ascent

        canvas.color = primaryInk()
        canvas.drawString(group.name, 0, baseline)

        val countLabel = "${group.sessions.size}"
        canvas.font = JBFont.small()
        val countMetrics = canvas.fontMetrics
        val pillLeft = metrics.stringWidth(group.name) + JBUI.scale(8)
        val pillWidth = countMetrics.stringWidth(countLabel) + JBUI.scale(10)
        val pillHeight = countMetrics.height + JBUI.scale(1)
        val pillTop = (height - pillHeight) / 2

        canvas.color = if (isSelected) selectedChipSurface() else Ui.CHIP_SURFACE
        canvas.fillRoundRect(pillLeft, pillTop, pillWidth, pillHeight, pillHeight, pillHeight)
        canvas.color = secondaryInk()
        canvas.drawString(countLabel, pillLeft + JBUI.scale(5), pillTop + countMetrics.ascent)

        val ruleLeft = pillLeft + pillWidth + JBUI.scale(8)
        val ruleRight = width - JBUI.scale(4)
        if (ruleRight > ruleLeft) {
            canvas.color = Ui.CARD_BORDER
            canvas.drawLine(ruleLeft, height / 2, ruleRight, height / 2)
        }
    }

    private fun paintSession(canvas: Graphics2D, session: ClaudeSession) {
        val titleFont = JBFont.label()
        val metaFont = JBFont.small()
        val titleMetrics = canvas.getFontMetrics(titleFont)
        val metaMetrics = canvas.getFontMetrics(metaFont)

        val topPadding = JBUI.scale(6)
        val titleBaseline = topPadding + titleMetrics.ascent
        val metaBaseline = titleBaseline + JBUI.scale(4) + metaMetrics.ascent
        val contentLeft = resumeZoneWidth()

        paintResumeButton(canvas)

        var titleLeft = contentLeft
        if (pinned) {
            val dot = JBUI.scale(6)
            canvas.color = if (isSelected) primaryInk() else Ui.ACCENT
            canvas.fillOval(titleLeft, titleBaseline - titleMetrics.ascent / 2 - dot / 2, dot, dot)
            titleLeft += dot + JBUI.scale(6)
        }

        canvas.font = titleFont
        canvas.color = primaryInk()
        val titleRoom = width - titleLeft - JBUI.scale(4)
        canvas.drawString(truncate(session.title, titleRoom, titleMetrics), titleLeft, titleBaseline)

        canvas.font = metaFont
        val metaLeft = if (active) paintActiveBadge(canvas, contentLeft, metaBaseline, metaMetrics) else contentLeft
        canvas.color = secondaryInk()
        val meta = buildMeta(session)
        canvas.drawString(meta, metaLeft, metaBaseline)

        paintChips(canvas, metaLeft + metaMetrics.stringWidth(meta) + JBUI.scale(6), metaBaseline, metaMetrics)
        paintRowDivider(canvas, contentLeft)
    }

    /**
     * A one-pixel rule along the bottom of each row, indented to the text column.
     *
     * Unscaled height keeps it a true hairline on HiDPI, and it is skipped while the row
     * is selected — the selection fill already bounds the row, so a line inside it would
     * read as an artefact.
     */
    private fun paintRowDivider(canvas: Graphics2D, left: Int) {
        if (isSelected || isHovered) return
        canvas.color = Ui.HAIRLINE
        canvas.fillRect(left, height - 1, width - left - JBUI.scale(4), 1)
    }

    /**
     * Escaped: a prompt is arbitrary text, and Swing renders a tooltip starting with `<html>`.
     * The branch is repeated in full here because its chip may have been shortened to fit.
     */
    private fun sessionTooltip(session: ClaudeSession): String {
        val preview = session.firstPrompt.take(200).ifBlank { session.title }
        return buildString {
            append("<html>").append(StringUtil.escapeXmlEntities(preview))
            session.gitBranch?.takeIf { it.isNotBlank() }?.let {
                append("<br><br>Branch: ").append(StringUtil.escapeXmlEntities(it))
            }
            append("<br><br><i>Double-click to read · click the play button to continue</i></html>")
        }
    }

    /** An active session says so in place of "just now", which is all its age could tell you. */
    private fun buildMeta(session: ClaudeSession): String {
        val parts = ArrayList<String>()
        if (!active) parts.add(Ui.relativeTime(session.lastModifiedMillis))
        session.model?.let(parts::add)
        parts.add("${session.messageCount} msg")
        return parts.joinToString("  ·  ")
    }

    /**
     * A green dot and "Active" for a session whose transcript was written to in the last few
     * seconds: it is being worked on right now, here or in a terminal. Returns where the rest of the
     * line starts. The dot trades its colour for the row's ink when selected, as the play arrow does,
     * so it keeps its contrast on the selection fill.
     */
    private fun paintActiveBadge(canvas: Graphics2D, left: Int, baseline: Int, metrics: FontMetrics): Int {
        val dot = JBUI.scale(6)
        val tone = if (isSelected) primaryInk() else Ui.GOOD
        canvas.color = tone
        canvas.fillOval(left, baseline - metrics.ascent / 2 - dot / 2 + JBUI.scale(1), dot, dot)
        val label = "Active"
        val labelLeft = left + dot + JBUI.scale(4)
        canvas.drawString(label, labelLeft, baseline)

        val separator = "  ·  "
        val separatorLeft = labelLeft + metrics.stringWidth(label)
        canvas.color = secondaryInk()
        canvas.drawString(separator, separatorLeft, baseline)
        return separatorLeft + metrics.stringWidth(separator)
    }

    /**
     * The branch comes first and is never dropped — it says what the session was working on, so it
     * outranks tags for whatever room is left. Tags fall off the end when they stop fitting; the
     * branch shortens instead, losing its path prefix before any of its name.
     */
    private fun paintChips(canvas: Graphics2D, startLeft: Int, baseline: Int, metrics: FontMetrics) {
        val limit = width - JBUI.scale(4)
        var left = startLeft

        branchName()?.let { branch ->
            val label = fittingBranch(branch, limit - left - chipPadding(), metrics)
            if (label.isNotEmpty()) left = drawChip(canvas, label, left, baseline, metrics)
        }

        if (heldBack) {
            val label = "private"
            if (left + chipWidth(label, metrics) <= limit) {
                left = drawChip(canvas, label, left, baseline, metrics, tone = Ui.ATTENTION)
            }
        }

        for (tag in tags) {
            val label = "#$tag"
            if (left + chipWidth(label, metrics) > limit) break
            left = drawChip(canvas, label, left, baseline, metrics)
        }
    }

    /**
     * `HEAD` is kept rather than hidden: a session run mid-merge genuinely had no branch checked
     * out, and printing nothing there looks like a missing value instead of a detached head.
     */
    private fun branchName(): String? = session?.gitBranch?.takeIf { it.isNotBlank() }

    private fun fittingBranch(branch: String, room: Int, metrics: FontMetrics): String {
        if (metrics.stringWidth(branch) <= room) return branch
        val leaf = branch.substringAfterLast('/')
        if (metrics.stringWidth(leaf) <= room) return leaf
        return truncate(leaf, room, metrics)
    }

    private fun chipPadding(): Int = JBUI.scale(12)

    private fun chipWidth(label: String, metrics: FontMetrics): Int =
        metrics.stringWidth(label) + chipPadding()

    /**
     * [tone] tints the chip's surface for state chips, keeping the label in ink — small
     * text in a mid-tone hue would not hold contrast against either theme's row.
     */
    private fun drawChip(
        canvas: Graphics2D,
        label: String,
        left: Int,
        baseline: Int,
        metrics: FontMetrics,
        tone: Color? = null,
    ): Int {
        val chipWidth = chipWidth(label, metrics)
        val chipHeight = metrics.height + JBUI.scale(2)
        canvas.color = when {
            tone != null -> ColorUtil.withAlpha(tone, if (isSelected) 0.32 else 0.18)
            isSelected -> selectedChipSurface()
            else -> Ui.CHIP_SURFACE
        }
        canvas.fillRoundRect(
            left,
            baseline - metrics.ascent - JBUI.scale(1),
            chipWidth,
            chipHeight,
            chipHeight,
            chipHeight,
        )
        canvas.color = secondaryInk()
        canvas.drawString(label, left + JBUI.scale(6), baseline)
        return left + chipWidth + JBUI.scale(4)
    }

    /**
     * A play button rather than a bare glyph: a 9px triangle on its own gave no sense of being
     * clickable, and its target was easy to miss. The disc fills the leading zone and is centred
     * across both text lines.
     */
    private fun paintResumeButton(canvas: Graphics2D) {
        val full = JBUI.scale(18)
        val diameter = if (resumePressed) full - JBUI.scale(3) else full
        val left = JBUI.scale(1) + (full - diameter) / 2
        val top = (height - diameter) / 2

        canvas.color = when {
            resumeHighlighted -> ColorUtil.withAlpha(if (isSelected) primaryInk() else Ui.GOOD, if (isSelected) 0.30 else 0.22)
            isSelected -> selectedChipSurface()
            else -> Ui.CHIP_SURFACE
        }
        canvas.fillOval(left, top, diameter, diameter)

        val size = diameter * 8 / 18
        val glyphLeft = left + (diameter - size) / 2 + JBUI.scale(1)
        val glyphTop = top + (diameter - size) / 2
        canvas.color = if (isSelected) primaryInk() else Ui.GOOD
        canvas.fillPolygon(
            intArrayOf(glyphLeft, glyphLeft + size, glyphLeft),
            intArrayOf(glyphTop, glyphTop + size / 2, glyphTop + size),
            3,
        )
    }

    private fun truncate(text: String, maxWidth: Int, metrics: FontMetrics): String {
        if (maxWidth <= 0) return ""
        if (metrics.stringWidth(text) <= maxWidth) return text
        var truncated = text
        while (truncated.isNotEmpty() && metrics.stringWidth("$truncated…") > maxWidth) {
            truncated = truncated.dropLast(1)
        }
        return "$truncated…"
    }

    private fun primaryInk(): Color =
        if (isSelected) UIUtil.getTreeSelectionForeground(hasTreeFocus) else Ui.ink

    private fun secondaryInk(): Color =
        if (isSelected) ColorUtil.withAlpha(UIUtil.getTreeSelectionForeground(hasTreeFocus), 0.75) else Ui.inkMuted

    private fun selectedChipSurface(): Color =
        ColorUtil.withAlpha(UIUtil.getTreeSelectionForeground(hasTreeFocus), 0.16)
}
